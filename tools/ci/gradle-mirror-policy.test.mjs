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
    ['build-tool/src/test/resources/test-gradle-project/build.gradle', 1],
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
