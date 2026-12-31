// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test, { type TestContext } from 'node:test';

const root = new URL('../../', import.meta.url);
const read = (path: string): string => readFileSync(new URL(path, root), 'utf8');
const actionRef = 'uses: ./.github/actions/setup-maven-central-mirror';
const mirrorEnv = 'GVY_MAVEN_MIRROR_URL: ${{ vars.GVY_MAVEN_MIRROR_URL }}';

function jobBlock(workflow: string, name: string): string {
  const jobs = read(`.github/workflows/${workflow}`).split(/^jobs:\s*$/m)[1];
  const match = jobs?.match(new RegExp(`^  ${name}:\\s*\\n([\\s\\S]*?)(?=^  [\\w-]+:\\s*$|(?![\\s\\S]))`, 'm'));
  assert.ok(match, `missing job ${name}`);
  return match[1];
}

function requireMirrorBefore(block: string, testStep: string): void {
  const java = block.indexOf('uses: actions/setup-java@');
  const mirror = block.indexOf(actionRef);
  const tests = block.indexOf(testStep);
  assert.ok(java >= 0 && java < mirror && mirror < tests, testStep);
  assert.ok(block.includes(mirrorEnv), testStep);
}

test('all main CI workflow Maven CLI producers configure the mirror after setup-java', () => {
  for (const [job, testStep] of [
    ['build', 'Compile and Run Unit Tests'],
    ['no-batch-launch', 'Run the batch-file launch tests'],
    ['maven-release-lines', 'Run the installed-Maven integration test with each release'],
  ] as const) requireMirrorBefore(jobBlock('ci.yml', job), testStep);
});

test('nightly full unit tests configure the same mirror after setup-java', () => {
  requireMirrorBefore(jobBlock('nightly.yml', 'build'), 'Test and build current server');
});

test('release configures the mirror from workflow source before checking out a potentially older release tag', () => {
  const block = jobBlock('release.yml', 'build-release');
  requireMirrorBefore(block, './tools/release.sh build');
  const workflowRef = block.indexOf('ref: ${{ github.workflow_sha }}');
  const mirror = block.indexOf(actionRef);
  const releaseRef = block.indexOf('ref: ${{ needs.release-policy.outputs.tag_commit }}');
  assert.ok(workflowRef >= 0 && workflowRef < mirror && mirror < releaseRef);
  const checkout = block.slice(block.indexOf('- name: Checkout workflow source'), mirror);
  assert.match(checkout, /if: runner\.environment == 'github-hosted'/);
  const step = checkout.slice(checkout.lastIndexOf('- name:'));
  assert.match(step, /if: runner\.environment == 'github-hosted'/);
});

test('the shared action only replaces Maven user settings on GitHub-hosted runners', () => {
  const action = read('.github/actions/setup-maven-central-mirror/action.yml');
  assert.match(action, /^      if: runner\.environment == 'github-hosted'$/m);
});

function runInFixtureHome(t: TestContext, url: string, { githubEnvProvided = true }: { githubEnvProvided?: boolean } = {}) {
  const action = read('.github/actions/setup-maven-central-mirror/action.yml');
  const body = action.split('\n      run: |\n')[1];
  assert.ok(body, 'missing mirror configuration script');
  const lines = body.split('\n');
  assert.ok(lines.every((line) => !line || line.startsWith('        ')));
  const script = lines.map((line) => line.slice(8)).join('\n');
  const directory = mkdtempSync(join(tmpdir(), 'gvy-maven-mirror-'));
  t.after(() => rmSync(directory, { recursive: true, force: true }));
  const settings = join(directory, '.m2', 'settings.xml');
  const githubEnv = join(directory, 'github-env');
  writeFileSync(githubEnv, 'PREEXISTING=keep\n');
  mkdirSync(join(directory, '.m2'));
  writeFileSync(settings, '<settings/>\n');
  const result = spawnSync('bash', ['-e', '-o', 'pipefail', '-c', script], {
    encoding: 'utf8',
    env: { ...process.env, HOME: directory, GITHUB_ENV: githubEnvProvided ? githubEnv : '', GVY_MAVEN_MIRROR_URL: url },
  });
  return { result, xml: readFileSync(settings, 'utf8'), exported: readFileSync(githubEnv, 'utf8') };
}

