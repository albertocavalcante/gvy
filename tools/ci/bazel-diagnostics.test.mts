// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';
import test from 'node:test';
import { collectDiagnostics, evaluate, expandDiagnosticExceptions } from './bazel-diagnostics.mts';
import type { DiagnosticEvaluation, DiagnosticException } from './bazel-diagnostics.mts';

const now = new Date('2026-11-11T00:00:00Z');
const diagnostic = '[//indexer/scip:scip_proto] generated/scip/Descriptor.kt:226:9: warning: duplicate branch condition in \'when\'.';
const exception: DiagnosticException = {
  diagnostic,
  owner: 'build tooling maintainers',
  issue: 'https://github.com/albertocavalcante/gvy/issues/1',
  reason: 'Wire emits duplicate branches for numeric aliases.',
  nextAction: 'Verify an upstream generator fix.',
  acceptance: 'Generated code compiles without this warning.',
  expires: '2026-12-11',
};

test('deduplicates worker replay and normalizes only generated temporary paths', () => {
  const line = `/tmp/random/_kotlinc/target/temp/_srcjars/scip/Descriptor.kt:226:9: warning: duplicate branch condition in 'when'.`;
  assert.deepEqual(collectDiagnostics(`INFO: From KotlinCompile //indexer/scip:scip_proto { kt: 0 }:\n\u001b[35m${line}\u001b[0m\n${line}`), [diagnostic]);
  assert.deepEqual(collectDiagnostics(`src/Descriptor.kt:226:9: warning: duplicate branch condition in 'when'.`),
    [`src/Descriptor.kt:226:9: warning: duplicate branch condition in 'when'.`]);
});

test('the same generated warning in a different action target is new debt', () => {
  const line = `/tmp/random/_srcjars/scip/Descriptor.kt:226:9: warning: duplicate branch condition in 'when'.`;
  const found = collectDiagnostics(`INFO: From KotlinCompile //indexer/scip:scip_proto { kt: 0 }:\n${line}\nINFO: From KotlinCompile //other:proto { kt: 0 }:\n${line}`);
  assert.equal(found.length, 2);
  assert.equal(evaluate(found, [exception], now).unexpected.length, 1);
});

test('timeout sizing advice stays attributable while host-specific elapsed times normalize', () => {
  const advice = 'WARNING: //build-tool:build-tool_test: Test execution time (20.8s excluding execution overhead) outside of range for MODERATE tests. Consider setting timeout="short" or size="small".';
  assert.deepEqual(collectDiagnostics(advice), collectDiagnostics(advice.replace('20.8s', '52.6s')));
  assert.notDeepEqual(collectDiagnostics(advice), collectDiagnostics(advice.replace('//build-tool:build-tool_test', '//other:test')));
  assert.notDeepEqual(collectDiagnostics(advice), collectDiagnostics(advice.replace('timeout="short"', 'timeout="long"')));
  assert.equal(collectDiagnostics('There were tests whose specified size is too big. Use the --test_verbose_timeout_warnings command line option to see which ones these are.').length, 1);
});

test('catches compiler, repository, dependency and unknown warning formats', () => {
  const result = collectDiagnostics([
    'INFO: Build completed successfully, 12 total actions',
    'Writing scip.Index to bazel-out/bin/generated',
    'DEBUG: x.bzl:1:2: Found duplicate artifact versions',
    'DEBUG: Repo wire indicated that a canonical reproducible form can be obtained by modifying arguments integrity = "sha256-abc"',
    'DEBUG: x.bzl:2:3: WARNING: disabling workers',
    ' ** Please remove the following dependencies: @maven//:unused from //some:target',
    ' ** Please add the following dependencies:',
    '@@//common:common to //some:test',
    'new-tool: warning: unexpected warning',
  ].join('\n'));
  assert.equal(result.length, 6);
  assert.ok(result.some(value => value.includes('@@//common:common to //some:test')));
});

