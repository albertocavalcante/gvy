// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { appendFileSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const narrative = /^(?:(?:README|AGENTS|CONTRIBUTING|REVIEW|CHANGELOG)\.md|LICENSE(?:\.md|\.txt)?|(?:kb|\.agent)\/.*\.md|docs\/(?!website\/).*\.md)$/;
const bazelOnly = /^(?:\.bazel(?:rc|version|ignore)|bazel\/.*\.bazelrc|(?:.*\/)?BUILD(?:\.bazel)?|.*\.bzl|MODULE\.bazel(?:\.lock)?|third_party\/patches\/.*)$/;
const executableTree = /(?:^|\/)(?:src|resources|fixtures|snapshots|workspaces|testdata)(?:\/|$)/;
const knownNarrative = new Set(['tests/e2e/README.md', 'editors/zed/README.md',
  'editors/zed/LICENSE', 'editors/zed/LICENSE.md', 'editors/zed/LICENSE.txt']);
const sharedZedInputs = new Set(['Makefile', '.github/workflows/ci.yml']);
// Transitive tools/ci inputs executed by the JetBrains Gradle producer (plus applicability itself).
const sharedJetbrainsCiInputs = new Set([
  'tools/ci/bazel-diagnostics.mjs',
  'tools/ci/check-gradle-diagnostics.mjs',
  'tools/ci/ci-applicability.mjs',
  'tools/ci/gradle-diagnostics.json',
  'tools/ci/gradle-jetbrains-diagnostics.json',
  'tools/ci/gradle-launch.mjs',
  'tools/ci/gradle-memory-options.mjs',
  'tools/ci/gradle-memory-probe.mjs',
  'tools/ci/native-provisioning-diagnostics.json',
  'tools/ci/native-provisioning.mjs',
  'tools/ci/read-evidence.mts',
  'tools/ci/run-gradle.mjs',
  'tools/ci/windows-evidence.mts',
  'tools/ci/windows-private-root.mjs',
]);
// CodeNarc tests load the documented `.codenarc` snippet (#1477); startup smoke tests read the server-stats contract.
const executableDocs = new Set(['docs/user/jenkins.md', 'docs/lsp/server-stats.md']);
// Website code, content and assets have their own build/browser tests. Unknown inputs stay conservative.
const websiteInput = /^docs\/website\/(?:.*\.(?:astro|css|html|js|mjs|cjs|ts|mts|cts|tsx|jsx|json|md|mdx|svg|png|jpe?g|webp|gif|ico|woff2?|ya?ml|license)|(?:.*\/)?(?:bun\.lockb?|\.gitignore))$/;
// The Jenkins test and startup stats consume client files from the JVM CI jobs.
const clientSource = /^editors\/code\/client\/src\/.*\.ts$/;
const clientFixture = /(?:^|\/)(?:resources|fixtures|snapshots|workspaces|testdata)(?:\/|$)/;
const clientLaunchArgs = 'editors/code/client/src/server/launchArgs.ts';

const unitTestTree = /^(?:[^/]+(?:\/[^/]+)*)\/src\/(?:test|jvmTest|commonTest)\//;
const detektOrLintInput = /^(?:tools\/detekt-rules\/|tools\/lint\/|.*\/detekt-baseline(?:-[^/]+)?\.xml$)/;
const mavenOwnModule = /^(?:build-tool|common\/concurrent|bsp\/maven-bsp|tools\/test-logging)\//;
const mavenIndependentModule = /^(?:gls|parser|semantics|semantics-native|diagnostics|jenkins|dsl|ext|fmt|indexer|markdown|reports|source|viz|repl|jupyter|refactor|bsp\/bsp-core|launcher|tests|schemas|jvm-metadata|test-utils|editors\/code|tools\/detekt-rules|tools\/lint|tools\/perf|tools\/quality|tools\/jenkins-extractor)\//;
const launcherOwnModule = /^(?:launcher|common\/concurrent)\//;
const launcherIndependentModule = /^(?:parser|semantics|semantics-native|diagnostics|jenkins|dsl|ext|fmt|indexer|markdown|reports|source|viz|repl|jupyter|refactor|bsp|build-tool|tests|schemas|jvm-metadata|test-utils|editors\/code|tools\/detekt-rules|tools\/lint|tools\/perf|tools\/quality|tools\/jenkins-extractor)\//;
// Pure language-feature packages inside gls do not affect the native launcher's JVM spawn/CLI contract.
const glsLauncherIndependent = /^gls\/src\/main\/kotlin\/com\/github\/albertocavalcante\/gvy\/gls\/(?!cli\/|execution\/|Main\.kt$|GroovyLanguageServer\.kt$|ParentProcessWatchdog\.kt$|RuntimeFacts\.kt$)/;
const serverE2eIndependentModule = /^(?:viz\/desktop|repl|jupyter|refactor|bsp|launcher|jvm-metadata|tools\/jenkins-extractor)\//;
const protoIndependentModule = /^(?:gls|parser|semantics|semantics-native|diagnostics|jenkins|dsl|ext|fmt|indexer\/core|markdown|reports|source|viz|repl|jupyter|refactor|bsp|build-tool|launcher|tests|jvm-metadata|test-utils|editors\/code|tools\/detekt-rules|tools\/lint|tools\/perf|tools\/quality|tools\/jenkins-extractor)\//;
const memorySamplerInput = /^(?:tools\/ci\/(?:gradle-memory-.*|run-gradle\.(?:mjs|mts))|\.github\/workflows\/ci\.yml)$/;

