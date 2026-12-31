// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { spawnSync, type SpawnSyncOptionsWithStringEncoding } from 'node:child_process';
import { pathToFileURL } from 'node:url';
import { isDeepStrictEqual } from 'node:util';

export type ParsedSnapshotArgs =
  | { help: true }
  | { help?: false; repo: string; number: number; json: boolean };

export type GhRequestParams =
  | { kind: 'rest'; repo: string; number: number }
  | { kind: 'threads'; repo: string; number: number; sha: string; cursor: string | null }
  | { kind: 'checks'; repo: string; number: number; sha: string; cursor: string | null };

export interface GhRunOptions {
  timeout: number;
  maxBuffer: number;
  input?: string;
  shell?: SpawnSyncOptionsWithStringEncoding['shell'];
}

export type GhRunner = (command: string, args: string[], options: GhRunOptions) => string | Promise<string>;
export type GhReader = (request: GhRequestParams) => Promise<unknown>;

export type CheckOutcome = 'passed' | 'failed' | 'pending' | 'skipped' | 'unknown';

export interface CheckCounts {
  passed: number;
  failed: number;
  pending: number;
  skipped: number;
  unknown: number;
}

export interface UnresolvedThread {
  id: string;
  path: string;
  line: number | null;
  url: string;
  isOutdated: boolean;
}

export type ProjectedContext =
  | { type: 'CheckRun'; id: string; name: string; status: string; conclusion: string | null; url: string | null }
  | { type: 'StatusContext'; id: string; context: string; state: string; url: string | null };

export interface PrSnapshot {
  repo: string;
  number: number;
  title: string;
  state: 'open' | 'closed' | 'merged';
  draft: boolean;
  openedAt: string;
  head: { ref: string; sha: string };
  base: { ref: string; sha: string };
  additions: number;
  deletions: number;
  fileCount: number;
  ci: {
    available: boolean;
    counts: CheckCounts | null;
    contexts: ProjectedContext[] | null;
  };
  unresolvedThreads: UnresolvedThread[];
}

type JsonObject = Record<string, unknown>;

const isObject = (value: unknown): value is JsonObject => value !== null && typeof value === 'object' && !Array.isArray(value);

const HELP = 'Usage: node tools/ci/pr-snapshot.mts --repo owner/name PR [--json]';
const MAX_PAGES = 100;
const escapeControls = (value: unknown): string => JSON.stringify(String(value)).slice(1, -1);
const QUERY = {
  threads: `query($owner:String!,$name:String!,$number:Int!,$cursor:String) {
    repository(owner:$owner,name:$name) { pullRequest(number:$number) { headRefOid
      reviewThreads(first:100,after:$cursor) { nodes { id path line isOutdated isResolved
        comments(first:1) { nodes { url } } } pageInfo { hasNextPage endCursor } } } } }`,
  checks: `query($owner:String!,$name:String!,$number:Int!,$sha:GitObjectID!,$cursor:String) {
    repository(owner:$owner,name:$name) { pullRequest(number:$number) { headRefOid }
      object(oid:$sha) { ... on Commit { statusCheckRollup { contexts(first:100,after:$cursor) {
        nodes { __typename ... on CheckRun { id name status conclusion detailsUrl }
          ... on StatusContext { id context state targetUrl } } pageInfo { hasNextPage endCursor } } } } } } }`,
} as const;

export function parseArgs(args: readonly string[]): ParsedSnapshotArgs {
  if (args.length === 1 && args[0] === '--help') return { help: true };
  const json = args.includes('--json');
  const rest = args.filter(x => x !== '--json');
  if (args.filter(x => x === '--json').length > 1 || rest.length !== 3 || rest[0] !== '--repo' ||
      !/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(rest[1]) || !/^[1-9]\d*$/.test(rest[2]) || !Number.isSafeInteger(Number(rest[2]))) throw new Error(HELP);
  return { repo: rest[1], number: Number(rest[2]), json };
}

function runGh(command: string, args: string[], options: GhRunOptions): string {
  const result = spawnSync(command, args, { ...options, encoding: 'utf8' });
  if (result.error || result.status !== 0) {
    const detail = result.error?.message || result.stderr?.trim() || result.status;
    throw new Error(`gh request failed: ${escapeControls(detail).slice(0, 500)}`);
  }
  return result.stdout;
}

