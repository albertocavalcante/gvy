// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import test from 'node:test';
import {
  formatSnapshot,
  ghRequest,
  parseArgs,
  snapshot,
  type GhReader,
  type GhRunOptions,
} from './pr-snapshot.mts';

type JsonObject = Record<string, unknown>;

const sha = 'a'.repeat(40);
const pr = { number: 42, title: 'Title', state: 'open', merged: false, draft: false, created_at: '2026-01-01T00:00:00Z', additions: 3, deletions: 2, changed_files: 1, head: { sha, ref: 'feature' }, base: { ref: 'main', sha: 'b'.repeat(40) } };
const page = (nodes: unknown[] = [], next: string | null = null) => ({ nodes, pageInfo: { hasNextPage: next !== null, endCursor: next } });
const thread = (id: string) => ({ id, path: 'a', line: null, url: 'https://example.test/t', isOutdated: true, isResolved: false, body: 'SECRET' });
const check = (id: string) => ({ __typename: 'CheckRun', id, name: id, status: 'COMPLETED', conclusion: 'SUCCESS' as string | null, detailsUrl: null });

function reader({
  threads = [page()],
  checks = [page()],
  final = sha,
  rollup = true,
}: {
  threads?: unknown[];
  checks?: unknown[];
  final?: string;
  rollup?: boolean;
} = {}): GhReader {
  let ti = 0;
  let ci = 0;
  let rest = 0;
  return async request => {
    if (request.kind === 'rest') return { ...pr, head: { ...pr.head, sha: rest++ ? final : sha } };
    const connection = request.kind === 'threads' ? threads[ti++] : checks[ci++];
    return {
      data: {
        repository: {
          pullRequest: { headRefOid: sha, ...(request.kind === 'threads' ? { reviewThreads: connection } : {}) },
          object: { statusCheckRollup: rollup ? { contexts: connection } : null },
        },
      },
    };
  };
}

test('projects all pages, deduplicates, and omits bodies', async () => {
  const first = Array.from({ length: 100 }, (_, i) => thread(`t${i}`));
  const result = await snapshot('owner/repo', 42, reader({
    threads: [page(first, 'a'), page([first[0], thread('t100')])],
    checks: [page(Array.from({ length: 100 }, (_, i) => check(`c${i}`)), 'b'), page([check('c0'), { __typename: 'StatusContext', id: 'two', context: 'ci', state: 'PENDING', targetUrl: null }])],
  }));
  assert.equal(result.unresolvedThreads.length, 101);
  assert.deepEqual(result.ci.counts, { passed: 100, failed: 0, pending: 1, skipped: 0, unknown: 0 });
  assert.ok(!JSON.stringify(result).includes('SECRET'));
  assert.ok(!formatSnapshot(result).includes('SECRET'));
});

test('unavailable rollup is explicit', async () => {
  const result = await snapshot('owner/repo', 42, reader({ rollup: false }));
  assert.equal(result.ci.available, false);
  assert.equal(result.ci.counts, null);
});

test('rejects moving heads, GraphQL errors and incomplete pagination', async () => {
  await assert.rejects(snapshot('owner/repo', 42, reader({ final: 'c'.repeat(40) })), /head/i);
  const base = reader();
  await assert.rejects(snapshot('owner/repo', 42, async r => r.kind === 'rest' ? base(r) : { errors: [{ message: 'bad' }] }), /GraphQL/);
  await assert.rejects(snapshot('owner/repo', 42, reader({ threads: [page([], 'same'), page([], 'same')] })), /cursor/i);
  await assert.rejects(snapshot('owner/repo', 42, reader({ threads: [null] })), /connection/i);
  const moving = reader();
  await assert.rejects(snapshot('owner/repo', 42, async r => {
    const value = await moving(r) as { data?: { repository: { pullRequest: { headRefOid: string } } } };
    if (r.kind !== 'rest' && value.data) value.data.repository.pullRequest.headRefOid = 'c'.repeat(40);
    return value;
  }), /head/i);
});

test('validates arguments and confines gh to read requests', async () => {
  for (const args of [[], ['--repo', 'bad', '4'], ['--repo', 'o/r', '0'], ['--repo', 'o/r', '4', '--bad']]) assert.throws(() => parseArgs(args));
  assert.deepEqual(parseArgs(['--repo', 'o/r', '4', '--json']), { repo: 'o/r', number: 4, json: true });
  let call: { command: string; args: string[]; options: GhRunOptions } | undefined;
  await ghRequest({ kind: 'rest', repo: 'o/r', number: 4 }, async (command, args, options) => { call = { command, args, options }; return JSON.stringify(pr); });
  assert.ok(call);
  assert.equal(call.command, 'gh');
  assert.deepEqual(call.args, ['api', '--method', 'GET', 'repos/o/r/pulls/4']);
  assert.ok(call.options.timeout > 0 && call.options.maxBuffer > 0);
});