/** Unknown inputs are conservatively tested. Fixtures are never excluded by suffix. */
export function classifyPaths(paths, { pullRequest = false } = {}) {
  const classified = [...new Set(paths)].sort().map((path) => {
    if (typeof path !== 'string' || !path || path.startsWith('/') || path.includes('\0') || path.split('/').includes('..')) {
      throw new Error(`Invalid repository path: ${JSON.stringify(path)}`);
    }
    const reason = knownNarrative.has(path) ? 'narrative documentation'
      : path.startsWith('editors/zed/') ? 'Zed extension input'
      : path.startsWith('editors/jetbrains/') ? 'JetBrains extension input'
      : pullRequest && websiteInput.test(path) ? 'documentation website input'
      : pullRequest && clientSource.test(path) && !clientFixture.test(path) && path !== clientLaunchArgs ? 'VS Code client input'
      : executableTree.test(path) || executableDocs.has(path) ? 'build or executable input'
      : narrative.test(path) ? 'narrative documentation' : bazelOnly.test(path) ? 'Bazel configuration' : 'build or executable input';
    return { path, reason };
  });
  const mainInputs = classified.filter(({ reason }) => reason === 'build or executable input').map(({ path }) => path);
  const runMain = !classified.length || mainInputs.length > 0;
  const runMaven = !pullRequest || !classified.length ? runMain : mainInputs.some(
    path => !detektOrLintInput.test(path) && !(unitTestTree.test(path) && !mavenOwnModule.test(path)) && !mavenIndependentModule.test(path),
  );
  const runLauncher = !pullRequest || !classified.length ? runMain : mainInputs.some(
    path => !detektOrLintInput.test(path) && !(unitTestTree.test(path) && !launcherOwnModule.test(path)) && !launcherIndependentModule.test(path) && !glsLauncherIndependent.test(path),
  );
  const runServerE2e = !pullRequest || !classified.length ? runMain : mainInputs.some(
    path => !detektOrLintInput.test(path) && !(unitTestTree.test(path) && !path.startsWith('tests/')) && !serverE2eIndependentModule.test(path),
  );
  const runProtoCheck = !pullRequest || !classified.length ? runMain : mainInputs.some(
    path => !detektOrLintInput.test(path) && !protoIndependentModule.test(path),
  );
  const runMemorySamplerCheck = !pullRequest || !classified.length ? runMain : mainInputs.some(
    path => memorySamplerInput.test(path),
  );
  return {
    schemaVersion: 1,
    runMain,
    runMaven,
    runLauncher,
    runServerE2e,
    runProtoCheck,
    runMemorySamplerCheck,
    runBazel: !classified.length || classified.some(({ reason }) => reason === 'build or executable input' || reason === 'Bazel configuration' || reason === 'VS Code client input'),
    runZed: !classified.length || classified.some(({ path, reason }) => reason === 'Zed extension input' || sharedZedInputs.has(path)),
    runJetbrains: !classified.length || classified.some(({ path, reason }) => reason === 'JetBrains extension input' || path === '.github/workflows/ci.yml' || path.startsWith('gradle/wrapper/') || sharedJetbrainsCiInputs.has(path) || path === 'gradlew'),
    paths: classified,
  };
}