export async function ghRequest(request: GhRequestParams, run: GhRunner = runGh): Promise<unknown> {
  const options: GhRunOptions = { timeout: 30_000, maxBuffer: 8 * 1024 * 1024 };
  let args: string[];
  if (request.kind === 'rest') args = ['api', '--method', 'GET', `repos/${request.repo}/pulls/${request.number}`];
  else {
    const [owner, name] = request.repo.split('/');
    args = ['api', 'graphql', '--input', '-'];
    options.input = JSON.stringify({
      query: QUERY[request.kind],
      variables: { owner, name, number: request.number, cursor: request.cursor, ...(request.kind === 'checks' ? { sha: request.sha } : {}) },
    });
  }
  return JSON.parse(await run('gh', args, options));
}

function required(condition: unknown, message: string): asserts condition {
  if (!condition) throw new Error(message);
}

function metadata(pr: unknown, number: number) {
  required(isObject(pr), 'Missing PR metadata');
  const head = isObject(pr.head) ? pr.head : undefined;
  const base = isObject(pr.base) ? pr.base : undefined;
  required(
    pr.number === number && typeof pr.title === 'string' && typeof pr.draft === 'boolean' &&
    (pr.state === 'open' || pr.state === 'closed') && typeof pr.merged === 'boolean' && !(pr.state === 'open' && pr.merged) &&
    typeof pr.created_at === 'string' &&
    (['additions', 'deletions', 'changed_files'] as const).every(k => typeof pr[k] === 'number' && Number.isSafeInteger(pr[k]) && (pr[k] as number) >= 0) &&
    typeof head?.sha === 'string' && /^[a-f0-9]{40}$/i.test(head.sha) && typeof head.ref === 'string' &&
    typeof base?.sha === 'string' && /^[a-f0-9]{40}$/i.test(base.sha) && typeof base.ref === 'string',
    'Missing PR metadata',
  );
  const state: 'open' | 'closed' | 'merged' = pr.merged ? 'merged' : pr.state;
  return {
    number,
    title: pr.title,
    state,
    draft: pr.draft,
    openedAt: pr.created_at,
    head: { ref: head.ref, sha: head.sha },
    base: { ref: base.ref, sha: base.sha },
    additions: pr.additions as number,
    deletions: pr.deletions as number,
    fileCount: pr.changed_files as number,
  };
}

async function collect(kind: 'threads' | 'checks', repo: string, number: number, sha: string, read: GhReader): Promise<JsonObject[] | null> {
  let cursor: string | null = null;
  const cursors = new Set<string>();
  const nodes = new Map<string, JsonObject>();
  for (let i = 0; i < MAX_PAGES; i++) {
    const response = await read({ kind, repo, number, sha, cursor });
    required(
      isObject(response)
      && (response.errors === undefined || (Array.isArray(response.errors) && response.errors.length === 0))
      && isObject(response.data) && isObject(response.data.repository),
      'GraphQL response unavailable or contains errors',
    );
    const repository = response.data.repository;
    const pullRequest = isObject(repository.pullRequest) ? repository.pullRequest : undefined;
    required(pullRequest?.headRefOid === sha, 'PR head changed during scan');
    let connection: unknown;
    if (kind === 'checks') {
      required(isObject(repository.object), 'Missing commit');
      if (repository.object.statusCheckRollup === null) { required(i === 0, 'Rollup disappeared during scan'); return null; }
      connection = isObject(repository.object.statusCheckRollup) ? repository.object.statusCheckRollup.contexts : undefined;
    } else {
      connection = pullRequest.reviewThreads;
    }
    required(
      isObject(connection) && Array.isArray(connection.nodes)
      && isObject(connection.pageInfo) && typeof connection.pageInfo.hasNextPage === 'boolean',
      'Missing connection or page info',
    );
    for (const node of connection.nodes) {
      required(isObject(node) && typeof node.id === 'string' && node.id.length > 0, 'Missing node ID');
      if (nodes.has(node.id)) {
        required(isDeepStrictEqual(nodes.get(node.id), node), 'Conflicting duplicate node');
      } else nodes.set(node.id, node);
    }
    if (!connection.pageInfo.hasNextPage) return [...nodes.values()];
    const next = connection.pageInfo.endCursor;
    required(typeof next === 'string' && next.length > 0 && !cursors.has(next), 'Missing or repeated pagination cursor');
    cursors.add(next); cursor = next;
  }
  throw new Error('Pagination page limit reached');
}

