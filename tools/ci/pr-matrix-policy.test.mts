// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

const workflow = readFileSync(new URL('../../.github/workflows/ci.yml', import.meta.url), 'utf8');
const launcher = readFileSync(new URL('../../.github/workflows/ci-launcher.yml', import.meta.url), 'utf8');
const fullMatrix = ['ubuntu-24.04', 'macos-15', 'windows-2022'];

function job(source: string, name: string): string {
  const match = source.match(new RegExp(`^  ${name}:\\n([\\s\\S]*?)(?=^  [\\w-]+:|(?![\\s\\S]))`, 'm'));
  assert.ok(match, `missing ${name}`);
  return match[1];
}

// Check the literal event switch and both JSON branches, not a general expression evaluator.
function platforms(name: string): { pullRequest: string[]; otherEvents: string[] } {
  const block = job(workflow, name);
  const match = block.match(/^        os: \$\{\{ fromJSON\(github\.event_name == 'pull_request' && '([^']+)' \|\| '([^']+)'\) \}\}$/m);
  assert.ok(match, `${name}: expected a pull-request-only matrix switch`);
  return { pullRequest: JSON.parse(match[1]) as string[], otherEvents: JSON.parse(match[2]) as string[] };
}

test('PR matrix retains the real Windows batch canary and both Maven path conventions', () => {
  assert.deepEqual(platforms('no-batch-launch'), {
    pullRequest: ['windows-2022'], otherEvents: fullMatrix,
  });
  assert.deepEqual(platforms('maven-release-lines'), {
    pullRequest: ['ubuntu-24.04', 'windows-2022'], otherEvents: fullMatrix,
  });
  assert.match(job(workflow, 'no-batch-launch'), /name: Require that the canary mvn\.cmd never ran \(Windows\)/);
});

test('PR smoke always covers Linux scorecard and startup gates; non-PR keeps every OS', () => {
  assert.deepEqual(platforms('smoke-test'), {
    pullRequest: ['ubuntu-24.04'], otherEvents: fullMatrix,
  });
  assert.match(job(workflow, 'smoke-test'), /name: Gate removed or disabled scenarios/);
  assert.match(job(workflow, 'smoke-test'), /name: Measure startup phases of the packaged JAR/);
});

test('distinct E2E shards and native binaries keep their existing matrix', () => {
  assert.match(job(workflow, 'e2e-test'), /^        shard: \[0, 1, 2\]$/m);
  const targets = [...job(launcher, 'native').matchAll(/^            target: (\S+)$/gm)].map(match => match[1]);
  assert.deepEqual(targets, ['linuxX64', 'macosArm64', 'mingwX64']);
});

test('all narrowed matrices still feed the unconditional required readiness check', () => {
  const validation = job(workflow, 'validate');
  assert.match(validation, /^    name: Validation Check$/m);
  assert.match(validation, /^    if: always\(\)$/m);
  const needs = validation.match(/^    needs: \[([^\]]+)\]$/m)?.[1].split(',').map(name => name.trim());
  for (const name of ['no-batch-launch', 'maven-release-lines', 'smoke-test', 'e2e-test', 'launcher']) {
    assert.ok(needs?.includes(name), `${name} missing from Validation Check`);
  }
});