// Only pure Kotlin language implementation edits can defer duplicate native editor legs to main.
// Keep full coverage for unknown inputs, client/build/runtime edits, and OS-sensitive source paths.
const languageSources = [
  /^gls\/src\/(?:main|test)\/kotlin\/com\/github\/albertocavalcante\/gvy\/gls\/providers\/(?:completion|hover|folding|highlight|selection|semantictokens|inlayhints|symbols)\/.*\.kt$/,
  /^parser\/api\/src\/(?:main|test)\/kotlin\/com\/github\/albertocavalcante\/groovyparser\/api\/(?:model|internal\/ast)\/.*\.kt$/,
  /^parser\/core\/src\/(?:main|test)\/kotlin\/com\/github\/albertocavalcante\/groovyparser\/ast\/.*\.kt$/,
  /^semantics\/core\/src\/(?:main|test)\/kotlin\/com\/github\/albertocavalcante\/gvy\/semantics\/(?:calculator\/.*|[^/]+)\.kt$/,
];
const nativeSource = /(?:^|\/)(?:cli|execution|runtime|native|platform)(?:\/|$)|(?:Process|FileSystem|Path|Runtime|Platform|Windows|Watchdog)[^/]*\.kt$/i;

export function extensionNativeMatrixRequired(paths) {
  const { paths: classified } = classifyPaths(paths);
  return !classified.length || classified.some(({ path, reason }) =>
    reason !== 'narrative documentation' && (!languageSources.some(pattern => pattern.test(path)) || nativeSource.test(path)));
}

const git = (...args) => execFileSync('git', args, { encoding: 'utf8', maxBuffer: 16 * 1024 * 1024 }).trim();
const sha = (value) => typeof value === 'string' && /^[a-f0-9]{40}$/.test(value);

export function changedPaths(eventName, event, testedSha) {
  let base;
  let head = testedSha;
  let range = '..';
  if (eventName === 'pull_request') {
    base = event.pull_request?.base?.sha;
    head = event.pull_request?.head?.sha;
    range = '...';
  } else if (eventName === 'push') {
    base = event.before;
    if (base === '0'.repeat(40)) return [];
  } else if (eventName === 'workflow_dispatch') return [];
  else throw new Error(`Unsupported applicability event: ${eventName}`);
  if (!sha(base) || !sha(head)) throw new Error('Missing exact base/head revision.');
  // No rename detection: both the removed and added paths must influence applicability.
  return execFileSync('git', ['diff', '--name-only', '-z', '--no-renames', `${base}${range}${head}`],
    { encoding: 'utf8', maxBuffer: 16 * 1024 * 1024 }).split('\0').filter(Boolean);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const testedSha = git('rev-parse', 'HEAD');
  if (testedSha !== process.env.GITHUB_SHA) throw new Error('Checkout does not match the workflow revision.');
  const event = JSON.parse(readFileSync(process.env.GITHUB_EVENT_PATH, 'utf8'));
  const eventName = process.env.GITHUB_EVENT_NAME;
  const report = classifyPaths(changedPaths(eventName, event, testedSha), { pullRequest: eventName === 'pull_request' });
  report.context = {
    headSha: event.pull_request?.head?.sha ?? testedSha,
    testedSha,
    runId: process.env.GITHUB_RUN_ID,
    runAttempt: process.env.GITHUB_RUN_ATTEMPT,
  };
  const output = process.argv[2];
  if (!output || !process.env.GITHUB_OUTPUT) throw new Error('Usage: node ci-applicability.mjs REPORT.json (GitHub Actions context required).');
  mkdirSync(dirname(output), { recursive: true });
  writeFileSync(output, `${JSON.stringify(report, null, 2)}\n`);
  appendFileSync(
    process.env.GITHUB_OUTPUT,
    `run_main_ci=${report.runMain}\nrun_maven_ci=${report.runMaven}\nrun_launcher_ci=${report.runLauncher}\nrun_server_e2e_ci=${report.runServerE2e}\nrun_proto_check=${report.runProtoCheck}\nrun_memory_sampler_check=${report.runMemorySamplerCheck}\nrun_bazel_ci=${report.runBazel}\nrun_zed_ci=${report.runZed}\nrun_jetbrains_ci=${report.runJetbrains}\n`,
  );
  console.log(`Gradle applicable: ${report.runMain} (maven=${report.runMaven}, launcher=${report.runLauncher}, e2e=${report.runServerE2e}, proto=${report.runProtoCheck}, memSampler=${report.runMemorySamplerCheck}); Bazel applicable: ${report.runBazel}; Zed applicable: ${report.runZed}; ${report.paths.length} changed paths.`);
}
