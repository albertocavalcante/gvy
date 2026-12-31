// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { posix } from 'node:path';
import test from 'node:test';
import { classifyPaths, extensionNativeMatrixRequired } from './ci-applicability.mts';

const source = readFileSync(new URL('../../.github/workflows/extension.yml', import.meta.url), 'utf8');
const readme = 'tests/e2e/README.md';

// Inspect the actual workflow's explicit block lists; unsupported syntax must require deliberate review.
function ignoresFor(event: 'push' | 'pull_request'): string[] {
  const lines = source.split('\n');
  const start = lines.indexOf(`  ${event}:`);
  assert.notEqual(start, -1, `missing ${event} event`);
  const block: string[] = [];
  for (const line of lines.slice(start + 1)) {
    if (/^\S|^  \S/.test(line)) break;
    block.push(line);
  }
  const at = block.indexOf('    paths-ignore:');
  assert.notEqual(at, -1, `missing ${event} paths-ignore`);
  const patterns: string[] = [];
  for (const line of block.slice(at + 1)) {
    if (!line.trim() || line.trimStart().startsWith('#')) continue;
    if (!line.startsWith('      - ')) break;
    const match = line.match(/^      - '([^']+)'$/);
    assert.ok(match, `unexpected ${event} filter scalar: ${line}`);
    patterns.push(match[1]);
  }
  assert.ok(patterns.length, `empty ${event} ignore list`);
  return patterns;
}

// The reviewed filters use only literals, * and **; no general GitHub-expression evaluator is claimed.
function ignored(patterns: readonly string[], path: string): boolean {
  return patterns.some(pattern => posix.matchesGlob(path, pattern));
}

for (const event of ['push', 'pull_request'] as const) {
  test(`${event}: existing narrative exclusions remain`, () => {
    const patterns = ignoresFor(event);
    for (const path of ['README.md', 'docs/installation.md', 'kb/testing/plan.md', 'editors/zed/README.md']) {
      assert.ok(ignored(patterns, path), path);
    }
  });

  test(`${event}: the harness guide avoids the extension server build`, () => {
    assert.ok(ignored(ignoresFor(event), readme));
  });

  test(`${event}: executable fixtures and source still trigger extension validation`, () => {
    const patterns = ignoresFor(event);
    for (const path of [
      'tests/e2e/resources/scenarios/initialize-basic.yaml',
      'tests/e2e/resources/snapshots/hover/println.md',
      'tests/e2e/resources/workspaces/project/README.md',
      'tests/lsp-client/resources/frame.md',
      'tests/e2e/kotlin/example/ScenarioTest.kt',
      'tests/e2e/README.md.groovy',
      'gls/src/main/kotlin/example/Server.kt',
      'editors/code/client/src/extension.ts',
      'editors/code/client/src/test/extension.test.ts',
      'editors/code/client/src/test/fixtures/gdsl-snippet-defaults.gdsl',
      '.github/workflows/extension.yml',
    ]) {
      assert.equal(ignored(patterns, path), false, path);
    }
  });

  test(`${event}: a guide plus an executable input still triggers validation`, () => {
    const patterns = ignoresFor(event);
    const changed = [readme, 'tests/e2e/resources/snapshots/hover/println.md'];
    assert.ok(changed.some(path => !ignored(patterns, path)));
  });

  test(`${event}: exclusions are limited to independent inputs`, () => {
    const expected = ['*.md', 'docs/**', 'kb/**', 'editors/zed/**', readme];
    if (event === 'pull_request') {
      expected.push(
        'editors/jetbrains/**',
        'MODULE.bazel',
        'MODULE.bazel.lock',
        '.bazelrc',
        '.bazelversion',
        '.bazelignore',
        '**/src/test/kotlin/**',
        '**/src/test/java/**',
        '**/src/test/groovy/**',
        '**/src/test/resources/**',
        '**/src/jvmTest/**',
        '**/src/commonTest/**',
        'tools/detekt-rules/**',
        'tools/lint/**',
        '**/detekt-baseline.xml',
        '**/BUILD.bazel',
        '**/BUCK',
        '.buckconfig',
        '.buckroot',
        'third_party/buck2/**',
        'viz/desktop/**',
        'repl/**',
        'jupyter/**',
        'refactor/**',
        'tools/jenkins-extractor/**',
        '.github/workflows/ci-bazel.yml',
        '.github/workflows/ci-buck2.yml',
        '.github/workflows/ci-launcher.yml',
        '.github/workflows/actions-lint.yml',
        '.github/workflows/license-ordering.yml',
        '.github/workflows/codeql.yml',
        '.github/workflows/docs.yml',
        '.github/workflows/docs-experiments.yml',
      );
    }
    assert.deepEqual(ignoresFor(event), expected);
  });
}

function job(name: string): string {
  const match = source.match(new RegExp(`^  ${name}:\\n([\\s\\S]*?)(?=^  [\\w-]+:|$(?![\\s\\S]))`, 'm'));
  assert.ok(match, `missing ${name} job`);
  return match[1];
}