test('fails on every unaccounted diagnostic, including another path with the same warning', () => {
  assert.equal(evaluate([diagnostic], [exception], now).ok, true);
  assert.equal(evaluate([diagnostic.replace('Descriptor.kt', 'Other.kt')], [exception], now).ok, false);
  assert.equal(evaluate(['WARNING: new'], [], now).ok, false);
});

test('requires ownership, issue, impact, next action, acceptance and expiry', () => {
  for (const field of Object.keys(exception)) {
    const invalid: Record<string, unknown> = { ...exception };
    delete invalid[field];
    assert.throws(() => evaluate([], [invalid], now), /exception/i);
  }
  assert.throws(() => evaluate([], [{ ...exception, expires: '2026-11-10' }], now), /expired/i);
  assert.throws(() => evaluate([], [{ ...exception, expires: '2026-02-31' }], now), /date/i);
  assert.throws(() => evaluate([], [exception, exception], now), /duplicate/i);
});

test('CLI fails closed for absent, empty, incomplete and newly noisy logs and writes reports', t => {
  const dir = mkdtempSync(join(tmpdir(), 'gvy-diagnostics-test-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const baseline = join(dir, 'baseline.json');
  const log = join(dir, 'build.log');
  const report = join(dir, 'report');
  writeFileSync(baseline, JSON.stringify([]));
  const run = () => spawnSync(process.execPath, ['tools/ci/bazel-diagnostics.mts', '--baseline', baseline,
    '--report', report, log], {
    encoding: 'utf8', env: { ...process.env, GITHUB_STEP_SUMMARY: join(dir, 'github-step-summary.md') },
  });
  assert.notEqual(run().status, 0);
  writeFileSync(log, '');
  assert.notEqual(run().status, 0);
  writeFileSync(log, 'INFO: Analyzing targets');
  assert.notEqual(run().status, 0);
  writeFileSync(log, 'WARNING: new\nINFO: Build completed successfully, 1 total action\n');
  assert.notEqual(run().status, 0);
  assert.match(readFileSync(join(report, 'summary.md'), 'utf8'), /WARNING: new/);
  writeFileSync(log, 'INFO: Build completed successfully, 1 total action\n');
  assert.equal(run().status, 0);
  assert.equal(JSON.parse(readFileSync(join(report, 'diagnostics.json'), 'utf8')).ok, true);
  assert.match(readFileSync(join(dir, 'github-step-summary.md'), 'utf8'), /Bazel diagnostic accountability/);
});

test('a failed build still reports its warnings when the subsequent test log is missing', t => {
  const dir = mkdtempSync(join(tmpdir(), 'gvy-diagnostics-test-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const baseline = join(dir, 'baseline.json');
  const log = join(dir, 'build.log');
  const report = join(dir, 'report');
  const expires = new Date(Date.now() + 30 * 86400000).toISOString().slice(0, 10);
  writeFileSync(baseline, JSON.stringify([
    { ...exception, expires },
    { ...exception, expires, diagnostic: diagnostic.replace('Descriptor.kt', 'Other.kt') },
  ]));
  writeFileSync(log, 'WARNING: newly introduced warning\nERROR: build failed\n');
  const result = spawnSync(process.execPath, ['tools/ci/bazel-diagnostics.mts', '--baseline', baseline,
    '--report', report, log, join(dir, 'missing-test.log')], {
    encoding: 'utf8', env: { ...process.env, GITHUB_STEP_SUMMARY: join(dir, 'github-step-summary.md') },
  });
  assert.notEqual(result.status, 0);
  const evidence = JSON.parse(readFileSync(join(report, 'diagnostics.json'), 'utf8')) as DiagnosticEvaluation;
  assert.deepEqual(evidence.unexpected, ['WARNING: newly introduced warning']);
  assert.equal(evidence.exceptions.length, 2);
  const summary = readFileSync(join(report, 'summary.md'), 'utf8');
  assert.match(summary, /2 exact exceptions/);
  assert.equal(summary.split(exception.reason).length - 1, 1);
  assert.match(readFileSync(join(dir, 'github-step-summary.md'), 'utf8'), /WARNING: newly introduced warning/);
});

test('the real Bazel ledger is valid through its expiry day and tolerates timing-dependent advice that a run omits', () => {
  const rawLedger = JSON.parse(readFileSync(new URL('./bazel-diagnostics.json', import.meta.url), 'utf8')) as { schemaVersion: number };
  assert.equal(rawLedger.schemaVersion, 2);
  const ledger = expandDiagnosticExceptions(rawLedger);
  const timeout = ledger.find(entry => entry.issue.endsWith('/1607'));
  assert.ok(timeout, 'expected Bazel timeout advice entry (#1607)');
  assert.match(timeout.diagnostic, /^WARNING: \/\/build-tool:build-tool_test: Test execution time \(<elapsed>s excluding/);
  // A fast run emits the advice; a slower one does not. An exception a run does not match is not a failure.
  const others = ledger.filter(entry => entry !== timeout).map(entry => entry.diagnostic);
  for (const diagnostics of [others, [...others, timeout.diagnostic]]) {
    assert.equal(evaluate(diagnostics, ledger, new Date('2027-03-01T23:59:59Z')).ok, true);
  }
  assert.throws(() => evaluate(others, ledger, new Date('2027-03-02T00:00:00Z')), /Expired exception/);
});

test('expandDiagnosticExceptions expands schemaVersion 2 grouped ledgers and rejects malformed input', () => {
  const v2 = {
    schemaVersion: 2,
    groups: [
      {
        id: 'sample-group',
        owner: 'build tooling maintainers',
        issue: 'https://github.com/albertocavalcante/gvy/issues/1599',
        expires: '2027-03-01',
        reason: ['First line of reason.', 'Second line of reason.'],
        nextAction: 'Single string next action.',
        acceptance: ['Acceptance line.'],
        diagnostics: [
          'WARNING: first diagnostic',
          { diagnostic: 'WARNING: second diagnostic', requiresProof: 'native-provisioning-v1' },
        ],
      },
    ],
  };
  const expanded = expandDiagnosticExceptions(v2);
  assert.equal(expanded.length, 2);
  assert.deepEqual(expanded[0], {
    diagnostic: 'WARNING: first diagnostic',
    owner: 'build tooling maintainers',
    issue: 'https://github.com/albertocavalcante/gvy/issues/1599',
    reason: 'First line of reason. Second line of reason.',
    nextAction: 'Single string next action.',
    acceptance: 'Acceptance line.',
    expires: '2027-03-01',
  });
  assert.equal(expanded[1].requiresProof, 'native-provisioning-v1');
  assert.equal(evaluate(['WARNING: first diagnostic'], v2, new Date('2026-12-31T00:00:00Z')).ok, true);

  const malformed: readonly [unknown, RegExp][] = [
    [{ schemaVersion: 3, groups: [] }, /Unsupported diagnostic ledger schemaVersion/],
    [{ schemaVersion: 2, groups: [], extra: true }, /Unknown diagnostic ledger key/],
    [{ schemaVersion: 2, groups: [{ ...v2.groups[0], id: 'Bad_Id' }] }, /kebab-case id/],
    [{ schemaVersion: 2, groups: [v2.groups[0], v2.groups[0]] }, /Duplicate diagnostic group id/],
    [{ schemaVersion: 2, groups: [{ ...v2.groups[0], diagnostics: [] }] }, /nonempty diagnostics array/],
    [{ schemaVersion: 2, groups: [{ ...v2.groups[0], reason: [] }] }, /Exception requires reason/],
    [{ schemaVersion: 2, groups: [{ ...v2.groups[0], unknownKey: 1 }] }, /Unknown diagnostic group key/],
    [{ schemaVersion: 2, groups: [{ ...v2.groups[0], diagnostics: [{ diagnostic: 'x', bogus: 1 }] }] }, /Unknown diagnostic item key/],
  ];
  for (const [bad, pattern] of malformed) {
    assert.throws(() => expandDiagnosticExceptions(bad), pattern);
  }
});
