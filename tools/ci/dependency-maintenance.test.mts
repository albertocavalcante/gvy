// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  checkCoverPaths,
  evaluate,
  fingerprint,
  formatLatestHistory,
  inventory,
  LEDGER_DIR,
  LEGACY_LEDGER_PATH,
  loadLedger,
  MANUAL_SOURCES_PATH,
  OVERDUE_ESCALATION_DAYS,
  overdueMarkdown,
  recordPath,
  type DiscoveredSource,
  type HistoryEntry,
  type MaintenanceRecord,
  type ManualSource,
} from './dependency-maintenance.mts';

const today = new Date('2026-11-11T22:00:00Z');
const source: DiscoveredSource = { id: 'MODULE.bazel:archive_override:rules_kotlin', sha256: 'a'.repeat(64) };
const historyEntry = (overrides: Record<string, unknown> = {}): HistoryEntry => ({
  date: '2026-11-11',
  kind: 'initial',
  summary: ['Release metadata inspected; integration has not run.'],
  ...overrides,
} as HistoryEntry);
const record = (): MaintenanceRecord => ({
  id: 'kotlin-fork', issue: 'https://github.com/albertocavalcante/gvy/issues/1618',
  responsibleScope: 'Bazel maintainers', reason: 'Official compiler prebuilt was unavailable.',
  upstreamStatus: 'Released; integration pending.', upstreamTrigger: 'Official 2.3.0 is available.',
  lastVerified: '2026-11-11', reviewDue: '2026-11-18',
  evidence: ['https://github.com/bazel-contrib/rules_kotlin/releases/tag/v2.3.0'],
  removalCriteria: 'Official graph and tests pass without fork.', nextAction: 'Run candidate integration.',
  sources: [{ ...source }],
  history: [historyEntry()],
});

function writeLedgerDir(root: string, records: readonly MaintenanceRecord[], manualSources: readonly ManualSource[] = []): void {
  const dir = join(root, LEDGER_DIR);
  mkdirSync(dir, { recursive: true });
  writeFileSync(join(root, MANUAL_SOURCES_PATH), `${JSON.stringify(manualSources, null, 2)}\n`);
  for (const entry of records) {
    writeFileSync(join(root, recordPath(entry.id)), `${JSON.stringify(entry, null, 2)}\n`);
  }
}

test('valid exact accounting is independent of logs and warm caches', () => {
  assert.equal(evaluate([source], [record()], today).ok, true);
});

test('missing, changed, stale and duplicate sources fail', () => {
  assert.match(evaluate([source], [], today).errors.join('\n'), /Untracked/);
  assert.match(evaluate([{ ...source, sha256: 'b'.repeat(64) }], [record()], today).errors.join('\n'), /Changed/);
  assert.match(evaluate([], [record()], today).errors.join('\n'), /Stale/);
  assert.match(evaluate([source], [record(), { ...record(), id: 'second' }], today).errors.join('\n'), /Duplicate source/);
});

test('all accountability fields, issue URLs, evidence and structured history are required', () => {
  for (const field of ['responsibleScope', 'reason', 'upstreamStatus', 'upstreamTrigger', 'lastVerified',
    'reviewDue', 'history', 'removalCriteria', 'nextAction', 'issue', 'id', 'sources', 'evidence']) {
    const entry: Record<string, unknown> = record();
    delete entry[field];
    assert.equal(evaluate([source], [entry], today).ok, false, field);
  }
  for (const issue of ['https://github.com/other/repo/issues/1', 'https://github.com/albertocavalcante/gvy/pull/1']) {
    assert.equal(evaluate([source], [{ ...record(), issue }], today).ok, false);
  }
  for (const badHistory of [
    [],
    [historyEntry({ kind: 'unknown' })],
    [historyEntry({ date: '2026-11-12' })], // future date relative to today
    [historyEntry({ date: '2026-02-30' })],
    [historyEntry({ pr: '1234' })],
    [historyEntry({ summary: [] })],
    [historyEntry({ summary: ['   '] })],
    [historyEntry({ extra: true })],
    [historyEntry({ date: '2026-11-10' }), historyEntry({ date: '2026-11-11' })], // oldest-first rejected
  ]) {
    assert.equal(evaluate([source], [{ ...record(), history: badHistory }], today).ok, false, JSON.stringify(badHistory));
  }
  // Valid newest-first multi-entry history with optional pr passes.
  const validHistory = [
    historyEntry({ date: '2026-11-11', pr: '#1642', kind: 'review', summary: ['Checked upstream.'] }),
    historyEntry({ date: '2026-11-10', kind: 'initial', summary: ['Baseline recorded.'] }),
  ];
  assert.equal(evaluate([source], [{ ...record(), history: validHistory }], today).ok, true);
});

test('expired, invalid, future verification and distant review dates fail without build output', () => {
  for (const dates of [
    { reviewDue: '2026-11-10' }, { reviewDue: '2026-02-30' },
    { lastVerified: '2026-11-12' }, { lastVerified: '2026-11-19' },
    { reviewDue: '2099-01-01' },
  ]) assert.equal(evaluate([source], [{ ...record(), ...dates }], today).ok, false);
  assert.equal(evaluate([source], [{ ...record(), reviewDue: '2026-11-11' }], today).ok, true);
});