export function classifyCheck(node: JsonObject): CheckOutcome {
  if (node.__typename === 'CheckRun') {
    required(
      typeof node.name === 'string' && typeof node.status === 'string'
      && (node.conclusion === null || typeof node.conclusion === 'string')
      && (node.detailsUrl === null || typeof node.detailsUrl === 'string'),
      'Missing check metadata',
    );
    if (['QUEUED', 'IN_PROGRESS', 'WAITING', 'PENDING', 'REQUESTED'].includes(node.status)) return 'pending';
    if (node.status !== 'COMPLETED') return 'unknown';
    if (node.conclusion === 'SUCCESS') return 'passed';
    if (node.conclusion !== null && ['FAILURE', 'CANCELLED', 'TIMED_OUT', 'ACTION_REQUIRED', 'STARTUP_FAILURE', 'STALE'].includes(node.conclusion)) return 'failed';
    if (node.conclusion === 'SKIPPED') return 'skipped';
    return 'unknown';
  }
  if (node.__typename === 'StatusContext') {
    required(
      typeof node.context === 'string' && typeof node.state === 'string'
      && (node.targetUrl === null || typeof node.targetUrl === 'string'),
      'Missing status metadata',
    );
    const states: Record<string, CheckOutcome> = { SUCCESS: 'passed', FAILURE: 'failed', ERROR: 'failed', PENDING: 'pending' };
    return Object.hasOwn(states, node.state) ? states[node.state] : 'unknown';
  }
  throw new Error('Unknown check type');
}

export async function snapshot(repo: string, number: number, read: GhReader = ghRequest): Promise<PrSnapshot> {
  const first = metadata(await read({ kind: 'rest', repo, number }), number);
  const sha = first.head.sha;
  const threads = await collect('threads', repo, number, sha, read);
  required(threads !== null, 'Missing review threads');
  const checks = await collect('checks', repo, number, sha, read);
  const unresolvedThreads: UnresolvedThread[] = threads
    .filter(t => { required(typeof t.isResolved === 'boolean', 'Missing thread resolution'); return !t.isResolved; })
    .map(t => {
      const comments = isObject(t.comments) && Array.isArray(t.comments.nodes) ? t.comments.nodes : undefined;
      const firstComment = comments && isObject(comments[0]) ? comments[0] : undefined;
      const url = t.url ?? firstComment?.url;
      required(
        typeof t.id === 'string' && typeof t.path === 'string'
        && (t.line === null || (typeof t.line === 'number' && Number.isInteger(t.line)))
        && typeof t.isOutdated === 'boolean' && typeof url === 'string',
        'Missing thread metadata',
      );
      return { id: t.id, path: t.path, line: t.line, url, isOutdated: t.isOutdated };
    });
  const counts: CheckCounts | null = checks === null ? null : { passed: 0, failed: 0, pending: 0, skipped: 0, unknown: 0 };
  if (checks && counts) for (const check of checks) counts[classifyCheck(check)]++;
  const last = metadata(await read({ kind: 'rest', repo, number }), number);
  required(last.head.sha === sha, 'PR head changed before output');
  required(last.state === first.state, 'PR state changed before output');
  const contexts: ProjectedContext[] | null = checks?.map((check): ProjectedContext => check.__typename === 'CheckRun'
    ? {
      type: 'CheckRun',
      id: check.id as string,
      name: check.name as string,
      status: check.status as string,
      conclusion: check.conclusion as string | null,
      url: check.detailsUrl as string | null,
    }
    : {
      type: 'StatusContext',
      id: check.id as string,
      context: check.context as string,
      state: check.state as string,
      url: check.targetUrl as string | null,
    }) ?? null;
  return { repo, ...first, ci: { available: checks !== null, counts, contexts }, unresolvedThreads };
}

export function formatSnapshot(value: PrSnapshot): string {
  const ci = value.ci.available && value.ci.counts
    ? Object.entries(value.ci.counts).map(([k, v]) => `${k}=${v}`).join(' ')
    : 'unavailable';
  return [
    `${value.repo} #${value.number}: ${escapeControls(value.title)}`,
    `Head: ${escapeControls(value.head.ref)} ${value.head.sha}`,
    `Base: ${escapeControls(value.base.ref)} ${value.base.sha}`,
    `State: ${value.state}; draft: ${value.draft}; opened: ${escapeControls(value.openedAt)}`,
    `Changes: +${value.additions} -${value.deletions}, ${value.fileCount} files`,
    `CI observed: ${ci}`,
    `Unresolved threads: ${value.unresolvedThreads.length}`,
    `Thread metadata (first 3; use --json for all): ${JSON.stringify(value.unresolvedThreads.slice(0, 3))}`,
  ].join('\n');
}

async function main(): Promise<void> {
  try {
    const args = parseArgs(process.argv.slice(2));
    if (args.help) { console.log(HELP); return; }
    const result = await snapshot(args.repo, args.number);
    console.log(args.json ? JSON.stringify(result) : formatSnapshot(result));
  } catch (error) { console.error(error instanceof Error ? error.message : String(error)); process.exitCode = 1; }
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await main();