function expectedSettings(id: string, url: string): string {
  return `<settings>
  <mirrors>
    <mirror>
      <id>${id}</id>
      <mirrorOf>central</mirrorOf>
      <url>${url}</url>
    </mirror>
  </mirrors>
</settings>
`;
}

test('default settings select the Google Maven Central mirror', (t) => {
  const url = 'https://maven-central.storage-download.googleapis.com/maven2/';
  const { result, xml, exported } = runInFixtureHome(t, '');
  assert.equal(result.status, 0);
  assert.equal(result.stdout, '');
  assert.equal(result.stderr, '');
  assert.equal(xml, expectedSettings('google-maven-central', url));
  assert.equal(exported, `PREEXISTING=keep\nGVY_MAVEN_MIRROR_URL=${url}\n`);
});

test('missing GitHub environment fails before replacing Maven settings', (t) => {
  const { result, xml, exported } = runInFixtureHome(t, '', { githubEnvProvided: false });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /GitHub Actions must provide GITHUB_ENV/);
  assert.equal(xml, '<settings/>\n');
  assert.equal(exported, 'PREEXISTING=keep\n');
});

test('owned HTTPS URL selects exactly one mirror without printing its URL', (t) => {
  const url = 'https://mirror.example.test:443/artifacts/maven2/';
  const { result, xml, exported } = runInFixtureHome(t, url);
  assert.equal(result.status, 0);
  assert.equal(result.stdout, '');
  assert.equal(result.stderr, '');
  assert.equal(xml, expectedSettings('gvy-owned-maven-central', url));
  assert.equal(exported, `PREEXISTING=keep\nGVY_MAVEN_MIRROR_URL=${url}\n`);
});

test('invalid or credential-bearing mirror URLs are rejected before settings are written', (t) => {
  for (const url of [
    'http://mirror.example.test/maven2',
    'https://user:password@mirror.example.test/maven2',
    'https://mirror.example.test/maven2?token=secret',
    'https://mirror.example.test/maven2</url>',
    'https://mirror.example.test/maven2\n',
  ]) {
    const { result, xml, exported } = runInFixtureHome(t, url);
    assert.equal(result.status, 1);
    assert.equal(result.stdout, '::error::GVY_MAVEN_MIRROR_URL must be a credential-free HTTPS repository URL\n');
    assert.equal(result.stderr, '');
    assert.equal(xml, '<settings/>\n');
    assert.equal(exported, 'PREEXISTING=keep\n');
  }
});

test('direct Central hosts cannot be selected as a configured mirror', (t) => {
  for (const url of [
    'https://repo.maven.apache.org/maven2/',
    'https://repo1.maven.org/maven2/',
    'https://central.sonatype.com/maven2/',
    'https://central.sonatype.org/maven2/',
    'https://REPO.MAVEN.APACHE.ORG.:443/maven2/',
    'https://repo1.maven.org:443',
    'https://repo1.maven.org./maven2/',
    'https://cache.REPO1.MAVEN.ORG/maven2/',
    'https://ossrh-staging-api.central.sonatype.com/maven2/',
  ]) {
    const { result, xml, exported } = runInFixtureHome(t, url);
    assert.equal(result.status, 1);
    assert.equal(result.stdout, '::error::GVY_MAVEN_MIRROR_URL cannot use a direct Maven Central host\n');
    assert.equal(result.stderr, '');
    assert.equal(xml, '<settings/>\n');
    assert.equal(exported, 'PREEXISTING=keep\n');
  }
});

test('Central host text within an independent mirror path or hostname is allowed', (t) => {
  for (const url of [
    'https://mirror.example.test/repo.maven.apache.org/maven2/',
    'https://repo1.maven.org.example.test/maven2/',
  ]) {
    const { result, xml, exported } = runInFixtureHome(t, url);
    assert.equal(result.status, 0);
    assert.equal(result.stdout, '');
    assert.equal(result.stderr, '');
    assert.equal(xml, expectedSettings('gvy-owned-maven-central', url));
    assert.equal(exported, `PREEXISTING=keep\nGVY_MAVEN_MIRROR_URL=${url}\n`);
  }
});
