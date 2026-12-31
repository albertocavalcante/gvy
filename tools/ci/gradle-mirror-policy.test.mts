// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

interface GradleGuard {
    path: string;
    hosts: string[];
    pattern: RegExp;
}

const root = new URL('../../', import.meta.url);
const policyFiles = new Map<string, number>([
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
    let expectedGuard: string | undefined;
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

test('the Lint job disables the explicit Central fallback in CI', () => {
    const workflow = readFileSync(new URL('.github/workflows/ci.yml', root), 'utf8');
    const step = workflow.split('- name: Run Lint\n')[1]?.split(/\n\s*- name:/)[0];
    assert.ok(step, 'Run Lint');
    assert.match(step, /GVY_MAVEN_CENTRAL_FALLBACK: 'false'/, 'Run Lint');
});

const centralHosts = ['repo1.maven.org', 'repo.maven.apache.org', 'central.sonatype.com', 'central.sonatype.org'];

// The URL pattern and host list are read from each Gradle guard, so weakening a script weakens what is tested here.
function gradleGuards(): GradleGuard[] {
    return [...policyFiles].flatMap(([path, expected]) => {
        const source = readFileSync(new URL(path, root), 'utf8');
        const guards = [...source.matchAll(/val centralHosts =\s*listOf\(([^)]*)\)\s*val httpsMirror =\s*endpoint != null && host != null &&\s*Regex\("((?:[^"\\]|\\.)*)"\)\.matches\(mirror\) &&\s*endpoint\.port in -1\.\.65535 &&\s*centralHosts\.none \{ host == it \|\| host\.endsWith\("\.\$it"\) \}/g)];
        assert.equal(guards.length, expected, path);
        return guards.map(([, hosts, pattern]) => ({
            path,
            hosts: [...hosts.matchAll(/"([^"]*)"/g)].map((match) => match[1]),
            // A Kotlin literal without interpolation reads as a JSON string; matches() is a full match.
            pattern: new RegExp(`^(?:${JSON.parse(`"${pattern}"`) as string})$`),
        }));
    });
}

// Models the Gradle httpsMirror condition: full pattern match, port range, then the host list.
function gradleAllows({ pattern, hosts }: GradleGuard, value: string): boolean {
    if (!pattern.test(value)) return false;
    const [name, port] = value.slice('https://'.length).split('/')[0].split(':');
    const host = name.toLowerCase().replace(/\.+$/, '');
    return (port === undefined || Number(port) <= 65535) &&
        !hosts.some((origin) => host === origin || host.endsWith('.' + origin));
}

test('every Gradle guard rejects Central and anything but credential-free HTTPS', () => {
    for (const guard of gradleGuards()) {
        assert.deepEqual(guard.hosts, centralHosts, guard.path);
        for (const url of [
            ...centralHosts.flatMap((host) => [`https://${host}/maven2/`, `https://sub.${host}/maven2/`]),
            'https://REPO1.maven.org.:443/maven2/',
            'https://user:password@mirror.example.com/maven2/',
            'https://mirror.example.com/maven2/?token=secret',
            'http://mirror.example.com/maven2/',
            'https://mirror.example.com:65536/maven2/',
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
            assert.equal(gradleAllows(guard, url), false, `${guard.path}: ${JSON.stringify(url)}`);
        }
        assert.equal(gradleAllows(guard, googleMirror), true, guard.path);
        assert.equal(gradleAllows(guard, 'https://mirror.example.com:443/maven2/'), true, guard.path);
    }
});

test('the configured CI mirror endpoint passes every Gradle guard', () => {
    const configured = process.env.GVY_MAVEN_MIRROR_URL;
    if (configured) {
        // A repository variable is public configuration. Never echo an invalid value.
        for (const guard of gradleGuards()) {
            assert.ok(gradleAllows(guard, configured), 'Invalid GVY_MAVEN_MIRROR_URL');
        }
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