test('pull requests retain Linux source and packaged tests; main retains native matrices', () => {
  assert.match(job('validate'), /runs-on: ubuntu-24\.04/);
  assert.match(job('validate'), /pnpm run test:all/);
  assert.match(job('validate'), /Test packaged GDSL, navigation and file execution/);
  assert.match(job('build-server'), /fetch-depth: 0/);
  assert.ok(job('build-server').includes('test "$(git rev-parse HEAD)" = "$GITHUB_SHA"'));
  assert.match(job('build-server'), /eventName !== 'pull_request'/);
  assert.match(job('build-server'), /extensionNativeMatrixRequired\(changedPaths/);
  assert.match(job('test-matrix'), /if: needs\.build-server\.outputs\.full_native_matrix != 'false'/);
  assert.match(job('test-matrix'), /os: \[windows-2025, macos-26\]/);
  assert.match(job('package'), /if: needs\.build-server\.outputs\.full_native_matrix != 'false'/);
  assert.match(job('package'), /os: \[macos-26, windows-2025\]/);
  assert.match(job('package'), /Test packaged GDSL, navigation and file execution/);
});

test('full native editor matrix applies to native, client, build and unknown inputs', () => {
  for (const path of ['editors/code/client/src/extension.ts', 'editors/code/client/src/features/fileExecution/javaArguments.ts',
    'gls/src/main/kotlin/example/execution/FileExecutionPlanner.kt', 'gls/src/main/kotlin/example/ParentProcessWatchdog.kt',
    'gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/hover/WorkspacePath.kt', 'gls/build.gradle.kts', 'launcher/src/main/kotlin/Foo.kt',
    'parser/native/src/main/kotlin/Foo.kt', '.github/workflows/extension.yml', 'new-module/src/main/kotlin/Foo.kt',
    'gradle/libs.versions.toml', 'gls/src/main/resources/native-runtime.json',
    'gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/compilation/WorkspaceManager.kt',
    'gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/sources/JdkSourceResolver.kt',
    'diagnostics/codenarc/src/main/kotlin/com/github/albertocavalcante/gvy/diagnostics/codenarc/TempTreeCleanup.kt',
    'parser/core/src/main/kotlin/com/github/albertocavalcante/groovyparser/SourceRoot.kt']) {
    assert.equal(extensionNativeMatrixRequired([path]), true, path);
  }
  assert.equal(extensionNativeMatrixRequired([]), true);
  for (const path of ['gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/providers/hover/HoverProvider.kt',
    'parser/core/src/main/kotlin/com/github/albertocavalcante/groovyparser/ast/Node.kt',
    'semantics/core/src/main/kotlin/com/github/albertocavalcante/gvy/semantics/SemanticType.kt']) {
    assert.equal(extensionNativeMatrixRequired([path, 'README.md']), false, path);
    assert.equal(extensionNativeMatrixRequired([path, 'editors/code/package.json']), true, path);
  }
});

test('Bazel-only root configuration uses the required Bazel producer without a Gradle server rebuild', () => {
  const patterns = ignoresFor('pull_request');
  for (const path of ['MODULE.bazel', 'MODULE.bazel.lock', '.bazelrc', '.bazelversion', '.bazelignore']) {
    assert.ok(ignored(patterns, path), path);
    assert.equal(ignored(ignoresFor('push'), path), false, path);
    const { runMain, runBazel } = classifyPaths([path]);
    assert.equal(runMain, false, path);
    assert.equal(runBazel, true, path);
  }
  for (const path of ['gradle/libs.versions.toml', 'settings.gradle.kts', 'gls/build.gradle.kts', 'editors/code/client/src/extension.ts']) {
    const mixed = ['MODULE.bazel', path];
    assert.ok(mixed.some(changed => !ignored(patterns, changed)), path);
    assert.equal(classifyPaths(mixed).runMain, true, path);
  }
});

test('JetBrains-only PRs use their own required producer', () => {
  const path = 'editors/jetbrains/src/main/kotlin/example/Plugin.kt';
  assert.ok(ignored(ignoresFor('pull_request'), path));
  const { runMain, runBazel, runJetbrains } = classifyPaths([path]);
  assert.equal(runMain, false);
  assert.equal(runBazel, false);
  assert.equal(runJetbrains, true);
  assert.ok([path, 'editors/code/package.json'].some(changed => !ignored(ignoresFor('pull_request'), changed)));
});

test('JVM unit tests, detekt rules, Bazel/Buck2 files and non-gls modules skip Extension CI on PRs only', () => {
  const prPatterns = ignoresFor('pull_request');
  const pushPatterns = ignoresFor('push');
  for (const path of [
    'gls/src/test/kotlin/com/github/albertocavalcante/gvy/gls/HoverTest.kt',
    'parser/core/src/test/java/ExampleTest.java',
    'gls/src/test/resources/fixture.groovy',
    'tools/detekt-rules/src/main/kotlin/ExampleRule.kt',
    'tools/lint/detekt.yml',
    'gls/detekt-baseline.xml',
    'gls/BUILD.bazel',
    'gls/BUCK',
    'viz/desktop/src/main/kotlin/App.kt',
    'repl/src/main/kotlin/Repl.kt',
    'jupyter/kernel-core/src/main/kotlin/Kernel.kt',
    'refactor/src/main/kotlin/Refactor.kt',
    'tools/jenkins-extractor/src/main/kotlin/Extractor.kt',
  ]) {
    assert.equal(ignored(prPatterns, path), true, `PR should ignore ${path}`);
    assert.equal(ignored(pushPatterns, path), false, `push must still test ${path}`);
  }
  for (const path of [
    'editors/code/client/src/test/extension.test.ts',
    'gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/Server.kt',
    'parser/core/src/main/kotlin/Example.kt',
  ]) {
    assert.equal(ignored(prPatterns, path), false, `PR must still run Extension CI for ${path}`);
  }
});