test('inventory sees overrides, every patch and aliased/custom download primitives', () => {
  const files = new Map([
    ['MODULE.bazel', `# archive_override(module_name = "comment")\narchive_override(module_name = "fork", urls = ["https://example.test/f(x).tgz"])\nsingle_version_override(module_name = "resolver", patches = ["//third_party:fix.patch"])\nmaven.override(coordinates = "org:lib", target = "//tools:lib")`],
    ['third_party/fix.patch', 'patch body'],
    ['tools/new.bzl', 'load("@bazel_tools//tools/build_defs/repo:http.bzl", mirror = "http_file")\nmirror(name = "escape")'],
    ['tools/other.bzl', 'def impl(ctx):\n    ctx.download_and_extract(url = "https://example.test/f.tgz")'],
  ]);
  const items = inventory(files);
  assert.deepEqual(items.map(item => item.id), [
    'MODULE.bazel:archive_override:fork', 'MODULE.bazel:maven.override:org:lib',
    'MODULE.bazel:single_version_override:resolver', 'third_party/fix.patch:patch',
    'tools/new.bzl:direct-download', 'tools/other.bzl:direct-download',
  ]);
  files.set('tools/new.bzl', `${files.get('tools/new.bzl')}\n_VERSION = "2"`);
  assert.notEqual(inventory(files).find(item => item.id === 'tools/new.bzl:direct-download')?.sha256,
    items.find(item => item.id === 'tools/new.bzl:direct-download')?.sha256);
});

test('override fingerprints ignore comments/formatting but catch URLs, targets and patch lists', () => {
  const scan = (text: string) => inventory(new Map([['MODULE.bazel', text]]))[0];
  const original = scan('archive_override(module_name="a", urls=["https://example.test/a"])');
  assert.deepEqual(scan('# note\narchive_override( module_name = "a", # why\n urls = ["https://example.test/a"])'), original);
  assert.notEqual(scan('archive_override(module_name="a", urls=["https://example.test/b"])').sha256, original.sha256);
});

test('Maven reproducibility settings including GMM are independent of unrelated artifact versions', () => {
  const scan = (artifacts: string) => inventory(new Map([['MODULE.bazel', `maven.install(artifacts=["${artifacts}"], fail_on_missing_checksum=False, additional_coursier_options=["--enable-modules"])`]]));
  const items = scan('group:a:1');
  assert.deepEqual(scan('group:a:2'), items);
  assert.deepEqual(items.map(item => item.id), [
    'MODULE.bazel:maven.install:maven:gmm', 'MODULE.bazel:maven.install:maven:missing-checksums',
    'MODULE.bazel:maven.install:maven:sources-disabled', 'MODULE.bazel:maven.install:maven:unlocked',
  ]);
});

test('manual workaround anchors require an existing exact source and support full-file, anchor-line and marker scopes', () => {
  const manualSources: ManualSource[] = [{ path: 'fmt/Formatter.kt', anchor: 'class Workaround', id: 'formatter' }];
  const files = new Map([['fmt/Formatter.kt', 'class Workaround {}']]);
  assert.deepEqual(inventory(files, manualSources), [{ id: 'manual:formatter', sha256: fingerprint('class Workaround {}') }]);
  assert.throws(() => inventory(new Map(), manualSources), /Missing manual source/);
  assert.throws(() => inventory(new Map([['fmt/Formatter.kt', 'class Fixed {}']]), manualSources), /Missing manual anchor/);
  assert.throws(() => inventory(files, [{ ...manualSources[0], anchor: '' }]), /manual anchor/);
  assert.throws(() => inventory(files, [{ ...manualSources[0], scope: 'bogus' }]), /Invalid manual source scope/);

  // anchor-line scope ignores edits elsewhere in the file, but detects edits on the anchored line.
  const actionPin: ManualSource[] = [{ id: 'pin', path: '.github/workflows/wf.yml', anchor: 'uses: owner/act@', scope: 'anchor-line' }];
  const wf1 = 'jobs:\n  run:\n    steps:\n      - uses: actions/checkout@v1\n      - uses: owner/act@aaa # v1.0.0\n';
  const wf2 = 'jobs:\n  run:\n    steps:\n      - uses: actions/checkout@v2\n      - uses: owner/act@aaa # v1.0.0\n';
  const wf3 = 'jobs:\n  run:\n    steps:\n      - uses: actions/checkout@v2\n      - uses: owner/act@bbb # v1.0.1\n';
  assert.deepEqual(inventory(new Map([['.github/workflows/wf.yml', wf1]]), actionPin),
    inventory(new Map([['.github/workflows/wf.yml', wf2]]), actionPin));
  assert.notEqual(inventory(new Map([['.github/workflows/wf.yml', wf1]]), actionPin)[0].sha256,
    inventory(new Map([['.github/workflows/wf.yml', wf3]]), actionPin)[0].sha256);

  // markers scope hashes only the marked block and fails closed when missing, unbalanced, empty or anchor-less.
  const marked: ManualSource[] = [{ id: 'nightly-tag', path: '.github/workflows/nightly.yml', anchor: 'tag="nightly-', scope: 'markers' }];
  const n1 = 'pnpm: 12.27.0\n# dependency-maintenance:start nightly-tag\ntag="nightly-1"\n# dependency-maintenance:end nightly-tag\n';
  const n2 = 'pnpm: 12.29.0\n# dependency-maintenance:start nightly-tag\ntag="nightly-1"\n# dependency-maintenance:end nightly-tag\n';
  const n3 = 'pnpm: 12.29.0\n# dependency-maintenance:start nightly-tag\ntag="nightly-2"\n# dependency-maintenance:end nightly-tag\n';
  assert.deepEqual(inventory(new Map([['.github/workflows/nightly.yml', n1]]), marked),
    inventory(new Map([['.github/workflows/nightly.yml', n2]]), marked));
  assert.notEqual(inventory(new Map([['.github/workflows/nightly.yml', n1]]), marked)[0].sha256,
    inventory(new Map([['.github/workflows/nightly.yml', n3]]), marked)[0].sha256);
  for (const broken of [
    'tag="nightly-1"\n',
    '# dependency-maintenance:start nightly-tag\ntag="nightly-1"\n',
    '# dependency-maintenance:end nightly-tag\n',
    '# dependency-maintenance:start nightly-tag\n# dependency-maintenance:end nightly-tag\n',
    'tag="nightly-1"\n# dependency-maintenance:start nightly-tag\nother=1\n# dependency-maintenance:end nightly-tag\n',
  ]) {
    assert.throws(() => inventory(new Map([['.github/workflows/nightly.yml', broken]]), marked));
  }
  const duplicateBlocks = [
    '# dependency-maintenance:start nightly-tag',
    'tag="nightly-1"',
    '# dependency-maintenance:end nightly-tag',
    '# dependency-maintenance:start nightly-tag',
    'tag="nightly-2"',
    '# dependency-maintenance:end nightly-tag',
  ].join('\n') + '\n';
  assert.throws(() => inventory(new Map([['.github/workflows/nightly.yml', duplicateBlocks]]), marked), /Duplicate manual marker block/);
});

