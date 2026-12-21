// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { isReleaseVersion, releaseSettings } from './release-version.mjs';

const repository = new URL('../../', import.meta.url);
const read = path => readFileSync(new URL(path, repository), 'utf8');

test('the unified release has a present simple version file and matching package versions', () => {
  const config = JSON.parse(read('tools/release-please/config.json')).packages['.'];
  const version = JSON.parse(read('tools/release-please/manifest.json'))['.'];
  assert.equal(config['release-type'], 'simple');
  assert.ok(isReleaseVersion(version), 'manifest must contain a valid release version');

  // The simple strategy does not create this file; its updater writes only the version and newline.
  assert.equal(read(config['version-file'] ?? 'version.txt'), `${version}\n`);

  for (const path of ['build.gradle.kts', 'editors/code/package.json']) {
    assert.ok(config['extra-files'].includes(path), `${path} must be updated by the unified release`);
  }
  const gradleVersion = read('build.gradle.kts').match(/^\s*val baseVersion\s*=\s*"([^"]+)"/m)?.[1];
  assert.equal(gradleVersion, version, 'Gradle base version must match the release manifest');
  assert.equal(JSON.parse(read('editors/code/package.json')).version, version,
    'extension version must match the release manifest');
});


test('stable publication requires explicit owner opt-in', () => {
  for (const supported of ['', 'false', 'TRUE']) {
    assert.throws(() => releaseSettings('v0.1.0', supported, false), /supported releases are on hold/i);
  }
  const stable = releaseSettings('v0.1.0', 'true', false);
  assert.equal(stable.is_prerelease, false);
  assert.equal(stable.make_latest, true);
  assert.equal(releaseSettings('v0.1.0', 'true', true).make_latest, false);
});

test('all SemVer prereleases stay off the supported channel', () => {
  for (const [tag, label] of [
    ['v0.1.0-alpha', 'Alpha'], ['v0.6.0-beta.1', 'Beta'], ['v0.6.0-rc.1', 'Release candidate'],
    ['v0.6.0-preview.1', 'Prerelease'],
  ]) {
    for (const draft of [false, true]) {
      const settings = releaseSettings(tag, '', draft);
      assert.equal(settings.tag_name, tag);
      assert.equal(settings.is_prerelease, true);
      assert.equal(settings.is_draft, draft);
      assert.equal(settings.make_latest, false);
      assert.equal(settings.release_name, `Groovy DevTools ${tag} — ${label}`);
    }
  }
  assert.equal(releaseSettings('0.1.0-rc.1', '', false).tag_name, 'v0.1.0-rc.1');
  assert.equal(releaseSettings('vscode-groovy-v0.1.0-rc.1', '', false).version_no_v, '0.1.0-rc.1');
  assert.throws(() => releaseSettings('main', '', false), /Invalid release tag/);
  assert.throws(() => releaseSettings('v0.1.0-rc..1', '', false), /Invalid release tag/);
  assert.throws(() => releaseSettings('v0.1.0-rc.1.lock', '', false), /Invalid release tag/);
});

test('release policy gates the workflow and every stable-only publisher', () => {
  const continuous = read('.github/workflows/release-please.yml');
  const workflow = read('.github/workflows/release.yml');
  assert.match(continuous, /  release-please:\n    if: vars\.GVY_ENABLE_SUPPORTED_RELEASES == 'true'/);
  assert.match(workflow, /  release-policy:\n[\s\S]*?ALLOW_SUPPORTED_RELEASES: \$\{\{ vars\.GVY_ENABLE_SUPPORTED_RELEASES \}\}/);
  assert.match(workflow, /  build-release:\n[\s\S]*?needs: release-policy/);
  assert.match(workflow, /  create-release:\n[\s\S]*?needs: \[release-policy, build-release, smoke-test\]/);
  const stableOnly = /needs\.create-release\.outputs\.is_prerelease == 'false' && needs\.create-release\.outputs\.is_draft == 'false'/;
  assert.match(workflow.match(/^  publish-homebrew:\n[\s\S]*?(?=^  publish-extension:)/m)[0], stableOnly);
  assert.match(workflow.match(/^  publish-extension:\n[\s\S]*?^    if: [^\n]+/m)[0], stableOnly);
  assert.match(workflow.match(/- name: Publish to VS Code Marketplace\n[^\n]+/)[0], stableOnly);
  const create = workflow.match(/- name: Create GitHub release\n[\s\S]*?(?=^    - name: Release summary)/m)[0];
  assert.match(create, /prerelease: .*needs\.release-policy\.outputs\.is_prerelease/);
  assert.match(create, /make_latest: .*needs\.release-policy\.outputs\.make_latest/);
  assert.match(create, /files: \|\n\s+dist\/\*/);
  const upload = workflow.match(/- name: Upload VSIX to release\n[\s\S]*$/)[0];
  assert.match(upload, /prerelease: .*needs\.create-release\.outputs\.is_prerelease/);
  assert.match(upload, /make_latest: .*needs\.create-release\.outputs\.make_latest/);
});