test('check outcomes are conservative and unknowns stay visible', async () => {
  const nodes = [
    { ...check('neutral'), conclusion: 'NEUTRAL' },
    { ...check('cancelled'), conclusion: 'CANCELLED' },
    { ...check('skipped'), conclusion: 'SKIPPED' },
    { ...check('queued'), status: 'QUEUED', conclusion: null },
    { ...check('new-status'), status: 'FUTURE', conclusion: null },
    { __typename: 'StatusContext', id: 'error', context: 'ci', state: 'ERROR', targetUrl: null },
  ];
  const result = await snapshot('owner/repo', 42, reader({ checks: [page(nodes)] }));
  assert.deepEqual(result.ci.counts, { passed: 0, failed: 2, pending: 1, skipped: 1, unknown: 2 });
  assert.equal(result.ci.contexts?.length, 6);
  assert.equal(formatSnapshot(result).split('\n').length, 8);
});

test('rejects missing metadata and page limit exhaustion', async () => {
  const base = reader();
  await assert.rejects(snapshot('owner/repo', 42, async r => r.kind === 'rest' ? { ...pr, title: null } : base(r)), /metadata/i);
  const pages = Array.from({ length: 100 }, (_, i) => page([], `cursor-${i}`));
  await assert.rejects(snapshot('owner/repo', 42, reader({ threads: pages })), /limit/i);
  await assert.rejects(snapshot('owner/repo', 42, reader({ checks: [page([null])] })), /node/i);
});

test('GraphQL uses JSON stdin without shell interpolation', async () => {
  let call: { command: string; args: string[]; options: GhRunOptions } | undefined;
  await ghRequest({ kind: 'checks', repo: 'o/r', number: 4, sha, cursor: 'cursor' }, async (command, args, options) => { call = { command, args, options }; return '{}'; });
  assert.ok(call);
  assert.deepEqual(call.args, ['api', 'graphql', '--input', '-']);
  assert.ok(call.options.input);
  assert.equal((JSON.parse(call.options.input) as { variables: { sha: string } }).variables.sha, sha);
  assert.equal(call.options.shell, undefined);
  assert.ok(!call.options.input.includes('body'));
});

test('rejects malformed GraphQL errors and escapes untrusted display text', async () => {
  const base = reader();
  await assert.rejects(snapshot('owner/repo', 42, async r => {
    const result = await base(r) as JsonObject;
    if (r.kind !== 'rest') result.errors = {};
    return result;
  }), /GraphQL/);
  const result = await snapshot('owner/repo', 42, reader({ threads: [page([thread('t')])] }));
  result.title = 'title\nforged line';
  result.unresolvedThreads[0].path = 'a\nforged path';
  const formatted = formatSnapshot(result);
  assert.equal(formatted.split('\n').length, 8);
  assert.ok(formatted.includes('title\\nforged line'));
  assert.ok(formatted.includes('a\\nforged path'));
});


test('rejects conflicting duplicate check conclusions and thread resolution', async () => {
  await assert.rejects(snapshot('owner/repo', 42, reader({ checks: [page([check('x')], 'next'), page([{ ...check('x'), conclusion: 'FAILURE' }])] })), /conflicting duplicate/i);
  await assert.rejects(snapshot('owner/repo', 42, reader({ threads: [page([{ ...thread('x'), isResolved: true }], 'next'), page([thread('x')])] })), /conflicting duplicate/i);
});

test('reports open, closed and merged states in JSON and compact output', async () => {
  for (const [state, merged, expected] of [['open', false, 'open'], ['closed', false, 'closed'], ['closed', true, 'merged']] as const) {
    const base = reader();
    const result = await snapshot('owner/repo', 42, async request => {
      const value = await base(request) as JsonObject;
      return request.kind === 'rest' ? { ...value, state, merged } : value;
    });
    assert.equal(result.state, expected);
    assert.match(formatSnapshot(result), new RegExp(`State: ${expected}`));
    assert.equal(formatSnapshot(result).split('\n').length, 8);
  }
});

test('accepts identical duplicate fields in a different order and rejects a changing state', async () => {
  const original = check('x');
  const reordered = Object.fromEntries(Object.entries(original).reverse());
  const result = await snapshot('owner/repo', 42, reader({ checks: [page([original], 'next'), page([reordered])] }));
  assert.equal(result.ci.counts?.passed, 1);
  const base = reader();
  let reads = 0;
  await assert.rejects(snapshot('owner/repo', 42, async request => {
    const value = await base(request) as JsonObject;
    if (request.kind === 'rest' && reads++) return { ...value, state: 'closed' };
    return value;
  }), /state changed/i);
});
