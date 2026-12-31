// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import test from 'node:test';
import { execFileSync, spawnSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { classifyPaths } from './ci-applicability.mts';
import type { ApplicabilityReport } from './ci-applicability.mts';

test('known narrative changes exclude runtime suites with explicit reasons', () => {
  const report = classifyPaths(['README.md', 'AGENTS.md', 'docs/ci-diagnostics.md', 'kb/testing/plan.md', 'tests/e2e/README.md']);
  assert.equal(report.runMain, false);
  assert.equal(report.runBazel, false);
  assert.equal(report.runZed, false);
  assert.equal(report.paths.length, 5);
  assert.ok(report.paths.every((path) => path.reason === 'narrative documentation'));
});

test('fixtures and executable documentation are inputs regardless of extension', () => {
  for (const path of ['tests/e2e/resources/workspaces/foo/README.md', 'parser/core/src/test/resources/input.md',
    'docs/website/package.json', 'docs/website/src/content/docs/example.md', 'docs/schema.json', 'unknown.md',
    'tests/fixtures/example.bzl', 'parser/api/src/test/resources/BUILD.bazel', 'docs/fixtures/example.md',
    'README.sh', 'AGENTS.py', 'CONTRIBUTING.kt', 'LICENSE.json']) {
    const report = classifyPaths([path]);
    assert.equal(report.runMain, true, path);
    assert.equal(report.runBazel, true, path);
    assert.equal(report.runZed, false, path);
  }
});

test('documentation that tests read is an executable input', () => {
  for (const path of ['docs/user/jenkins.md', 'docs/lsp/server-stats.md']) {
    for (const pullRequest of [false, true]) {
      const report = classifyPaths([path], { pullRequest });
      assert.deepEqual([report.runMain, report.runBazel, report.runZed], [true, true, false], path);
      assert.equal(report.paths[0].reason, 'build or executable input');
    }
  }
  assert.equal(classifyPaths(['docs/user/diagnostics-formatting.md']).runMain, false, 'other user docs stay narrative');
});

test('Bazel configuration has its own required validation', () => {
  const report = classifyPaths(['.bazelrc', 'bazel/ci.bazelrc', 'parser/api/BUILD.bazel']);
  assert.equal(report.runMain, false);
  assert.equal(report.runBazel, true);
  assert.equal(report.runZed, false);
});

test('Zed executable, configuration and manifest inputs require only the Zed producer', () => {
  for (const path of ['editors/zed/src/lib.rs', 'editors/zed/src/tests.rs', 'editors/zed/Cargo.toml',
    'editors/zed/Cargo.lock', 'editors/zed/extension.toml', 'editors/zed/rust-toolchain.toml',
    'editors/zed/languages/groovy/config.toml', 'editors/zed/src/README.md',
    'editors/zed/fixtures/example.md', 'editors/zed/README.sh', 'editors/zed/LICENSE.json']) {
    const report = classifyPaths([path, 'docs/ci-diagnostics.md']);
    assert.deepEqual([report.runMain, report.runBazel, report.runZed], [false, false, true], path);
    assert.equal(report.paths.find(entry => entry.path === path)?.reason, 'Zed extension input');
  }
});

test('explicit Zed narrative files exclude runtime while mixed build inputs retain independent requirements', () => {
  for (const path of ['editors/zed/README.md', 'editors/zed/LICENSE', 'editors/zed/LICENSE.md', 'editors/zed/LICENSE.txt']) {
    const report = classifyPaths([path]);
    assert.deepEqual([report.runMain, report.runBazel, report.runZed], [false, false, false], path);
  }
  const cases: readonly [readonly string[], readonly [boolean, boolean, boolean]][] = [
    [['editors/zed/src/lib.rs', '.bazelrc'], [false, true, true]],
    [['gls/src/main/kotlin/Foo.kt'], [true, true, false]],
    [['editors/zed-other/src/lib.rs'], [true, true, false]],
    [['Makefile'], [true, true, true]],
    [['.github/workflows/ci.yml'], [true, true, true]],
  ];
  for (const [paths, expected] of cases) {
    const report = classifyPaths(paths);
    assert.deepEqual([report.runMain, report.runBazel, report.runZed], expected, paths.join(', '));
  }
});

test('new code and release branches cannot bypass validation', () => {
  for (const path of ['new-module/src/Foo.kt', 'build.gradle.kts', '.github/workflows/ci.yml', 'tools/ci/check-readiness.mts',
    'buildSrc/src/main/kotlin/Example.kt', 'buildSrc/build.gradle.kts',
    'gradle/plugins/settings.gradle.kts', 'gradle/plugins/build.gradle.kts',
    'gradle/plugins/src/main/kotlin/gvy.kotlin-library.gradle.kts']) {
    const report = classifyPaths(['CHANGELOG.md', path]);
    assert.equal(report.runMain, true);
    assert.equal(report.runBazel, true);
  }
});

test('empty change sets are conservative; invalid paths fail', () => {
  const report = classifyPaths([]);
  assert.deepEqual([report.runMain, report.runBazel, report.runZed], [true, true, true]);
  for (const path of ['', '../secret', '/absolute', 'foo/../bar', 'foo\u0000bar']) {
    assert.throws(() => classifyPaths([path]), /Invalid repository path/);
  }
});

test('CLI binds checkout and exact event revisions, including deleted and renamed fixtures', (t) => {
  // Tiny synthetic fixture repository, not a project checkout or clone.
  const dir = mkdtempSync(join(tmpdir(), 'gvy-applicability-test-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const git = (...args: string[]): string => execFileSync('git', args, { cwd: dir, encoding: 'utf8' }).trim();
  git('init', '-q');
  git('config', 'user.email', 'fixture@example.invalid');
  git('config', 'user.name', 'CI fixture');
  writeFileSync(join(dir, 'README.md'), 'narrative\n');
  git('add', 'README.md');
  git('commit', '-qm', 'fixture base');
  const base = git('rev-parse', 'HEAD');
  mkdirSync(join(dir, 'tests/fixtures'), { recursive: true });
  git('mv', 'README.md', 'tests/fixtures/README.md');
  git('commit', '-qm', 'fixture input');
  const source = git('rev-parse', 'HEAD');
  git('commit', '--allow-empty', '-qm', 'distinct tested revision');
  const tested = git('rev-parse', 'HEAD');
  const event = join(dir, 'event.json');
  const output = join(dir, 'output');
  const report = join(dir, 'report.json');
  writeFileSync(event, JSON.stringify({ pull_request: { base: { sha: base }, head: { sha: source } } }));
  const env = { ...process.env, GITHUB_EVENT_NAME: 'pull_request', GITHUB_EVENT_PATH: event, GITHUB_SHA: tested,
    GITHUB_RUN_ID: '123', GITHUB_RUN_ATTEMPT: '2', GITHUB_OUTPUT: output };
  const script = resolve('tools/ci/ci-applicability.mts');
  const result = spawnSync(process.execPath, [script, report], { cwd: dir, env, encoding: 'utf8' });
  assert.equal(result.status, 0, result.stderr);
  const receipt = JSON.parse(readFileSync(report, 'utf8')) as ApplicabilityReport;
  assert.deepEqual(receipt.paths.map(({ path }) => path), ['README.md', 'tests/fixtures/README.md']);
  assert.equal(receipt.context?.headSha, source);
  assert.equal(receipt.context?.testedSha, tested);
  assert.equal(receipt.context?.runId, '123');
  assert.equal(receipt.context?.runAttempt, '2');
  assert.match(readFileSync(output, 'utf8'), /run_main_ci=true/);
  assert.match(readFileSync(output, 'utf8'), /run_zed_ci=false/);
  assert.notEqual(spawnSync(process.execPath, [script, report], { cwd: dir,
    env: { ...env, GITHUB_SHA: source }, encoding: 'utf8' }).status, 0);
  writeFileSync(event, '{}');
  const manual = spawnSync(process.execPath, [script, report], { cwd: dir,
    env: { ...env, GITHUB_EVENT_NAME: 'workflow_dispatch' }, encoding: 'utf8' });
  assert.equal(manual.status, 0, manual.stderr);
  const manualReceipt = JSON.parse(readFileSync(report, 'utf8')) as ApplicabilityReport;
  assert.deepEqual(manualReceipt.paths, []);
  assert.deepEqual([manualReceipt.runMain, manualReceipt.runBazel, manualReceipt.runZed], [true, true, true]);
  assert.deepEqual(manualReceipt.context, { headSha: tested, testedSha: tested, runId: '123', runAttempt: '2' });
  writeFileSync(event, JSON.stringify({ pull_request: { base: {}, head: { sha: source } } }));
  assert.notEqual(spawnSync(process.execPath, [script, report], { cwd: dir, env, encoding: 'utf8' }).status, 0);
});

test('CLI includes deleted Zed manifests and both sides of fixtures renamed to narrative paths', (t) => {
  const dir = mkdtempSync(join(tmpdir(), 'gvy-zed-applicability-test-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const git = (...args: string[]): string => execFileSync('git', args, { cwd: dir, encoding: 'utf8' }).trim();
  git('init', '-q');
  git('config', 'user.email', 'fixture@example.invalid');
  git('config', 'user.name', 'CI fixture');
  mkdirSync(join(dir, 'editors/zed/src'), { recursive: true });
  writeFileSync(join(dir, 'editors/zed/src/README.md'), 'executable fixture\n');
  writeFileSync(join(dir, 'editors/zed/Cargo.toml'), '[package]\n');
  git('add', 'editors/zed/src/README.md', 'editors/zed/Cargo.toml');
  git('commit', '-qm', 'fixture base');
  const base = git('rev-parse', 'HEAD');
  git('mv', 'editors/zed/src/README.md', 'editors/zed/README.md');
  git('rm', '-q', 'editors/zed/Cargo.toml');
  git('commit', '-qm', 'fixture Zed rename and deletion');
  const source = git('rev-parse', 'HEAD');
  const event = join(dir, 'event.json');
  const output = join(dir, 'output');
  const report = join(dir, 'report.json');
  writeFileSync(event, JSON.stringify({ pull_request: { base: { sha: base }, head: { sha: source } } }));
  const result = spawnSync(process.execPath, [resolve('tools/ci/ci-applicability.mts'), report], {
    cwd: dir, encoding: 'utf8', env: { ...process.env, GITHUB_EVENT_NAME: 'pull_request',
      GITHUB_EVENT_PATH: event, GITHUB_SHA: source, GITHUB_RUN_ID: '123', GITHUB_RUN_ATTEMPT: '1', GITHUB_OUTPUT: output },
  });
  assert.equal(result.status, 0, result.stderr);
  const receipt = JSON.parse(readFileSync(report, 'utf8')) as ApplicabilityReport;
  assert.deepEqual(receipt.paths.map(({ path }) => path), [
    'editors/zed/Cargo.toml', 'editors/zed/README.md', 'editors/zed/src/README.md',
  ]);
  assert.deepEqual([receipt.runMain, receipt.runBazel, receipt.runZed], [false, false, true]);
  assert.equal(
    readFileSync(output, 'utf8'),
    'run_main_ci=false\nrun_maven_ci=false\nrun_launcher_ci=false\nrun_server_e2e_ci=false\nrun_proto_check=false\nrun_memory_sampler_check=false\nrun_bazel_ci=false\nrun_zed_ci=true\nrun_jetbrains_ci=false\n',
  );
});

test('JetBrains inputs and wrapper require the standalone producer', () => {
  for (const path of [
    'editors/jetbrains/build.gradle.kts',
    'editors/jetbrains/src/test/Foo.kt',
    'gradlew',
    'gradle/wrapper/gradle-wrapper.properties',
    'tools/ci/run-gradle.mts',
    'tools/ci/check-gradle-diagnostics.mts',
    'tools/ci/ci-applicability.mts',
    '.github/workflows/ci.yml',
  ]) {
    assert.equal(classifyPaths([path]).runJetbrains, true, path);
  }
  for (const path of [
    'editors/zed/src/lib.rs',
    'tools/ci/release-artifacts.test.mjs',
    'tools/ci/detekt-gvy-guard.test.mjs',
    'tools/ci/extension-paths.test.mjs',
  ]) {
    assert.equal(classifyPaths([path]).runJetbrains, false, path);
  }
  assert.equal(classifyPaths([]).runJetbrains, true);
});

test('all transitive tools/ci inputs of run-gradle.mts trigger the JetBrains producer', () => {
  const seen = new Set(['tools/ci/run-gradle.mts']);
  const queue = ['tools/ci/run-gradle.mts'];
  while (queue.length) {
    const file = queue.shift()!;
    const text = readFileSync(new URL(`../../${file}`, import.meta.url), 'utf8');
    for (const match of text.matchAll(/(?:from|import|URL\()\s*['"](\.\/[^'"]+)['"]/g)) {
      const target = `tools/ci/${match[1].slice(2)}`;
      if (!seen.has(target)) {
        seen.add(target);
        queue.push(target);
      }
    }
  }
  for (const file of seen) {
    assert.equal(classifyPaths([file]).runJetbrains, true, `${file} must trigger runJetbrains`);
  }
});

test('website, docs workflows and VS Code client paths narrow PR coverage without changing push coverage', () => {
  const websitePaths = ['docs/website/package.json', 'docs/website/bun.lock', 'docs/website/src/content/docs/example.mdx',
    'docs/website/scripts/generate.mts', 'docs/website/scripts/generate.mjs', 'docs/website/scripts/compat.cts',
    'docs/website/tests/e2e/fixtures.ts', 'docs/website/experiments/tests/journeys.spec.js',
    'docs/website/.gitignore', 'docs/website/public/favicon.svg', 'docs/website/tests/e2e/matrix.spec.ts-snapshots/home.png.license',
    '.github/workflows/docs.yml', '.github/workflows/docs-experiments.yml'];
  const clientPaths = ['editors/code/client/src/extension.ts', 'editors/code/client/src/features/fileExecution/javaArguments.ts',
    'editors/code/client/src/test/new.test.ts'];
  for (const path of websitePaths) {
    assert.deepEqual(applicability(classifyPaths([path], { pullRequest: true })), [false, false, false, false], path);
    assert.equal(classifyPaths([path], { pullRequest: true }).paths[0].reason, 'documentation website input');
  }
  for (const path of clientPaths) {
    assert.deepEqual(applicability(classifyPaths([path], { pullRequest: true })), [false, true, false, false], path);
    assert.equal(classifyPaths([path], { pullRequest: true }).paths[0].reason, 'VS Code client input');
  }
  for (const path of [...websitePaths, ...clientPaths]) {
    assert.deepEqual(applicability(classifyPaths([path], { pullRequest: false })), [true, true, false, false], path);
  }
  assert.deepEqual(applicability(classifyPaths([...websitePaths, ...clientPaths, 'README.md'], { pullRequest: true })),
    [false, true, false, false]);
});

function applicability({ runMain, runBazel, runZed, runJetbrains }: Pick<ApplicabilityReport, 'runMain' | 'runBazel' | 'runZed' | 'runJetbrains'>): [boolean, boolean, boolean, boolean] {
  return [runMain, runBazel, runZed, runJetbrains];
}

test('PR pruning retains shared runtime and build-system inputs', () => {
  const website = 'docs/website/src/styles/custom.css';
  const client = 'editors/code/client/src/extension.ts';
  for (const path of ['docs/user/jenkins.md', 'docs/lsp/server-stats.md', 'docs/fixtures/example.md', 'docs/schema.json',
    'editors/code/client/src/server/launchArgs.ts', 'editors/code/client/src/test/fixtures/gdsl-snippet-defaults.gdsl',
    'editors/code/client/src/test/fixtures/example.ts', 'editors/code/package.json', 'editors/code/tools/runtime-manifest.json',
    'editors/code/client/package.json', 'editors/code/client/src/unknown.bin', 'docs/website/src/new/Example.kt',
    'docs/website/src/build.gradle.kts', 'docs/website/src/BUILD.bazel', 'docs/website/src/gradle/libs.versions.toml',
    'docs/website/src/unknown.bin', 'new-module/src/Foo.kt']) {
    assert.deepEqual(applicability(classifyPaths([website, client, path], { pullRequest: true })), [true, true, false, false], path);
  }
  for (const path of ['docs/website/BUILD.bazel', 'editors/code/client/BUILD.bazel']) {
    assert.deepEqual(applicability(classifyPaths([website, path], { pullRequest: true })), [false, true, false, false], path);
  }
  assert.deepEqual(applicability(classifyPaths([website, 'editors/zed/src/lib.rs', 'editors/jetbrains/src/Foo.kt'],
    { pullRequest: true })), [false, false, true, true]);
  assert.deepEqual(applicability(classifyPaths([], { pullRequest: true })), [true, true, true, true]);
});

test('CLI retains exact PR receipts for website/client changes, renames and deleted shared inputs', (t) => {
  const dir = mkdtempSync(join(tmpdir(), 'gvy-pr-applicability-test-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const git = (...args: string[]): string => execFileSync('git', args, { cwd: dir, encoding: 'utf8' }).trim();
  git('init', '-q');
  git('config', 'user.email', 'fixture@example.invalid');
  git('config', 'user.name', 'CI fixture');
  const website = 'docs/website/src/styles/custom.css';
  const client = 'editors/code/client/src/extension.ts';
  const fixture = 'editors/code/client/src/test/fixtures/gdsl-snippet-defaults.gdsl';
  const launchArgs = 'editors/code/client/src/server/launchArgs.ts';
  for (const path of [website, client, fixture, launchArgs]) {
    mkdirSync(join(dir, path, '..'), { recursive: true });
    writeFileSync(join(dir, path), 'initial\n');
  }
  git('add', website, client, fixture, launchArgs);
  git('commit', '-qm', 'fixture base');
  const base = git('rev-parse', 'HEAD');
  const event = join(dir, 'event.json');
  const output = join(dir, 'output');
  const report = join(dir, 'report.json');
  const script = resolve('tools/ci/ci-applicability.mts');
  function run(eventName: string, baseSha: string, headSha: string): ApplicabilityReport {
    const payload = eventName === 'pull_request' ? { pull_request: { base: { sha: baseSha }, head: { sha: headSha } } }
      : eventName === 'push' ? { before: baseSha } : {};
    writeFileSync(event, JSON.stringify(payload));
    writeFileSync(output, '');
    const result = spawnSync(process.execPath, [script, report], { cwd: dir, encoding: 'utf8', env: {
      ...process.env, GITHUB_EVENT_NAME: eventName, GITHUB_EVENT_PATH: event, GITHUB_SHA: headSha,
      GITHUB_RUN_ID: '123', GITHUB_RUN_ATTEMPT: '2', GITHUB_OUTPUT: output,
    } });
    assert.equal(result.status, 0, result.stderr);
    const receipt = JSON.parse(readFileSync(report, 'utf8')) as ApplicabilityReport;
    assert.deepEqual(receipt.context, { headSha, testedSha: headSha, runId: '123', runAttempt: '2' });
    assert.equal(
      readFileSync(output, 'utf8'),
      `run_main_ci=${receipt.runMain}\nrun_maven_ci=${receipt.runMaven}\nrun_launcher_ci=${receipt.runLauncher}\nrun_server_e2e_ci=${receipt.runServerE2e}\nrun_proto_check=${receipt.runProtoCheck}\nrun_memory_sampler_check=${receipt.runMemorySamplerCheck}\nrun_bazel_ci=${receipt.runBazel}\nrun_zed_ci=${receipt.runZed}\nrun_jetbrains_ci=${receipt.runJetbrains}\n`,
    );
    return receipt;
  }
  writeFileSync(join(dir, website), 'updated\n');
  git('add', website);
  git('commit', '-qm', 'website only');
  const websiteHead = git('rev-parse', 'HEAD');
  const websiteReceipt = run('pull_request', base, websiteHead);
  assert.deepEqual(applicability(websiteReceipt), [false, false, false, false]);
  assert.deepEqual(websiteReceipt.paths, [{ path: website, reason: 'documentation website input' }]);
  assert.deepEqual(applicability(run('push', base, websiteHead)), [true, true, false, false]);
  writeFileSync(join(dir, client), 'updated\n');
  git('add', client);
  git('commit', '-qm', 'client only');
  const clientHead = git('rev-parse', 'HEAD');
  assert.deepEqual(applicability(run('pull_request', websiteHead, clientHead)), [false, true, false, false]);
  assert.deepEqual(applicability(run('pull_request', base, clientHead)), [false, true, false, false]);
  assert.deepEqual(applicability(run('push', websiteHead, clientHead)), [true, true, false, false]);
  assert.deepEqual(applicability(run('workflow_dispatch', base, clientHead)), [true, true, true, true]);
  const renamed = 'docs/website/public/gdsl-snippet-defaults.md';
  mkdirSync(join(dir, renamed, '..'), { recursive: true });
  git('mv', fixture, renamed);
  git('rm', '-q', launchArgs);
  git('commit', '-qm', 'rename fixture and delete launch input');
  const sharedHead = git('rev-parse', 'HEAD');
  const receipt = run('pull_request', base, sharedHead);
  assert.deepEqual(applicability(receipt), [true, true, false, false]);
  assert.deepEqual(receipt.paths.map(({ path }) => path), [renamed, website, client, launchArgs, fixture].sort());
  assert.equal(receipt.paths.find(({ path }) => path === renamed)?.reason, 'documentation website input');
  assert.equal(receipt.paths.find(({ path }) => path === fixture)?.reason, 'build or executable input');
  assert.equal(receipt.paths.find(({ path }) => path === launchArgs)?.reason, 'build or executable input');
});

test('granular PR scoping narrows maven, launcher and server E2E while keeping push conservative', () => {
  const subflags = (paths: readonly string[], pullRequest = true): [boolean, boolean, boolean, boolean] => {
    const r = classifyPaths(paths, { pullRequest });
    return [r.runMain, r.runMaven, r.runLauncher, r.runServerE2e];
  };
  // Unit tests & detekt rules: run build/lint + Bazel, skip maven/launcher/server-e2e on PR.
  for (const path of [
    'gls/src/test/kotlin/com/github/albertocavalcante/gvy/gls/HoverTest.kt',
    'tools/detekt-rules/src/main/kotlin/com/github/albertocavalcante/gvy/detekt/Rule.kt',
    'tools/lint/detekt.yml',
    'gls/detekt-baseline.xml',
    'bsp/bsp-core/src/main/kotlin/com/github/groovylsp/bsp/BspConnector.kt',
    'viz/desktop/src/main/kotlin/App.kt',
  ]) {
    assert.deepEqual(subflags([path], true), [true, false, false, false], `PR: ${path}`);
    assert.deepEqual(subflags([path], false), [true, true, true, true], `push: ${path}`);
  }
  // Parser/semantics/diagnostics prod edits need server E2E, not maven or launcher.
  for (const path of [
    'parser/core/src/main/kotlin/Foo.kt',
    'semantics/core/src/main/kotlin/Foo.kt',
    'diagnostics/codenarc/src/main/kotlin/Foo.kt',
    'tests/e2e/resources/scenarios/basic.yaml',
  ]) {
    assert.deepEqual(subflags([path], true), [true, false, false, true], `PR: ${path}`);
  }
  // gls/src/main language packages skip launcher on PR, while CLI/lifecycle/root files keep launcher.
  assert.deepEqual(
    subflags(['gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/hover/HoverProvider.kt'], true),
    [true, false, false, true],
  );
  for (const path of [
    'gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/LspCommand.kt',
    'gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/GroovyLanguageServer.kt',
    'gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/Main.kt',
    'gls/src/main/kotlin/Server.kt',
  ]) {
    assert.deepEqual(subflags([path], true), [true, false, true, true], `launcher PR: ${path}`);
  }
  // Protobuf and daemon memory sampler checks run on PR only for relevant inputs, always on push.
  assert.equal(classifyPaths(['gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/Foo.kt'], { pullRequest: true }).runProtoCheck, false);
  assert.equal(classifyPaths(['gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/Foo.kt'], { pullRequest: false }).runProtoCheck, true);
  assert.equal(classifyPaths(['schemas/src/main/proto/scip.proto'], { pullRequest: true }).runProtoCheck, true);
  assert.equal(classifyPaths(['indexer/scip/src/main/kotlin/Scip.kt'], { pullRequest: true }).runProtoCheck, true);
  assert.equal(classifyPaths(['build.gradle.kts'], { pullRequest: true }).runProtoCheck, true);
  assert.equal(classifyPaths(['gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/Foo.kt'], { pullRequest: true }).runMemorySamplerCheck, false);
  assert.equal(classifyPaths(['tools/ci/gradle-memory-probe.mts'], { pullRequest: true }).runMemorySamplerCheck, true);
  assert.equal(classifyPaths(['tools/ci/gradle-memory-probe.mjs'], { pullRequest: true }).runMemorySamplerCheck, true);
  assert.equal(classifyPaths(['tools/ci/run-gradle.mjs'], { pullRequest: true }).runMemorySamplerCheck, true);
  assert.equal(classifyPaths(['tools/ci/run-gradle.mts'], { pullRequest: true }).runMemorySamplerCheck, true);
  assert.equal(classifyPaths(['gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/services/Foo.kt'], { pullRequest: false }).runMemorySamplerCheck, true);
  // build-tool edits need maven + server E2E, not launcher.
  assert.deepEqual(subflags(['build-tool/src/main/kotlin/Maven.kt'], true), [true, true, false, true]);
  // launcher edits need launcher only among the three.
  assert.deepEqual(subflags(['launcher/src/commonMain/kotlin/Main.kt'], true), [true, false, true, false]);
  // Shared root build / CI / unknown paths stay conservative on PR.
  for (const path of ['build.gradle.kts', 'gradle/libs.versions.toml', '.github/workflows/ci.yml', 'new-module/src/Foo.kt']) {
    assert.deepEqual(subflags([path], true), [true, true, true, true], `conservative PR: ${path}`);
  }
});

test('.mts paths under docs/website and docs workflows skip JVM CI on PRs while tools .mts inputs stay gated', () => {
  for (const path of ['docs/website/scripts/build.mts', 'docs/website/src/utils/nav.mts', '.github/workflows/docs.yml', '.github/workflows/docs-experiments.yml']) {
    const pr = classifyPaths([path], { pullRequest: true });
    assert.deepEqual(applicability(pr), [false, false, false, false], `PR: ${path}`);
    assert.equal(pr.paths[0].reason, 'documentation website input');
    const push = classifyPaths([path], { pullRequest: false });
    assert.deepEqual(applicability(push), [true, true, false, false], `push: ${path}`);
  }
  for (const path of ['tools/ci/example.mts', 'tools/tsconfig.json']) {
    const pr = classifyPaths([path], { pullRequest: true });
    assert.deepEqual(applicability(pr), [true, true, false, false], `PR: ${path}`);
    assert.equal(pr.paths[0].reason, 'build or executable input');
  }
  const perfPr = classifyPaths(['tools/perf/example.mts'], { pullRequest: true });
  assert.deepEqual([perfPr.runMain, perfPr.runMaven, perfPr.runLauncher, perfPr.runProtoCheck], [true, false, false, false]);
});
