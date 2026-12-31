// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

const workflow = readFileSync(new URL('../../.github/workflows/ci.yml', import.meta.url), 'utf8');
const mainJobOutputs: Record<string, string> = {
  lint: 'run_main_ci',
  build: 'run_main_ci',
  'no-batch-launch': 'run_maven_ci',
  'maven-release-lines': 'run_maven_ci',
  'e2e-test': 'run_server_e2e_ci',
};
const mainJobs = Object.keys(mainJobOutputs);
const jobs = ['bazel', ...mainJobs, 'launcher', 'zed', 'dependency-check'];

function jobBlock(source: string, name: string): string | undefined {
  return source.match(new RegExp(`^  ${name}:\\n([\\s\\S]*?)(?=^  [a-z][a-z-]*:|$(?![\\s\\S]))`, 'm'))?.[1];
}

// Check the small set of conditions used by these jobs, not arbitrary Actions expressions.
function hasLicenseGate(block: string | undefined, name: string): boolean {
  if (!block) return false;
  const needs = block.match(/^    needs: \[([^\]]+)\]/m)?.[1].split(',').map(value => value.trim());
  if (!needs?.includes('license')) return false;
  const expression = (block.match(/^    if: \|\n((?:      .*\n)+)/m)?.[1]
    ?? block.match(/^    if: (.+)$/m)?.[1] ?? '').replace(/\s+/g, ' ').trim();
  const guard = "needs.license.result == 'success' && ";
  const prefix = mainJobs.includes(name) ? `!cancelled() && ${guard}` : guard;
  if (!expression.startsWith(prefix)) return false;
  const rest = expression.slice(prefix.length);
  if (mainJobs.includes(name)) {
    const output = mainJobOutputs[name];
    const main = `needs.check-paths.result == 'success' && needs.check-paths.outputs.${output} == 'true' && needs.check-paths.outputs.provisioning_triggered != 'true'`;
    return rest === main;
  }
  if (name === 'launcher' || name === 'zed') {
    const output = name === 'launcher' ? 'run_launcher_ci' : 'run_zed_ci';
    return rest === `(needs.check-paths.outputs.${output} == 'true' || github.event_name == 'workflow_dispatch')`;
  }
  if (name === 'dependency-check') return rest === "github.ref == 'refs/heads/main'";
  const output = name === 'bazel' ? 'run_bazel_ci' : 'run_main_ci';
  return rest === `needs.check-paths.outputs.${output} == 'true'`;
}

test('expensive jobs depend on and require successful license compliance', () => {
  for (const name of jobs) assert.equal(hasLicenseGate(jobBlock(workflow, name), name), true, name);
});

test('contract rejects removed dependencies and guards that permit a bypass', () => {
  for (const name of jobs) {
    const block = jobBlock(workflow, name);
    assert.ok(block, name);
    const withoutNeed = block.replace(/\blicense\b(?=\])/, 'other-job');
    assert.notEqual(withoutNeed, block, name);
    assert.equal(hasLicenseGate(withoutNeed, name), false, `${name}: missing dependency`);
    const bypass = block.replace("needs.license.result == 'success' &&", "needs.license.result == 'success' ||");
    assert.notEqual(bypass, block, name);
    assert.equal(hasLicenseGate(bypass, name), false, `${name}: OR bypass`);
  }
  for (const name of ['launcher', 'zed']) {
    const block = jobBlock(workflow, name);
    assert.ok(block, name);
    const ungrouped = block.replace(' && (needs.check-paths', ' && needs.check-paths')
      .replace("github.event_name == 'workflow_dispatch')", "github.event_name == 'workflow_dispatch'");
    assert.notEqual(ungrouped, block, name);
    assert.equal(hasLicenseGate(ungrouped, name), false, `${name}: ungrouped dispatch`);
  }
});

test('check-paths declares the provisioning output that the main jobs and readiness read', () => {
  const block = jobBlock(workflow, 'check-paths');
  assert.ok(block, 'missing check-paths');
  assert.match(block, /^      provisioning_triggered: \$\{\{ steps\.exit-early\.outputs\.provisioning_triggered \}\}$/m);
  assert.match(block, /^        id: exit-early$/m);
});

test('check-paths stays lightweight and Lint runs as a parallel job on JDK 17', () => {
  const paths = jobBlock(workflow, 'check-paths');
  const lint = jobBlock(workflow, 'lint');
  assert.ok(paths, 'missing check-paths');
  assert.ok(lint, 'missing lint');
  assert.doesNotMatch(paths, /gradle\/actions\/setup-gradle@/);
  assert.doesNotMatch(paths, /lint_verified:/);
  assert.match(lint, /^        run: node tools\/ci\/run-gradle\.mts .*--producer lint lint /m);
  assert.match(lint, /java-version: 17$/m);
});
