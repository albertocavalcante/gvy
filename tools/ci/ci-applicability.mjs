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
  'tools/ci/read-evidence.mjs',
  'tools/ci/run-gradle.mjs',
  'tools/ci/windows-evidence.mjs',
  'tools/ci/windows-private-root.mjs',
]);
// CodeNarc tests load the documented `.codenarc` snippet (#1477); startup smoke tests read the server-stats contract.
const executableDocs = new Set(['docs/user/jenkins.md', 'docs/lsp/server-stats.md']);
// Website code, content and assets have their own build/browser tests. Unknown inputs stay conservative.
const websiteInput = /^docs\/website\/(?:.*\.(?:astro|css|html|js|mjs|cjs|ts|tsx|jsx|json|md|mdx|svg|png|jpe?g|webp|gif|ico|woff2?|ya?ml|license)|(?:.*\/)?(?:bun\.lockb?|\.gitignore))$/;
// The Jenkins test and startup stats consume client files from the JVM CI jobs.
const clientSource = /^editors\/code\/client\/src\/.*\.ts$/;
const clientFixture = /(?:^|\/)(?:resources|fixtures|snapshots|workspaces|testdata)(?:\/|$)/;
const clientLaunchArgs = 'editors/code/client/src/server/launchArgs.ts';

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
  return {
    schemaVersion: 1,
    runMain: !classified.length || classified.some(({ reason }) => reason === 'build or executable input'),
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
  appendFileSync(process.env.GITHUB_OUTPUT, `run_main_ci=${report.runMain}\nrun_bazel_ci=${report.runBazel}\nrun_zed_ci=${report.runZed}\nrun_jetbrains_ci=${report.runJetbrains}\n`);
  console.log(`Gradle applicable: ${report.runMain}; Bazel applicable: ${report.runBazel}; Zed applicable: ${report.runZed}; ${report.paths.length} changed paths.`);
}
