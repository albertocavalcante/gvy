// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

const root = new URL('../../', import.meta.url);
const policyFiles = new Map([
    ['settings.gradle.kts', 2],
    ['gradle/plugins/settings.gradle.kts', 2],
    ['gls/build.gradle.kts', 1],
    ['editors/jetbrains/settings.gradle.kts', 1],
    ['editors/jetbrains/build.gradle.kts', 1],
    ['infra/copybara/rewrite-codenarc/settings.gradle.kts', 2],
]);
const ownedMirror = 'GVY_MAVEN_MIRROR_URL';
const googleMirror = 'https://maven-central.storage-download.googleapis.com/maven2/';
const centralFallback = /if \(providers\.environmentVariable\(["']GVY_MAVEN_CENTRAL_FALLBACK["']\)\.orNull != ["']false["']\) \{\s*mavenCentral\(\)\s*\}/g;
const centralHost = /https?:\/\/(?:repo1\.maven\.org|repo\.maven\.apache\.org|central\.sonatype\.com)(?:[/:]|$)/i;

test('each Gradle dependency repository block tries the configured mirror before the Google mirror', () => {
    for (const [path, expected] of policyFiles) {
        const source = readFileSync(new URL(path, root), 'utf8');
        const blocks = source.split(/^\s*repositories\s*\{/m).slice(1);
        assert.equal(blocks.length, expected, path);
        for (const block of blocks) {
            const owned = block.indexOf(ownedMirror);
            const google = block.indexOf(googleMirror);
            assert.ok(owned >= 0 && google > owned, path);
            const central = block.indexOf('mavenCentral()');
            assert.ok(central === -1 || central > google, path);
        }
    }
});

test('every Gradle mirror consumer validates the endpoint before registering it', () => {
    let expectedGuard;
    for (const [path, expected] of policyFiles) {
        const source = readFileSync(new URL(path, root), 'utf8');
        const guards = [...source.matchAll(/val endpoint = runCatching \{ (?:java\.net\.)?URI\(mirror\) \}\.getOrNull\(\)([\s\S]*?)require\(\s*httpsMirror \|\| localMirror,?\s*\) \{ "Invalid GVY_MAVEN_MIRROR_URL; use a credential-free HTTPS mirror" \}\s*maven \{/g)];
        assert.equal(guards.length, expected, path);
        assert.equal((source.match(/name = "OwnedMavenCentralMirror"/g) || []).length, expected, path);
        for (const guard of guards) {
            const normalized = guard[1].split('\n').map((line) => line.trim()).join('\n');
            expectedGuard ??= normalized;
            assert.equal(normalized, expectedGuard, path);
            assert.match(normalized, /centralHosts\.none/);
            assert.match(normalized, /GITHUB_ACTIONS"\)\.orNull != "true"/);
        }
    }
});

test('direct Central declarations in Gradle scripts must be known and disabled by strict mirror mode', () => {
    const files = execFileSync('git', ['ls-files', '-z', '--', '*.gradle', '*.gradle.kts'], {
        cwd: fileURLToPath(root),
        encoding: 'utf8',
    }).split('\0').filter(Boolean);
    for (const path of files) {
        // Frozen upstream Spock parser benchmark source; never executed by gvy's build.
        if (path === 'tools/perf/bench/corpus/fixtures/upstream/spock-gradle-build/build.gradle') continue;
        const source = readFileSync(new URL(path, root), 'utf8');
        assert.ok(!centralHost.test(source), path);
        if (/\bmavenCentral\s*\(/.test(source)) {
            assert.ok(policyFiles.has(path), path);
            const guarded = source.replace(centralFallback, '');
            assert.ok(!/\bmavenCentral\s*\(/.test(guarded), path);
        }
    }
});

test('both lint entry points disable the explicit Central fallback in CI', () => {
    const workflow = readFileSync(new URL('.github/workflows/ci.yml', root), 'utf8');
    for (const name of ['Run Lint (pull-request lint gate)', 'Run Lint']) {
        const step = workflow.split(`- name: ${name}\n`)[1]?.split(/\n\s*- name:/)[0];
        assert.ok(step, name);
        assert.match(step, /GVY_MAVEN_CENTRAL_FALLBACK: 'false'/, name);
    }
});

function configuredMirrorIsAllowed(value) {
    // Match the raw HTTPS URL form accepted by the hosted Maven settings action.
    if (!/^https:\/\/[a-zA-Z0-9.-]+(?::[0-9]+)?(?:\/[a-zA-Z0-9._~%/+\-]*)?$/.test(value) || /[\r\n]/.test(value)) {
        return false;
    }
    try {
        const endpoint = new URL(value);
        const host = endpoint.hostname.toLowerCase().replace(/\.$/, '');
        const central = ['repo1.maven.org', 'repo.maven.apache.org', 'central.sonatype.com', 'central.sonatype.org'];
        return endpoint.protocol === 'https:' && !!host &&
            !endpoint.username && !endpoint.password && !endpoint.search && !endpoint.hash &&
            !central.some((origin) => host === origin || host.endsWith('.' + origin));
    } catch {
        return false;
    }
}

test('the configured CI mirror endpoint must be credential-free HTTPS and distinct from Central', () => {
    for (const url of [
        'https://repo.maven.apache.org/maven2/',
        'https://REPO1.maven.org.:443/maven2/',
        'https://central.sonatype.com/repository/maven-snapshots/',
        'https://a.repo1.maven.org/maven2/',
        'https://user:password@mirror.example.com/maven2/',
        'https://mirror.example.com/maven2/?token=secret',
        'http://mirror.example.com/maven2/',
        'https://mirror.example.com/maven2/?',
        'https://mirror.example.com/maven2/#',
        'https:mirror.example.com',
        'https:///mirror.example.com',
        'https://@mirror.example.com',
        'https://mirror.example.com/maven2/\n',
        ' https://mirror.example.com/maven2/',
        'https://mirror.example.com/maven2/ ',
        'not-a-url',
    ]) {
        assert.equal(configuredMirrorIsAllowed(url), false);
    }
    assert.equal(configuredMirrorIsAllowed(googleMirror), true);
    assert.equal(configuredMirrorIsAllowed('https://mirror.example.com:443/maven2/'), true);
    const configured = process.env.GVY_MAVEN_MIRROR_URL;
    if (configured) {
        // A repository variable is public configuration. Never echo an invalid value.
        assert.ok(configuredMirrorIsAllowed(configured), 'Invalid GVY_MAVEN_MIRROR_URL');
    }
});

test('Gradle-producing workflows expose the configured mirror repository variable', () => {
    for (const workflow of [
        'ci.yml',
        'ci-launcher.yml',
        'extension.yml',
        'gradle-compat.yml',
        'license-ordering.yml',
        'nightly.yml',
        'publish-groovyparser.yml',
        'release.yml',
        'codeql.yml',
    ]) {
        const source = readFileSync(new URL('.github/workflows/' + workflow, root), 'utf8');
        assert.match(source, /^env:\n(?:  [^\n]*\n)*  GVY_MAVEN_MIRROR_URL: \$\{\{ vars\.GVY_MAVEN_MIRROR_URL \}\}/m, workflow);
    }
});

test('the Gradle Tooling API fixture resolves only its generated local Maven repository', () => {
    const fixture = 'build-tool/src/test/resources/test-gradle-project/';
    const build = readFileSync(new URL(fixture + 'build.gradle', root), 'utf8');
    const settings = readFileSync(new URL(fixture + 'settings.gradle', root), 'utf8');
    assert.match(build, /repositories\s*\{\s*maven\s*\{\s*url\s*=\s*rootProject\.file\('repo'\)\s*\}\s*\}/);
    assert.doesNotMatch(build + settings, /https?:\/\/|mavenCentral\s*\(|gradlePluginPortal\s*\(|GVY_MAVEN_MIRROR_URL/);
    assert.match(settings, /gradle\.startParameter\.offline\s*=\s*true/);
});