test('loadLedger validates per-record filenames, manual-sources.json and rejects stray files', t => {
  const root = mkdtempSync(join(tmpdir(), 'gvy-ledger-dir-test-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  writeLedgerDir(root, [record()], []);
  const loaded = loadLedger(root);
  assert.equal(loaded.records.length, 1);
  assert.equal(loaded.records[0].id, 'kotlin-fork');
  // Mismatched filename fails closed.
  writeFileSync(join(root, LEDGER_DIR, 'wrong-name.json'), JSON.stringify(record()));
  assert.throws(() => loadLedger(root), /must match record id/);
  rmSync(join(root, LEDGER_DIR, 'wrong-name.json'));
  // Stray non-JSON file fails closed.
  writeFileSync(join(root, LEDGER_DIR, 'README.txt'), 'stray');
  assert.throws(() => loadLedger(root), /Unexpected entry/);
  rmSync(join(root, LEDGER_DIR, 'README.txt'));
  // Missing manual-sources.json fails closed.
  rmSync(join(root, MANUAL_SOURCES_PATH));
  assert.throws(() => loadLedger(root), /Missing tools\/ci\/dependency-maintenance\/manual-sources\.json/);
});

test('CLI fails closed for unknown flags and malformed ledger, and renders only the latest history entry', t => {
  const root = mkdtempSync(join(tmpdir(), 'gvy-dependency-test-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const script = fileURLToPath(new URL('./dependency-maintenance.mts', import.meta.url));
  spawnSync('git', ['init', '-q', root]);
  writeFileSync(join(root, 'MODULE.bazel'), 'archive_override(module_name="rules_kotlin", urls=["https://example.test/a"])');
  const discovered = inventory(new Map([['MODULE.bazel', 'archive_override(module_name="rules_kotlin", urls=["https://example.test/a"])']]));
  const todayStr = new Date().toISOString().slice(0, 10);
  const entry: MaintenanceRecord = {
    ...record(),
    lastVerified: todayStr,
    reviewDue: todayStr,
    sources: discovered,
    history: [
      historyEntry({ date: todayStr, kind: 'review', summary: ['Latest review summary line.'] }),
      historyEntry({ date: '2026-11-11', kind: 'initial', summary: ['Older archived note should stay out of summary.'] }),
    ],
  };
  writeLedgerDir(root, [entry], []);
  const summary = join(root, 'github-step-summary.md');
  const run = (...args: string[]) => spawnSync(process.execPath, [script, '--root', root, ...args], {
    encoding: 'utf8', env: { ...process.env, GITHUB_EVENT_NAME: 'push', GITHUB_EVENT_PATH: '', GITHUB_STEP_SUMMARY: summary },
  });
  const ok = run();
  assert.equal(ok.status, 0, ok.stdout + ok.stderr);
  const rendered = readFileSync(summary, 'utf8');
  assert.match(rendered, /Temporary dependency maintenance/);
  assert.match(rendered, /Latest review summary line\./);
  assert.doesNotMatch(rendered, /Older archived note should stay out of summary/);
  assert.match(ok.stdout, /Released; integration pending/);
  assert.match(ok.stdout, /1618/);
  assert.equal(run('--ignore-overdue').status, 1);
  writeFileSync(join(root, recordPath(entry.id)), '{bad');
  assert.equal(run().status, 1);
});

test('renamed Maven extensions and spaced member calls remain in the inventory', () => {
  const items = inventory(new Map([['MODULE.bazel', 'deps . override(coordinates="a:b", target="//tools:b")\ndeps . install(artifacts=["a:b:1"])']]));
  assert.ok(items.some(item => item.id === 'MODULE.bazel:maven.override:a:b'));
  assert.ok(items.some(item => item.id === 'MODULE.bazel:maven.install:maven:unlocked'));
});

test('changing the declared patched module version requires renewed verification', () => {
  const scan = (version: string) => inventory(new Map([['MODULE.bazel', 'bazel_dep(name="resolver",version="' + version + '")\nsingle_version_override(module_name="resolver",patches=["//:fix.patch"])']]))[0];
  assert.notEqual(scan('6.9').sha256, scan('6.10').sha256);
});

test('Maven lock escape requires a nonempty literal path and literal strict repin enforcement', () => {
  const unsafe = [
    '', 'lock_file=None,', 'lock_file="",', 'lock_file="   ",',
    'lock_file="""""", fail_if_repin_required=True,',
    "lock_file='''''', fail_if_repin_required=True,",
    'lock_file="""   """, fail_if_repin_required=True,',
    "lock_file='''   ''', fail_if_repin_required=True,",
    'lock_file=r"//:lock.json", fail_if_repin_required=True,',
    'lock_file="//:lock\\.json", fail_if_repin_required=True,',
    'lock_file=LOCK_PATH, fail_if_repin_required=True,',
    'lock_file="//:maven_install.json",',
    'lock_file="//:maven_install.json", fail_if_repin_required=False,',
    'lock_file="//:maven_install.json", fail_if_repin_required=STRICT,',
  ];
  const scan = (attributes: string) => inventory(new Map([['MODULE.bazel',
    `maven.install(artifacts=["a:b:1"], fetch_sources=True, fail_on_missing_checksum=True, ${attributes})`]]));
  for (const attributes of unsafe) {
    const items = scan(attributes);
    assert.equal(items.length, 1, attributes);
    assert.equal(items[0].id, 'MODULE.bazel:maven.install:maven:unlocked', attributes);
  }
  assert.deepEqual(scan('lock_file="//:maven_install.json", fail_if_repin_required=True,'), []);
  assert.notEqual(scan('lock_file=None,')[0].sha256, scan('lock_file="",')[0].sha256);
});

test('present unknown checksum policy remains debt; only literal True clears it', () => {
  const scan = (value: string | undefined) => inventory(new Map([['MODULE.bazel',
    `maven.install(artifacts=["a:b:1"], lock_file="//:lock.json", fail_if_repin_required=True, fetch_sources=True, ${value === undefined ? '' : `fail_on_missing_checksum=${value},`})`]]));
  assert.deepEqual(scan(undefined), []);
  assert.deepEqual(scan('True'), []);
  const hashes = new Set<string>();
  for (const value of ['False', 'None', 'allow_missing', 'checksum_policy()', 'False if flag else True']) {
    const items = scan(value);
    assert.equal(items.length, 1, value);
    assert.equal(items[0].id, 'MODULE.bazel:maven.install:maven:missing-checksums', value);
    hashes.add(items[0].sha256);
  }
  assert.equal(hashes.size, 5, 'actual unknown policy tokens require distinct reviewed fingerprints');
});

test('GMM fingerprint ignores unrelated artifact/repository edits and catches resolver/option changes', () => {
  const scan = (body: string): DiscoveredSource => {
    const found = inventory(new Map([['MODULE.bazel', `maven.install(${body})`]])).find(item => item.id.endsWith(':gmm'));
    assert.ok(found, 'expected :gmm source');
    return found;
  };
  const baseOptions = 'additional_coursier_options=["--enable-modules", "--variant", "org.gradle.usage=runtime"], duplicate_version_warning="error"';
  const before = scan(`artifacts=["com.fasterxml.jackson.core:jackson-databind:2.20.1"], ${baseOptions}`);
  // Unrelated artifact bumps, additions, exclusions and repository mirror edits do NOT invalidate :gmm.
  for (const unchanged of [
    `artifacts=["com.fasterxml.jackson.core:jackson-databind:2.21.2"], ${baseOptions}`,
    `artifacts=["com.fasterxml.jackson.core:jackson-databind:2.20.1", "com.fasterxml.jackson.datatype:jackson-datatype-jdk8:2.20.1"], excluded_artifacts=["org.codehaus.groovy:groovy"], repositories=["https://repo1.maven.org/maven2"], ${baseOptions}`,
  ]) {
    const after = scan(unchanged);
    assert.equal(after.sha256, before.sha256, unchanged);
    assert.equal(evaluate([after], [{ ...record(), sources: [before] }], today).ok, true);
  }
  // Changing additional_coursier_options or resolver/conflict attributes DOES invalidate :gmm.
  for (const changed of [
    `artifacts=["com.fasterxml.jackson.core:jackson-databind:2.20.1"], additional_coursier_options=["--enable-modules", "--variant", "org.gradle.usage=compile"], duplicate_version_warning="error"`,
    `artifacts=["com.fasterxml.jackson.core:jackson-databind:2.20.1"], additional_coursier_options=["--enable-modules", "--variant", "org.gradle.usage=runtime"], duplicate_version_warning="warn"`,
    `artifacts=["com.fasterxml.jackson.core:jackson-databind:2.20.1"], ${baseOptions}, resolver="coursier"`,
  ]) {
    const after = scan(changed);
    assert.notEqual(after.sha256, before.sha256, changed);
    assert.match(evaluate([after], [{ ...record(), sources: [before] }], today).errors.join('\n'), /Changed source needs verification/);
  }
});

test('synthetic CLI tests leave an inherited CI summary untouched', t => {
  const dir = mkdtempSync(join(tmpdir(), 'gvy-summary-isolation-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const summary = join(dir, 'real-ci-summary.md');
  const sentinel = '# Actual CI evidence\n';
  writeFileSync(summary, sentinel);
  const env: NodeJS.ProcessEnv = { ...process.env, GITHUB_STEP_SUMMARY: summary };
  delete env.NODE_TEST_CONTEXT;
  delete env.GITHUB_EVENT_NAME;
  delete env.GITHUB_EVENT_PATH;
  const result = spawnSync(process.execPath, [
    '--test', '--test-reporter=tap',
    '--test-name-pattern=^(?:CLI fails closed|a failed build still reports)',
    fileURLToPath(new URL('./dependency-maintenance.test.mts', import.meta.url)),
    fileURLToPath(new URL('./bazel-diagnostics.test.mts', import.meta.url)),
  ], { encoding: 'utf8', env, timeout: 30_000 });
  assert.equal(result.status, 0, result.stdout + result.stderr);
  assert.match(result.stdout, /# pass 3\b/);
  assert.equal(readFileSync(summary, 'utf8'), sentinel);
});

// ---- Review expiry: scheduled gate, pull-request scoping and escalation -------------------------------------------

const manualSources: ManualSource[] = [{ id: 'fmt-workaround', path: 'fmt/Formatter.kt', anchor: 'class Workaround' }];
const overdueNow = new Date('2026-12-20T09:00:00Z'); // the fixture record below is due 2026-12-18
const overdueRecord = (extra: Record<string, unknown> = {}): MaintenanceRecord => ({
  ...record(), id: 'fork', lastVerified: '2026-12-11', reviewDue: '2026-12-18',
  history: [historyEntry({ date: '2026-12-11', kind: 'review', summary: ['Checked upstream.'] })],
  sources: [source, { id: 'manual:fmt-workaround', sha256: 'c'.repeat(64) }], ...extra,
} as MaintenanceRecord);
const discoveredSources: DiscoveredSource[] = [source, { id: 'manual:fmt-workaround', sha256: 'c'.repeat(64) }];
const pr = (
  changedFiles: readonly string[],
  baseRecords?: readonly MaintenanceRecord[],
  records: readonly MaintenanceRecord[] = [overdueRecord()],
  now = overdueNow,
) => evaluate(discoveredSources, records, now, { changedFiles, baseRecords, baseManualSources: manualSources, manualSources });

test('scheduled and local runs fail on any overdue review and report it', () => {
  const result = evaluate(discoveredSources, [overdueRecord()], overdueNow);
  assert.equal(result.ok, false);
  assert.match(result.errors.join('\n'), /fork review overdue: 2026-12-18/);
  assert.deepEqual(result.overdue.map(item => [item.id, item.daysOverdue]), [['fork', 2]]);
});

test('overdue review on an unrelated pull request passes with a visible warning', () => {
  const result = pr(['docs/readme.md', 'unrelated/File.kt']);
  assert.equal(result.ok, true, result.errors.join('\n'));
  assert.match(result.warnings.join('\n'), /fork review overdue.*2 days overdue/);
});

test('overdue review fails a pull request touching a covered file, including a manual source', () => {
  for (const file of ['MODULE.bazel', 'fmt/Formatter.kt']) {
    const result = pr([file, 'docs/readme.md']);
    assert.equal(result.ok, false, file);
    assert.match(result.errors.join('\n'), new RegExp(`touches it \\(changes ${file.replace('.', '\\.')}`));
  }
});

test('a renewal-only pull request passes; advancing dates without history or editing other fields fails', () => {
  const before = overdueRecord();
  const forkPath = recordPath(before.id);
  const renewed: MaintenanceRecord = {
    ...before,
    lastVerified: '2026-12-20',
    reviewDue: '2026-12-27',
    history: [historyEntry({ date: '2026-12-20', kind: 'review', summary: ['Rechecked; unchanged.'] }), ...before.history],
  };
  assert.equal(pr([forkPath], [before], [renewed]).ok, true);
  // Advancing lastVerified/reviewDue without adding a history entry fails.
  const withoutHistory: MaintenanceRecord = { ...before, lastVerified: '2026-12-20', reviewDue: '2026-12-27' };
  const missingHistory = pr([forkPath], [before], [withoutHistory]);
  assert.equal(missingHistory.ok, false);
  assert.match(missingHistory.errors.join('\n'), /without adding a history entry/);
  // Appending an older filler entry or prepending a history entry older than lastVerified fails.
  const appendedFiller: MaintenanceRecord = {
    ...before,
    lastVerified: '2026-12-20',
    reviewDue: '2026-12-27',
    history: [...before.history, historyEntry({ date: '2026-12-10', kind: 'review', summary: ['Older filler.'] })],
  };
  const fillerResult = pr([forkPath], [before], [appendedFiller]);
  assert.equal(fillerResult.ok, false);
  assert.match(fillerResult.errors.join('\n'), /older than lastVerified/);
  const stalePrepended: MaintenanceRecord = {
    ...before,
    lastVerified: '2026-12-20',
    reviewDue: '2026-12-27',
    history: [historyEntry({ date: '2026-12-19', kind: 'review', summary: ['Dated before lastVerified.'] }), ...before.history],
  };
  const staleResult = pr([forkPath], [before], [stalePrepended]);
  assert.equal(staleResult.ok, false);
  assert.match(staleResult.errors.join('\n'), /older than lastVerified/);
  // A second record stays overdue while only the first record file changes: still a pass, with a warning.
  const manualSource = discoveredSources[1];
  const first: MaintenanceRecord = { ...before, sources: [source] };
  const second: MaintenanceRecord = { ...overdueRecord({ id: 'other' }), sources: [manualSource] };
  const mixed = evaluate(discoveredSources, [{ ...renewed, sources: [source] }, second], overdueNow,
    { changedFiles: [forkPath], baseRecords: [first, second], baseManualSources: manualSources, manualSources });
  assert.equal(mixed.ok, true, mixed.errors.join('\n'));
  assert.equal(mixed.warnings.length, 1);
  const edited: MaintenanceRecord = { ...before, nextAction: 'Something else.' };
  const result = pr([forkPath], [before], [edited]);
  assert.equal(result.ok, false);
  assert.match(result.errors.join('\n'), /edits the record beyond renewal/);
  assert.match(pr([forkPath], [], [before]).errors.join('\n'), /adds or renames the record/);
});

test('more than the escalation limit overdue fails every pull request', () => {
  assert.equal(OVERDUE_ESCALATION_DAYS, 30);
  const at = (days: number): Date => new Date(Date.parse('2026-12-18T09:00:00Z') + days * 86400000);
  assert.equal(pr(['docs/readme.md'], undefined, [overdueRecord()], at(30)).ok, true);
  const late = pr(['docs/readme.md'], undefined, [overdueRecord()], at(31));
  assert.equal(late.ok, false);
  assert.match(late.errors.join('\n'), /31 days overdue exceeds the 30-day limit/);
});

test('pull-request scoping fails closed on unreadable changes, bad dates and unknown records', () => {
  for (const context of [{}, { changedFiles: null }, { changedFiles: [''] }, { changedFiles: [3] }]) {
    const result = evaluate(discoveredSources, [overdueRecord()], overdueNow, { ...context, manualSources });
    assert.equal(result.ok, false);
    assert.match(result.errors.join('\n'), /changed files are unavailable/);
  }
  assert.match(pr([recordPath('fork')], undefined).errors.join('\n'), /base ledger is unavailable/);
  for (const dates of [{ reviewDue: 'soon' }, { reviewDue: '2026-02-30' }, { reviewDue: undefined }]) {
    assert.equal(pr(['docs/readme.md'], undefined, [overdueRecord(dates)]).ok, false, JSON.stringify(dates));
  }
  const unknownSource: DiscoveredSource = { id: 'manual:missing', sha256: 'c'.repeat(64) };
  const result = evaluate([source, unknownSource], [overdueRecord({ sources: [source, unknownSource] })], overdueNow,
    { changedFiles: ['docs/readme.md'], manualSources });
  assert.equal(result.ok, false);
  assert.match(result.errors.join('\n'), /unknown manual source: manual:missing/);
});

test('review expiry CLI: pull-request scoping, scheduled report and malformed input', t => {
  const root = mkdtempSync(join(tmpdir(), 'gvy-expiry-test-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const script = fileURLToPath(new URL('./dependency-maintenance.mts', import.meta.url));
  const git = (...args: string[]): string => {
    const result = spawnSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@example.test', '-c', 'commit.gpgsign=false', ...args], { cwd: root, encoding: 'utf8' });
    assert.equal(result.status, 0, result.stderr);
    return result.stdout.trim();
  };
  git('init', '-q', '-b', 'main');
  const module = 'archive_override(module_name="rules_kotlin", urls=["https://example.test/a"])';
  writeFileSync(join(root, 'MODULE.bazel'), module);
  writeFileSync(join(root, 'README.md'), 'one');
  const entry: MaintenanceRecord = {
    ...record(),
    lastVerified: '2026-12-11',
    reviewDue: '2026-12-18',
    history: [historyEntry({ date: '2026-12-11', kind: 'review', summary: ['Checked upstream.'] })],
    sources: inventory(new Map([['MODULE.bazel', module]])),
  };
  writeLedgerDir(root, [entry], []);
  const entryFile = recordPath(entry.id);
  git('add', 'MODULE.bazel', 'README.md', LEDGER_DIR);
  git('commit', '-q', '-m', 'base');
  const base = git('rev-parse', 'HEAD');
  const summary = join(root, 'summary.md');
  const eventFile = join(root, 'event.json');
  const run = (event: { name?: string; pull_request?: { base: { sha: string }; head: { sha: string } } }, ...args: string[]) => {
    writeFileSync(eventFile, JSON.stringify(event));
    return spawnSync(process.execPath, [script, '--root', root, '--now', '2026-12-20', ...args], {
      encoding: 'utf8', env: {
        ...process.env, GITHUB_STEP_SUMMARY: summary, GITHUB_EVENT_PATH: eventFile,
        GITHUB_EVENT_NAME: event.name ?? 'pull_request',
      },
    });
  };
  const payload = (head: string) => ({ pull_request: { base: { sha: base }, head: { sha: head } } });
  const commit = (message: string, ...files: string[]): string => { git('add', ...files); git('commit', '-q', '-m', message); return git('rev-parse', 'HEAD'); };

  writeFileSync(join(root, 'README.md'), 'two');
  const unrelated = commit('unrelated', 'README.md');
  const passed = run(payload(unrelated));
  assert.equal(passed.status, 0, passed.stdout + passed.stderr);
  assert.match(passed.stdout, /::notice title=Dependency review overdue::/);
  assert.doesNotMatch(passed.stdout, /::warning /);
  assert.match(readFileSync(summary, 'utf8'), /\[!WARNING\]/);

  git('checkout', '-q', '-b', 'renewal', base);
  writeLedgerDir(root, [{
    ...entry,
    lastVerified: '2026-12-20',
    reviewDue: '2026-12-27',
    history: [historyEntry({ date: '2026-12-20', kind: 'review', summary: ['Rechecked.'] }), ...entry.history],
  }], []);
  const renewal = commit('renew', entryFile);
  assert.equal(run(payload(renewal)).status, 0);

  git('checkout', '-q', '-b', 'touching', base);
  writeFileSync(join(root, 'MODULE.bazel'), `${module}\n# unrelated comment`);
  const touching = commit('touch', 'MODULE.bazel');
  const failed = run(payload(touching));
  assert.equal(failed.status, 1);
  assert.match(failed.stdout, /touches it \(changes MODULE\.bazel/);

  assert.equal(run(payload(unrelated), '--now', '2027-01-20').status, 1, 'escalated after 30 days');
  assert.equal(run({ name: 'pull_request' }).status, 1, 'payload without SHAs');
  assert.equal(run(payload('f'.repeat(40))).status, 1, 'unreadable git range');

  const scheduled = join(root, 'report');
  const result = run({ name: 'schedule' }, '--report-dir', scheduled);
  assert.equal(result.status, 1);
  assert.deepEqual((JSON.parse(readFileSync(join(scheduled, 'overdue.json'), 'utf8')) as { overdue: Array<{ id: string }> }).overdue.map(item => item.id), ['kotlin-fork']);
  assert.match(readFileSync(join(scheduled, 'overdue.md'), 'utf8'), /\| kotlin-fork \|/);

  writeFileSync(join(root, entryFile), '{bad');
  assert.equal(run(payload(unrelated)).status, 1);
  assert.equal(run({ name: 'schedule' }).status, 1);
});

test('a still-overdue record changing only renewal fields passes with a warning', () => {
  const before = overdueRecord();
  const partial: MaintenanceRecord = {
    ...before,
    lastVerified: '2026-12-15',
    history: [historyEntry({ date: '2026-12-15', kind: 'review', summary: ['Rechecked; the review date is not moved yet.'] }), ...before.history],
  };
  const result = pr([recordPath(before.id)], [before], [partial]);
  assert.equal(result.ok, true, result.errors.join('\n'));
  assert.equal(result.warnings.length, 1);
});

test('coverPaths extend what a record covers, so a version-catalog-only change touches it', () => {
  const catalog = 'gradle/libs.versions.toml';
  const entry = overdueRecord({ coverPaths: [catalog] });
  assert.equal(pr(['docs/readme.md'], undefined, [entry]).ok, true);
  const result = pr([catalog], undefined, [entry]);
  assert.equal(result.ok, false);
  assert.match(result.errors.join('\n'), /changes gradle\/libs\.versions\.toml/);
  assert.equal(pr([catalog], undefined, [overdueRecord()]).ok, true, 'without coverPaths the catalog is not covered');
});

test('coverPaths must be existing plain repository files', () => {
  const tracked = new Set(['MODULE.bazel', 'fmt/Formatter.kt']);
  assert.deepEqual(checkCoverPaths([overdueRecord({ coverPaths: ['MODULE.bazel'] })], manualSources, tracked), []);
  for (const coverPaths of [['missing.toml'], ['*.bzl'], ['/etc/passwd'], ['../x'], [''], [], 'MODULE.bazel']) {
    assert.equal(checkCoverPaths([overdueRecord({ coverPaths })], manualSources, tracked).length, 1, JSON.stringify(coverPaths));
  }
  assert.match(checkCoverPaths([], [{ id: 'gone', path: 'nowhere.kt' }], tracked).join('\n'), /does not exist: nowhere\.kt/);
});

test('editing the path, anchor or scope of a covered manual source touches the record', () => {
  const edited = [{ ...manualSources[0], anchor: 'class Renamed' }];
  const context = { changedFiles: [MANUAL_SOURCES_PATH], baseRecords: [overdueRecord()], baseManualSources: manualSources, manualSources: edited };
  const result = evaluate(discoveredSources, [overdueRecord()], overdueNow, context);
  assert.equal(result.ok, false);
  assert.match(result.errors.join('\n'), /edits manual source fmt-workaround/);
  const moved = evaluate(discoveredSources, [overdueRecord()], overdueNow, { ...context, manualSources: [{ ...manualSources[0], path: 'fmt/Other.kt' }] });
  assert.match(moved.errors.join('\n'), /edits manual source fmt-workaround/);
  const scoped = evaluate(discoveredSources, [overdueRecord()], overdueNow, { ...context, manualSources: [{ ...manualSources[0], scope: 'anchor-line' }] });
  assert.match(scoped.errors.join('\n'), /edits manual source fmt-workaround/);
});

test('an incomplete evaluation is reported so an empty overdue list is never read as all current', () => {
  assert.equal(evaluate(discoveredSources, [overdueRecord()], overdueNow).complete, true);
  for (const records of [[overdueRecord({ reviewDue: 'soon' })], [overdueRecord({ lastVerified: undefined })], {}]) {
    const result = evaluate(discoveredSources, records, overdueNow);
    assert.equal(result.ok, false);
    assert.equal(result.complete, false);
    assert.equal(result.overdue.length, 0);
  }
  assert.match(overdueMarkdown([], '', ['bad date']), /could not confirm[\s\S]*Check errors[\s\S]*bad date/);
});

test('warnOverdue reports overdue reviews without failing outside pull requests, and never relaxes pull requests', () => {
  const relaxed = evaluate(discoveredSources, [overdueRecord()], overdueNow, undefined, { warnOverdue: true });
  assert.equal(relaxed.ok, true);
  assert.equal(relaxed.warnings.length, 1);
  assert.equal(relaxed.overdue.length, 1);
  const touching = evaluate(discoveredSources, [overdueRecord()], overdueNow,
    { changedFiles: ['MODULE.bazel'], manualSources }, { warnOverdue: true });
  assert.equal(touching.ok, false);
});

test('review expiry CLI: merge-commit checkout, base ledger, transition fallback, escalation boundary and report', t => {
  const root = mkdtempSync(join(tmpdir(), 'gvy-expiry-merge-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const script = fileURLToPath(new URL('./dependency-maintenance.mts', import.meta.url));
  const git = (...args: string[]): string => {
    const result = spawnSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@example.test', '-c', 'commit.gpgsign=false', ...args], { cwd: root, encoding: 'utf8' });
    assert.equal(result.status, 0, result.stderr);
    return result.stdout.trim();
  };
  const sources = (text: string) => inventory(new Map([['MODULE.bazel', text]]));
  const module = 'archive_override(module_name="rules_kotlin", urls=["https://example.test/a"])';
  const entry: MaintenanceRecord = {
    ...record(),
    lastVerified: '2026-12-11',
    reviewDue: '2026-12-18',
    history: [historyEntry({ date: '2026-12-11', kind: 'review', summary: ['Checked upstream.'] })],
    sources: sources(module),
  };
  const entryFile = recordPath(entry.id);
  const summary = join(root, 'summary.md');
  const eventFile = join(root, 'event.json');
  const run = (event: { name?: string; pull_request?: { base: { sha: string }; head: { sha: string } } }, ...args: string[]) => {
    writeFileSync(eventFile, JSON.stringify(event));
    return spawnSync(process.execPath, [script, '--root', root, '--now', '2026-12-20', ...args], {
      encoding: 'utf8', env: {
        ...process.env, GITHUB_STEP_SUMMARY: summary, GITHUB_EVENT_PATH: eventFile,
        GITHUB_EVENT_NAME: event.name ?? 'pull_request',
      },
    });
  };
  const commit = (message: string, ...files: string[]): string => { git('add', ...files); git('commit', '-q', '-m', message); return git('rev-parse', 'HEAD'); };
  git('init', '-q', '-b', 'main');
  mkdirSync(join(root, 'tools/ci'), { recursive: true });

  // A first commit without a ledger: a pull request that adds one cannot be compared with its base.
  writeFileSync(join(root, 'MODULE.bazel'), module);
  writeFileSync(join(root, 'README.md'), 'one');
  const noLedgerBase = commit('no ledger', 'MODULE.bazel', 'README.md');
  git('checkout', '-q', '-b', 'adds-ledger');
  writeLedgerDir(root, [entry], []);
  const addsLedger = commit('add ledger', LEDGER_DIR);
  const missing = run({ pull_request: { base: { sha: noLedgerBase }, head: { sha: addsLedger } } });
  assert.equal(missing.status, 1);
  assert.match(missing.stderr, /Cannot read the base ledger/);

  // Legacy single-file base ledger migrates cleanly to per-record directory on a PR.
  git('checkout', '-q', '-b', 'legacy-base', noLedgerBase);
  const legacyEntry: Record<string, unknown> = { ...entry, verification: 'Checked upstream.' };
  delete legacyEntry.history;
  mkdirSync(join(root, 'tools/ci'), { recursive: true });
  writeFileSync(join(root, LEGACY_LEDGER_PATH), JSON.stringify({ records: [legacyEntry], manualSources: [] }, null, 2));
  const legacyCommit = commit('legacy ledger', LEGACY_LEDGER_PATH);
  git('checkout', '-q', '-b', 'migrate-to-dir', legacyCommit);
  git('rm', '-q', LEGACY_LEDGER_PATH);
  writeLedgerDir(root, [entry], []);
  git('add', LEDGER_DIR);
  git('commit', '-q', '-m', 'split ledger');
  const migratedCommit = git('rev-parse', 'HEAD');
  const migrationRun = run({ pull_request: { base: { sha: legacyCommit }, head: { sha: migratedCommit } } });
  assert.equal(migrationRun.status, 0, migrationRun.stdout + migrationRun.stderr);

  // Base keeps moving after the branch point: it edits an unrelated field while feature renews the record.
  git('checkout', '-q', 'main');
  git('merge', '-q', '--ff-only', 'adds-ledger');
  git('checkout', '-q', '-b', 'feature');
  writeFileSync(join(root, 'README.md'), 'feature');
  writeLedgerDir(root, [{
    ...entry,
    lastVerified: '2026-12-15',
    history: [historyEntry({ date: '2026-12-15', kind: 'review', summary: ['Rechecked on the feature branch.'] }), ...entry.history],
  }], []);
  const feature = commit('feature', 'README.md', entryFile);
  git('checkout', '-q', 'main');
  writeLedgerDir(root, [{ ...entry, nextAction: 'Changed on the base after the branch point.' }], []);
  const movedBase = commit('base moves', entryFile);
  git('checkout', '-q', '--detach', movedBase);
  // Simulate GitHub merge commit with base nextAction + feature renewal.
  writeLedgerDir(root, [{
    ...entry,
    nextAction: 'Changed on the base after the branch point.',
    lastVerified: '2026-12-15',
    history: [historyEntry({ date: '2026-12-15', kind: 'review', summary: ['Rechecked on the feature branch.'] }), ...entry.history],
  }], []);
  writeFileSync(join(root, 'README.md'), 'feature');
  git('add', 'README.md', entryFile);
  const tree = git('write-tree');
  const mergeSha = git('commit-tree', tree, '-p', movedBase, '-p', feature, '-m', 'merge');
  git('checkout', '-q', '--detach', mergeSha);
  const payload = { pull_request: { base: { sha: movedBase }, head: { sha: feature } } };
  // The checked-out ledger carries the base's later nextAction edit. Against the merge base of the payload SHAs that
  // edit would look like the pull request's own non-renewal change; against the first parent only the renewal differs.
  const merged = run(payload);
  assert.equal(merged.status, 0, merged.stdout + merged.stderr);
  assert.match(merged.stdout, /::notice title=Dependency review overdue::/);

  // Escalation boundary (due 2026-12-18): day 30 still passes for an unrelated PR, day 31 fails.
  assert.equal(run(payload, '--now', '2027-01-17').status, 0);
  const late = run(payload, '--now', '2027-01-18');
  assert.equal(late.status, 1);
  assert.match(late.stdout, /31 days overdue exceeds the 30-day limit/);

  // CI main pushes report overdue reviews as warnings only when asked; schedules and local runs stay strict.
  assert.equal(run({ name: 'push' }, '--warn-overdue').status, 0);
  assert.equal(run({ name: 'push' }).status, 1);
  assert.equal(run({ name: 'workflow_dispatch' }).status, 1);

  // The scheduled report records completeness and errors.
  const report = join(root, 'report');
  assert.equal(run({ name: 'schedule' }, '--report-dir', report).status, 1);
  const parsed = JSON.parse(readFileSync(join(report, 'overdue.json'), 'utf8')) as {
    complete: boolean;
    overdue: unknown[];
  };
  assert.equal(parsed.complete, true);
  assert.equal(parsed.overdue.length, 1);
  writeLedgerDir(root, [{ ...entry, reviewDue: 'soon' }], []);
  assert.equal(run({ name: 'schedule' }, '--report-dir', report).status, 1);
  const broken = JSON.parse(readFileSync(join(report, 'overdue.json'), 'utf8')) as {
    ok: boolean;
    complete: boolean;
    overdue: unknown[];
    errors: string[];
  };
  assert.deepEqual([broken.ok, broken.complete, broken.overdue.length], [false, false, 0]);
  assert.match(broken.errors.join('\n'), /invalid verification\/review date/);

  // Missing cover paths fail the check.
  writeLedgerDir(root, [{ ...entry, coverPaths: ['gradle/missing.toml'] }], []);
  const cover = run({ name: 'push' }, '--warn-overdue');
  assert.equal(cover.status, 1);
  assert.match(cover.stdout, /does not exist: gradle\/missing\.toml/);
});

test('formatLatestHistory renders only the newest entry', () => {
  const formatted = formatLatestHistory({
    history: [
      historyEntry({ date: '2026-12-31', pr: '#3349', kind: 'fingerprint-refresh', summary: ['Line one.', 'Line two.'] }),
      historyEntry({ date: '2026-12-28', kind: 'review', summary: ['Older line.'] }),
    ],
  });
  assert.equal(formatted, '2026-12-31 (#3349) [fingerprint-refresh]: Line one. Line two.');
});
