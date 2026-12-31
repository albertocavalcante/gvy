// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { isReleaseVersion, releaseSettings } from './release-version.mts';

const repository = new URL('../../', import.meta.url);
const read = (path: string): string => readFileSync(new URL(path, repository), 'utf8');

test('the unified release has a present simple version file and matching package versions', () => {
  const config = (JSON.parse(read('tools/release-please/config.json')) as {
    packages: { '.': { 'release-type': string; 'version-file'?: string; 'extra-files': string[] } };
  }).packages['.'];
  const version = (JSON.parse(read('tools/release-please/manifest.json')) as Record<string, string>)['.'];
  assert.equal(config['release-type'], 'simple');
  assert.ok(isReleaseVersion(version), 'manifest must contain a valid release version');

  // The simple strategy does not create this file; its updater writes only the version and newline.
  assert.equal(read(config['version-file'] ?? 'version.txt'), `${version}\n`);

  for (const path of ['build.gradle.kts', 'editors/code/package.json']) {
    assert.ok(config['extra-files'].includes(path), `${path} must be updated by the unified release`);
  }
  const gradleVersion = read('build.gradle.kts').match(/^\s*val baseVersion\s*=\s*"([^"]+)"/m)?.[1];
  assert.equal(gradleVersion, version, 'Gradle base version must match the release manifest');
  assert.equal((JSON.parse(read('editors/code/package.json')) as { version: string }).version, version,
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
  ] as const) {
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
  const homebrew = workflow.match(/^  publish-homebrew:\n[\s\S]*?(?=^  publish-extension:)/m)?.[0];
  const extension = workflow.match(/^  publish-extension:\n[\s\S]*?^    if: [^\n]+/m)?.[0];
  const marketplace = workflow.match(/- name: Publish to VS Code Marketplace\n[^\n]+/)?.[0];
  const create = workflow.match(/- name: Create GitHub release\n[\s\S]*?(?=^    - name: Release summary)/m)?.[0];
  assert.ok(homebrew); assert.match(homebrew, stableOnly);
  assert.ok(extension); assert.match(extension, stableOnly);
  assert.ok(marketplace); assert.match(marketplace, stableOnly);
  assert.ok(create);
  assert.match(create, /prerelease: .*needs\.release-policy\.outputs\.is_prerelease/);
  assert.match(create, /make_latest: .*needs\.release-policy\.outputs\.make_latest/);
  assert.match(create, /files: \|\n\s+dist\/gls-/);
  assert.match(create, /dist\/gvy-/);
  assert.doesNotMatch(workflow.slice(workflow.indexOf('  publish-extension:')), /action-gh-release/);
});

test('remote tag qualification pins lightweight and annotated tags and rejects moves or deletion', t => {
  const root = mkdtempSync(join(tmpdir(), 'gvy-release-ref-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const remote = join(root, 'remote');
  const client = join(root, 'client');
  const git = (cwd: string, ...args: string[]): string => {
    const result = spawnSync('git', ['-c', 'commit.gpgSign=false', '-c', 'tag.gpgSign=false', ...args], { cwd, encoding: 'utf8' });
    assert.equal(result.status, 0, result.stdout + result.stderr);
    return result.stdout.trim();
  };
  git(root, 'init', '--quiet', remote);
  git(root, 'init', '--quiet', client);
  git(remote, 'config', 'user.name', 'Release fixture');
  git(remote, 'config', 'user.email', 'fixture@example.invalid');
  git(remote, 'commit', '--allow-empty', '-m', 'First');
  const first = git(remote, 'rev-parse', 'HEAD');
  git(remote, 'commit', '--allow-empty', '-m', 'Second');
  const second = git(remote, 'rev-parse', 'HEAD');
  git(client, 'remote', 'add', 'origin', remote);
  const tag = 'v0.1.0-rc.1';
  const command = (expected = '') => spawnSync(process.execPath,
    [fileURLToPath(new URL('./release-version.mts', import.meta.url)), '--tag-commit', tag, expected],
    { cwd: client, encoding: 'utf8' });
  git(remote, 'tag', tag, first);
  assert.equal(command().stdout.trim(), `tag_commit=${first}`);
  assert.equal(command(first).status, 0);
  git(remote, 'tag', '-f', '-a', '-m', 'Candidate', tag, first);
  assert.equal(command().stdout.trim(), `tag_commit=${first}`);
  git(remote, 'tag', '-f', tag, second);
  assert.notEqual(command(first).status, 0);
  assert.match(command(first).stderr, /Release tag does not match the expected source commit/);
  git(remote, 'tag', '-d', tag);
  assert.notEqual(command(first).status, 0);
  assert.match(command(first).stderr, /Release tag is absent/);
});

test('release workflow rechecks the tag before and after attachment and verifies the exact artifact set', () => {
  const workflow = read('.github/workflows/release.yml');
  assert.match(workflow, /tag_commit: \$\{\{ steps\.tag\.outputs\.tag_commit \}\}/);
  assert.match(workflow, /ref: \$\{\{ needs\.release-policy\.outputs\.tag_commit \}\}/);
  const create = workflow.slice(workflow.indexOf('  create-release:'), workflow.indexOf('  publish-homebrew:'));
  const verify = create.indexOf('--verify');
  const sign = create.indexOf('Generate provenance attestation for JAR');
  const check = create.indexOf('Verify release tag before publication');
  const publish = create.indexOf('Create GitHub release');
  const post = create.indexOf('Verify release tag after publication');
  assert.ok(verify >= 0 && verify < sign && sign < check && check < publish && publish < post);
  assert.match(create, /target_commitish: .*needs\.build-release\.outputs\.build_commit/);
  for (const path of ['dist/gls-', 'dist/gvy-', 'dist/release.json', 'dist/checksums.txt']) {
    assert.ok(create.includes(path), path);
  }
  assert.match(create, /fail_on_unmatched_files: true/);
});
