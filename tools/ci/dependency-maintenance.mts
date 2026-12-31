// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { appendFileSync, existsSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

export interface DiscoveredSource {
  id: string;
  sha256: string;
}

export interface ManualSource {
  id: string;
  path: string;
  anchor: string;
  scope?: 'file' | 'anchor-line' | 'markers' | string;
}

export interface HistoryEntry {
  date: string;
  pr?: string;
  kind: 'review' | 'fingerprint-refresh' | 'initial' | string;
  summary: string[];
}

export interface MaintenanceRecord {
  id: string;
  issue: string;
  responsibleScope: string;
  reason: string;
  upstreamStatus: string;
  upstreamTrigger: string;
  lastVerified: string;
  reviewDue: string;
  evidence: string[];
  removalCriteria: string;
  nextAction: string;
  sources: DiscoveredSource[];
  history: HistoryEntry[];
  coverPaths?: string[];
  verification?: string;
  [key: string]: unknown;
}

export interface OverdueItem {
  id: string;
  issue: string;
  reviewDue: string;
  daysOverdue: number;
  responsibleScope: string;
  nextAction: string;
}

export interface PullRequestEvalContext {
  changedFiles?: unknown;
  baseRecords?: unknown;
  baseManualSources?: unknown;
  manualSources?: unknown;
}

export interface EvaluateOptions {
  warnOverdue?: boolean;
}

export interface EvaluationResult {
  ok: boolean;
  complete: boolean;
  errors: string[];
  warnings: string[];
  overdue: OverdueItem[];
}

interface StarlarkCall {
  name: string;
  body: string[];
  attributes: Map<string, string[]>;
}

type JsonObject = Record<string, unknown>;

// A review more than this many days overdue fails every pull request, touched or not, so reviews cannot lapse forever.
export const OVERDUE_ESCALATION_DAYS = 30;
export const LEDGER_DIR = 'tools/ci/dependency-maintenance';
export const MANUAL_SOURCES_FILE = 'manual-sources.json';
export const MANUAL_SOURCES_PATH = `${LEDGER_DIR}/${MANUAL_SOURCES_FILE}`;
export const LEGACY_LEDGER_PATH = 'tools/ci/dependency-maintenance.json';
// The only record fields a renewal may change; a pull request changing anything else touches the record.
export const RENEWAL_FIELDS = ['lastVerified', 'reviewDue', 'history'] as const;
export const HISTORY_KINDS = new Set(['review', 'fingerprint-refresh', 'initial']);
export const MANUAL_SOURCE_SCOPES = new Set(['file', 'anchor-line', 'markers']);
export const GMM_RELEVANT_ATTRIBUTES = [
  'additional_coursier_options',
  'resolver',
  'version_conflict_policy',
  'duplicate_version_warning',
] as const;

const RECORD_ID_PATTERN = /^[a-z0-9][a-z0-9-]*$/;
const HISTORY_ENTRY_KEYS = new Set(['date', 'pr', 'kind', 'summary']);
const MANUAL_SOURCE_KEYS = new Set(['id', 'path', 'anchor', 'scope']);
const MARKER_LINE_PATTERN = /^\s*(?:#|\/\/)\s*dependency-maintenance:(start|end)\s+([^\s]+)\s*$/;

export const recordPath = (id: string): string => `${LEDGER_DIR}/${id}.json`;
export const isLedgerPath = (path: string): boolean =>
  path === LEGACY_LEDGER_PATH || (path.startsWith(`${LEDGER_DIR}/`) && path.endsWith('.json'));

export const fingerprint = (text: string): string => createHash('sha256').update(text).digest('hex');

function isPlainObject(value: unknown): value is JsonObject {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

// A small lexical inventory, not a Starlark evaluator. Strings/comments cannot introduce calls.
function tokens(text: string): string[] {
  const result: string[] = [];
  const pattern = /\s+|#[^\n]*|"""[\s\S]*?"""|'''[\s\S]*?'''|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[A-Za-z_][A-Za-z_0-9]*|[^\s]/gy;
  let match: RegExpExecArray | null;
  while ((match = pattern.exec(text))) {
    const value = match[0];
    if (/^\s|^#/.test(value)) continue;
    result.push(value);
  }
  const qualified: string[] = [];
  for (let index = 0; index < result.length; index++) {
    if (result[index] === '.' && /^[A-Za-z_]/.test(qualified.at(-1) ?? '') && /^[A-Za-z_]/.test(result[index + 1] ?? '')) {
      qualified[qualified.length - 1] += '.' + result[++index];
    } else qualified.push(result[index]);
  }
  return qualified;
}

function calls(all: readonly string[]): StarlarkCall[] {
  const result: StarlarkCall[] = [];
  for (let index = 0; index < all.length - 1; index++) {
    if (!/^[A-Za-z_]/.test(all[index]) || all[index + 1] !== '(') continue;
    let depth = 1;
    let end = index + 2;
    for (; end < all.length && depth; end++) {
      if ('([{'.includes(all[end])) depth++;
      else if (')]}'.includes(all[end])) depth--;
    }
    if (depth) throw new Error(`Unclosed Starlark call: ${all[index]}`);
    const body = all.slice(index + 2, end - 1);
    const attributes = new Map<string, string[]>();
    let start = 0;
    depth = 0;
    for (let offset = 0; offset <= body.length; offset++) {
      const token = body[offset];
      if (offset === body.length || (token === ',' && depth === 0)) {
        const argument = body.slice(start, offset);
        if (argument[1] === '=') attributes.set(argument[0], argument.slice(2));
        start = offset + 1;
      } else if ('([{'.includes(token)) depth++;
      else if (')]}'.includes(token)) depth--;
    }
    result.push({ name: all[index], body, attributes });
  }
  return result;
}

function literal(values: readonly string[] | undefined, description: string): string {
  if (values?.length !== 1 || !/^['"]/.test(values[0])) throw new Error(`Inventory needs a literal ${description}`);
  return values[0].slice(1, -1);
}

function extractManualContent(source: { id: string; anchor: string; scope?: unknown }, text: string): string {
  const scope = source.scope ?? 'file';
  if (typeof scope !== 'string' || !MANUAL_SOURCE_SCOPES.has(scope)) {
    throw new Error(`Invalid manual source scope for ${source.id}: ${String(source.scope)}`);
  }
  if (scope === 'file') {
    if (!text.includes(source.anchor)) throw new Error(`Missing manual anchor: ${source.id}`);
    return text;
  }
  const lines = text.split(/\r?\n/);
  if (scope === 'anchor-line') {
    const matched = lines.filter(line => line.includes(source.anchor));
    if (!matched.length) throw new Error(`Missing manual anchor: ${source.id}`);
    return matched.join('\n');
  }
  // scope === "markers": extract lines strictly between paired start/end markers for source.id.
  const blocks: string[] = [];
  let startIndex = -1;
  for (let index = 0; index < lines.length; index++) {
    const match = lines[index].match(MARKER_LINE_PATTERN);
    if (!match || match[2] !== source.id) continue;
    if (match[1] === 'start') {
      if (startIndex !== -1) throw new Error(`Unbalanced manual markers: ${source.id}`);
      startIndex = index;
    } else {
      if (startIndex === -1) throw new Error(`Unbalanced manual markers: ${source.id}`);
      const blockLines = lines.slice(startIndex + 1, index);
      if (!blockLines.length) throw new Error(`Empty manual marker block: ${source.id}`);
      blocks.push(blockLines.join('\n'));
      startIndex = -1;
    }
  }
  if (startIndex !== -1 || !blocks.length) throw new Error(`Missing or unbalanced manual markers: ${source.id}`);
  if (blocks.length > 1) throw new Error(`Duplicate manual marker block: ${source.id}`);
  const scoped = blocks[0];
  if (!scoped.includes(source.anchor)) throw new Error(`Missing manual anchor: ${source.id}`);
  return scoped;
}

export function inventory(files: ReadonlyMap<string, string>, manualSources: unknown = []): DiscoveredSource[] {
  const found = new Map<string, DiscoveredSource>();
  function add(id: string, content: string): void {
    if (found.has(id)) throw new Error(`Duplicate inventory source: ${id}`);
    found.set(id, { id, sha256: fingerprint(content) });
  }
  for (const [path, text] of files) {
    if (path.endsWith('.patch')) add(`${path}:patch`, text);
    if (!/(?:\.bzl|\.bazel|(?:^|\/)WORKSPACE(?:\.bazel)?)$/.test(path)) continue;
    const all = tokens(text);
    const parsed = calls(all);
    const downloadNames = new Set(['http_file', 'http_archive', 'git_repository', 'new_git_repository']);
    for (const call of parsed.filter(value => value.name === 'load')) {
      for (const [alias, value] of call.attributes) {
        if (value.length === 1 && downloadNames.has(value[0].slice(1, -1))) downloadNames.add(alias);
      }
    }
    if (parsed.some(call => downloadNames.has(call.name) ||
      (path.endsWith('.bzl') && /\.(?:download|download_and_extract)$/.test(call.name)))) {
      // Include versions, URL templates, checksums and loop data defined outside the call.
      add(`${path}:direct-download`, text);
    }
    for (const call of parsed) {
      if (['archive_override', 'git_override', 'local_path_override', 'single_version_override', 'multiple_version_override'].includes(call.name)) {
        const moduleName = literal(call.attributes.get('module_name'), 'module_name');
        const declaration = parsed.find(value => value.name === 'bazel_dep' && value.attributes.get('name')?.[0]?.slice(1, -1) === moduleName);
        add(`${path}:${call.name}:${moduleName}`, JSON.stringify([call.body, declaration?.attributes.get('version')]));
      } else if (/\.override$/.test(call.name) && call.attributes.has('coordinates')) {
        add(`${path}:maven.override:${literal(call.attributes.get('coordinates'), 'coordinates')}`, JSON.stringify(call.body));
      } else if (/\.install$/.test(call.name) && call.attributes.has('artifacts')) {
        const name = call.attributes.has('name') ? literal(call.attributes.get('name'), 'Maven repository name') : 'maven';
        const prefix = `${path}:maven.install:${name}`;
        const lock = call.attributes.get('lock_file');
        const strict = call.attributes.get('fail_if_repin_required');
        // Unknown/triple/raw/escaped strings remain debt; do not partially decode delimiters.
        const plainString = lock?.length === 1 && /^(?:"[^"\\\r\n]*"|'[^'\\\r\n]*')$/.test(lock[0]);
        const literalPath = plainString && lock[0].slice(1, -1).trim();
        if (!literalPath || strict?.join('') !== 'True') {
          add(`${prefix}:unlocked`, JSON.stringify([lock ?? [], strict ?? []]));
        }
        const checksum = call.attributes.get('fail_on_missing_checksum');
        // rules_jvm_external 6.10 defaults to True; unknown explicit expressions may disable it.
        if (checksum && !(checksum.length === 1 && checksum[0] === 'True')) {
          add(`${prefix}:missing-checksums`, JSON.stringify(checksum));
        }
        if (call.attributes.get('fetch_sources')?.join('') !== 'True') add(`${prefix}:sources-disabled`, 'fetch_sources disabled');
        const options = call.attributes.get('additional_coursier_options');
        if (options?.some(value => /^['"]--enable-modules['"]$/.test(value))) {
          const gmmAttributes = GMM_RELEVANT_ATTRIBUTES
            .filter(attr => call.attributes.has(attr))
            .map(attr => [attr, call.attributes.get(attr)]);
          add(`${prefix}:gmm`, JSON.stringify(gmmAttributes));
        }
      }
    }
  }
  if (!Array.isArray(manualSources)) throw new Error('manualSources must be an array');
  for (const source of manualSources) {
    if (!isPlainObject(source)) throw new Error('Invalid manual source');
    for (const key of Object.keys(source)) {
      if (!MANUAL_SOURCE_KEYS.has(key)) throw new Error(`Unknown manual source key: ${key}`);
    }
    if (typeof source.id !== 'string' || !source.id.trim() || typeof source.path !== 'string') throw new Error('Invalid manual source');
    if (typeof source.anchor !== 'string' || !source.anchor.trim()) throw new Error('Invalid manual anchor');
    const text = files.get(source.path);
    if (text === undefined) throw new Error(`Missing manual source: ${source.path}`);
    add(`manual:${source.id}`, extractManualContent({ id: source.id, anchor: source.anchor, scope: source.scope }, text));
  }
  return [...found.values()].sort((left, right) => left.id.localeCompare(right.id, 'en'));
}

export function loadLedger(root: string): { records: MaintenanceRecord[]; manualSources: ManualSource[] } {
  const dir = resolve(root, LEDGER_DIR);
  let entries;
  try {
    entries = readdirSync(dir, { withFileTypes: true }).sort((left, right) => left.name.localeCompare(right.name, 'en'));
  } catch (error) {
    throw new Error(`Cannot read ledger directory ${LEDGER_DIR}: ${error instanceof Error ? error.message : String(error)}`);
  }
  let manualSources: ManualSource[] | undefined;
  const records: MaintenanceRecord[] = [];
  for (const item of entries) {
    if (!item.isFile() || !item.name.endsWith('.json')) {
      throw new Error(`Unexpected entry in ${LEDGER_DIR}: ${item.name}`);
    }
    const parsed: unknown = JSON.parse(readFileSync(resolve(dir, item.name), 'utf8'));
    if (item.name === MANUAL_SOURCES_FILE) {
      if (!Array.isArray(parsed)) throw new Error(`${MANUAL_SOURCES_PATH} must be a JSON array`);
      manualSources = parsed as ManualSource[];
      continue;
    }
    if (!isPlainObject(parsed)) throw new Error(`${LEDGER_DIR}/${item.name} must be a JSON object`);
    if (typeof parsed.id !== 'string' || item.name !== `${parsed.id}.json`) {
      throw new Error(`Ledger filename ${LEDGER_DIR}/${item.name} must match record id (${String(parsed.id ?? '<missing>')})`);
    }
    records.push(parsed as MaintenanceRecord);
  }
  if (manualSources === undefined) throw new Error(`Missing ${MANUAL_SOURCES_PATH}`);
  return { records, manualSources };
}

function validDate(value: unknown): value is string {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return false;
  const date = new Date(`${value}T00:00:00Z`);
  return Number.isFinite(date.getTime()) && date.toISOString().slice(0, 10) === value;
}

const DAY_MS = 86400000;

// Repository paths a record covers: the file named by each source id, the registered manual source path, and any
// explicit `coverPaths` (files that select the covered dependency version, such as a version catalog).
function coveredPaths(entry: JsonObject, manualSources: unknown, errors: string[], label: string): Set<string> {
  const manual = new Map<unknown, unknown>(
    (Array.isArray(manualSources) ? manualSources : [])
      .map(source => isPlainObject(source) ? [source.id, source.path] as const : [undefined, undefined] as const),
  );
  const paths = new Set<string>();
  for (const source of Array.isArray(entry.sources) ? entry.sources : []) {
    if (!isPlainObject(source) || typeof source.id !== 'string') continue;
    if (source.id.startsWith('manual:')) {
      const path = manual.get(source.id.slice('manual:'.length));
      if (typeof path === 'string' && path) paths.add(path);
      else errors.push(`${label} covers unknown manual source: ${source.id}`);
    } else {
      const colon = source.id.indexOf(':');
      if (colon > 0) paths.add(source.id.slice(0, colon));
      else errors.push(`${label} covers a source with no file path: ${source.id}`);
    }
  }
  if (Array.isArray(entry.coverPaths)) {
    for (const path of entry.coverPaths) if (typeof path === 'string' && path) paths.add(path);
  }
  return paths;
}

// Key-order-independent JSON, so comparing a record or manual source with its base version ignores formatting.
const canonical = (value: unknown): string => JSON.stringify(value, (_key, item: unknown) =>
  item && typeof item === 'object' && !Array.isArray(item)
    ? Object.fromEntries(Object.entries(item as JsonObject).sort(([left], [right]) => left < right ? -1 : 1))
    : item);

function withoutRenewalFields(entry: JsonObject): string {
  const copy: JsonObject = { ...entry };
  for (const field of RENEWAL_FIELDS) delete copy[field];
  // Legacy records before the per-record ledger split stored history in `verification`.
  delete copy.verification;
  return canonical(copy);
}

/**
 * Validates optional per-record `coverPaths` (and manual source paths) against the tracked files. A listed path must
 * be a plain repository file path that exists; a typo would otherwise silently narrow a record's coverage.
 */
export function checkCoverPaths(records: unknown, manualSources: unknown, tracked: ReadonlySet<string>): string[] {
  const errors: string[] = [];
  const check = (label: string, path: unknown): void => {
    if (typeof path !== 'string' || !path || path.startsWith('/') || path.split('/').includes('..') || /[*?[\]{}]/.test(path)) {
      errors.push(`${label} has an invalid cover path: ${JSON.stringify(path)}`);
    } else if (!tracked.has(path)) errors.push(`${label} covers a path that does not exist: ${path}`);
  };
  for (const entry of Array.isArray(records) ? records : []) {
    if (!isPlainObject(entry) || entry.coverPaths === undefined) continue;
    if (!Array.isArray(entry.coverPaths) || !entry.coverPaths.length) {
      errors.push(`${String(entry.id ?? '<unnamed>')} coverPaths must be a nonempty array`);
    } else for (const path of entry.coverPaths) check(`${String(entry.id)} coverPaths`, path);
  }
  for (const source of Array.isArray(manualSources) ? manualSources : []) {
    const obj = isPlainObject(source) ? source : undefined;
    check(`manual source ${String(obj?.id)}`, obj?.path);
  }
  return errors;
}

function validateHistory(entry: JsonObject | undefined, label: string, today: string, errors: string[]): void {
  if (!Array.isArray(entry?.history) || !entry.history.length) {
    errors.push(`${label} requires a nonempty history array`);
    return;
  }
  let previousDate: string | undefined;
  for (let index = 0; index < entry.history.length; index++) {
    const item: unknown = entry.history[index];
    const prefix = `${label} history[${index}]`;
    if (!isPlainObject(item)) {
      errors.push(`${prefix} must be an object`);
      continue;
    }
    for (const key of Object.keys(item)) {
      if (!HISTORY_ENTRY_KEYS.has(key)) errors.push(`${prefix} has unknown field ${key}`);
    }
    if (!validDate(item.date)) {
      errors.push(`${prefix} has an invalid date`);
    } else {
      if (item.date > today) errors.push(`${prefix} date is in the future`);
      if (previousDate && item.date > previousDate) errors.push(`${label} history must be ordered newest-first`);
      previousDate = item.date;
    }
    if (typeof item.kind !== 'string' || !HISTORY_KINDS.has(item.kind)) {
      errors.push(`${prefix} has an invalid kind`);
    }
    if (item.pr !== undefined && (typeof item.pr !== 'string' || !/^#[1-9][0-9]*$/.test(item.pr))) {
      errors.push(`${prefix} has an invalid pr reference`);
    }
    if (!Array.isArray(item.summary) || !item.summary.length ||
        item.summary.some(line => typeof line !== 'string' || !line.trim())) {
      errors.push(`${prefix} requires nonempty summary lines`);
    }
  }
}

// Why a pull request touches an overdue record: a covered file changed, or the record itself changed beyond renewal.
function touchReasons(
  entry: JsonObject,
  paths: ReadonlySet<string>,
  context: {
    changedFiles: readonly string[];
    baseRecords?: readonly unknown[];
    baseManualSources?: readonly unknown[];
    manualSources?: readonly unknown[];
  },
): string[] {
  const reasons = [...paths].filter(path => context.changedFiles.includes(path)).map(path => `changes ${path}`);
  const entryId = typeof entry.id === 'string' ? entry.id : '';
  const entryPath = recordPath(entryId);
  if (context.changedFiles.includes(entryPath) || context.changedFiles.includes(LEGACY_LEDGER_PATH)) {
    const before = context.baseRecords?.find((record): record is JsonObject => isPlainObject(record) && record.id === entry.id);
    if (!before) reasons.push('adds or renames the record');
    else if (withoutRenewalFields(before) !== withoutRenewalFields(entry)) reasons.push('edits the record beyond renewal');
  }
  if (context.changedFiles.includes(MANUAL_SOURCES_PATH) || context.changedFiles.includes(LEGACY_LEDGER_PATH)) {
    // Editing the path, anchor or scope of a manual source the record covers touches it too.
    for (const source of Array.isArray(entry.sources) ? entry.sources : []) {
      if (!isPlainObject(source) || typeof source.id !== 'string' || !source.id.startsWith('manual:')) continue;
      const id = source.id.slice('manual:'.length);
      const now = context.manualSources?.find(manual => isPlainObject(manual) && manual.id === id);
      const was = context.baseManualSources?.find(manual => isPlainObject(manual) && manual.id === id);
      if (canonical(now) !== canonical(was)) reasons.push(`edits manual source ${id}`);
    }
  }
  return reasons;
}

/**
 * Checks the ledger against discovered sources.
 *
 * Without `context` (scheduled, push and local runs) any overdue review is an error. With
 * `context = { changedFiles, baseRecords, baseManualSources, manualSources }` (pull requests) an overdue review is an error only when
 * the pull request touches what the record covers or the review is more than OVERDUE_ESCALATION_DAYS late;
 * otherwise it is a warning. Anything unreadable fails. `options.warnOverdue` downgrades overdue reviews to warnings
 * when there is no pull-request context (main pushes in CI); it never relaxes the pull-request rules.
 * `complete` is false when a record's dates were unreadable, so an empty `overdue` list cannot be trusted.
 */
export function evaluate(
  discovered: readonly DiscoveredSource[],
  records: unknown,
  now = new Date(),
  context: PullRequestEvalContext | undefined = undefined,
  options: EvaluateOptions = {},
): EvaluationResult {
  const errors: string[] = [];
  let complete = true; // false when a record's dates could not be evaluated, so overdue records may be missing
  const warnings: string[] = [];
  const overdue: OverdueItem[] = [];
  const known = new Map<string, string>();
  const ids = new Set<string>();
  if (!Array.isArray(records)) return { ok: false, complete: false, errors: ['records must be an array'], warnings, overdue };
  let validContext: {
    changedFiles: string[];
    baseRecords?: unknown[];
    baseManualSources?: unknown[];
    manualSources?: unknown[];
  } | undefined;
  if (context !== undefined) {
    if (!Array.isArray(context.changedFiles) || context.changedFiles.some(path => typeof path !== 'string' || !path)) {
      return { ok: false, complete: false, errors: ['changed files are unavailable or malformed; cannot scope overdue reviews to this pull request'], warnings, overdue };
    }
    const changedFiles = context.changedFiles as string[];
    const ledgerChanged = changedFiles.some(isLedgerPath);
    if (ledgerChanged && (!Array.isArray(context.baseRecords) || !Array.isArray(context.baseManualSources))) {
      return { ok: false, complete: false, errors: ['base ledger is unavailable; cannot tell a renewal from other edits'], warnings, overdue };
    }
    validContext = {
      changedFiles,
      baseRecords: Array.isArray(context.baseRecords) ? context.baseRecords : undefined,
      baseManualSources: Array.isArray(context.baseManualSources) ? context.baseManualSources : undefined,
      manualSources: Array.isArray(context.manualSources) ? context.manualSources : undefined,
    };
  }
  const ledgerChanged = validContext?.changedFiles.some(isLedgerPath) ?? false;
  const today = now.toISOString().slice(0, 10);
  for (const rawEntry of records) {
    const entry = isPlainObject(rawEntry) ? rawEntry : undefined;
    const label = typeof entry?.id === 'string' ? entry.id : '<unnamed>';
    for (const field of ['id', 'issue', 'responsibleScope', 'reason', 'upstreamStatus', 'upstreamTrigger',
      'lastVerified', 'reviewDue', 'removalCriteria', 'nextAction'] as const) {
      const value = entry?.[field];
      if (typeof value !== 'string' || !value.trim()) errors.push(`${label} requires ${field}`);
    }
    if (typeof entry?.id === 'string' && entry.id.trim() && !RECORD_ID_PATTERN.test(entry.id)) {
      errors.push(`${label} id must be kebab-case`);
    }
    if (ids.has(label)) errors.push(`Duplicate record: ${label}`);
    ids.add(label);
    validateHistory(entry, label, today, errors);
    if (ledgerChanged && validContext && entry && typeof entry.id === 'string' && validContext.changedFiles.includes(recordPath(entry.id))) {
      const before = validContext.baseRecords?.find((record): record is JsonObject => isPlainObject(record) && record.id === entry.id);
      if (before && Array.isArray(before.history) &&
          (entry.lastVerified !== before.lastVerified || entry.reviewDue !== before.reviewDue)) {
        const newest = Array.isArray(entry.history) && isPlainObject(entry.history[0]) ? entry.history[0] : undefined;
        if (!Array.isArray(entry.history) || entry.history.length <= before.history.length ||
            canonical(entry.history) === canonical(before.history)) {
          errors.push(`${label} advances lastVerified/reviewDue without adding a history entry`);
        } else if (validDate(entry.lastVerified) && validDate(newest?.date) &&
            newest.date < entry.lastVerified) {
          errors.push(`${label} advances lastVerified/reviewDue with latest history date (${newest.date}) older than lastVerified (${entry.lastVerified})`);
        }
      }
    }
    if (typeof entry?.issue !== 'string' || !/^https:\/\/github\.com\/albertocavalcante\/gvy\/issues\/[1-9][0-9]*$/.test(entry.issue)) {
      errors.push(`${label} requires a gvy issue URL`);
    }
    if (!Array.isArray(entry?.evidence) || !entry.evidence.length || entry.evidence.some(url => {
      try { return typeof url !== 'string' || new URL(url).protocol !== 'https:'; } catch { return true; }
    })) errors.push(`${label} requires HTTPS evidence URLs`);
    if (!entry || !validDate(entry.lastVerified) || !validDate(entry.reviewDue)) {
      errors.push(`${label} has an invalid verification/review date`);
      complete = false;
    } else {
      if (entry.lastVerified > today) errors.push(`${label} verification is in the future`);
      if (entry.reviewDue < today) {
        const daysOverdue = Math.round((Date.parse(today) - Date.parse(entry.reviewDue)) / DAY_MS);
        overdue.push({
          id: typeof entry.id === 'string' ? entry.id : label,
          issue: typeof entry.issue === 'string' ? entry.issue : '',
          reviewDue: entry.reviewDue,
          daysOverdue,
          responsibleScope: typeof entry.responsibleScope === 'string' ? entry.responsibleScope : '',
          nextAction: typeof entry.nextAction === 'string' ? entry.nextAction : '',
        });
        const message = `${label} review overdue: ${entry.reviewDue} (${String(entry.issue)})`;
        if (!validContext && options.warnOverdue) {
          warnings.push(`${message}; ${daysOverdue} day${daysOverdue === 1 ? '' : 's'} overdue (reported, not enforced, on this event)`);
        } else if (!validContext) errors.push(message);
        else if (daysOverdue > OVERDUE_ESCALATION_DAYS) {
          errors.push(`${message}; ${daysOverdue} days overdue exceeds the ${OVERDUE_ESCALATION_DAYS}-day limit, so every pull request fails until it is renewed`);
        } else {
          const reasons = touchReasons(entry, coveredPaths(entry, validContext.manualSources, errors, label), validContext);
          if (reasons.length) errors.push(`${message}; this pull request touches it (${reasons.join('; ')}); renew the review first`);
          else warnings.push(`${message}; ${daysOverdue} day${daysOverdue === 1 ? '' : 's'} overdue, not touched by this pull request (fails after ${OVERDUE_ESCALATION_DAYS} days)`);
        }
      }
      const days = (Date.parse(entry.reviewDue) - Date.parse(entry.lastVerified)) / DAY_MS;
      if (days < 0 || days > 90) errors.push(`${label} review must be within 90 days after verification`);
    }
    if (!Array.isArray(entry?.sources) || !entry.sources.length) errors.push(`${label} requires exact sources`);
    else for (const source of entry.sources) {
      if (!isPlainObject(source) || typeof source.id !== 'string' || !source.id.trim()
        || typeof source.sha256 !== 'string' || !/^[a-f0-9]{64}$/.test(source.sha256)) {
        errors.push(`${label} has an invalid source fingerprint`);
        continue;
      }
      if (known.has(source.id)) errors.push(`Duplicate source: ${source.id}`);
      known.set(source.id, source.sha256);
    }
  }
  const current = new Set<string>();
  for (const source of discovered) {
    current.add(source.id);
    if (!known.has(source.id)) errors.push(`Untracked source: ${source.id}`);
    else if (known.get(source.id) !== source.sha256) errors.push(`Changed source needs verification: ${source.id}`);
  }
  for (const id of known.keys()) if (!current.has(id)) errors.push(`Stale source: ${id}; remove or correct its record`);
  return { ok: errors.length === 0, complete, errors, warnings, overdue };
}

const git = (root: string, args: readonly string[]): string => {
  try {
    return execFileSync('git', args, { cwd: root, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, stdio: ['ignore', 'pipe', 'pipe'] });
  } catch (error) {
    const err = error as { stderr?: unknown; message?: string };
    throw new Error(`git ${args[0]} failed: ${String(err.stderr || err.message || error).trim()}`);
  }
};

function readBaseLedgerFromGit(root: string, commit: string): { records: unknown[]; manualSources: unknown[] } {
  const listed = git(root, ['ls-tree', '--name-only', commit, `${LEDGER_DIR}/`]).split(/\r?\n/).filter(Boolean);
  if (listed.length) {
    let manualSources: unknown[] | undefined;
    const records: unknown[] = [];
    for (const file of listed.sort((left, right) => left.localeCompare(right, 'en'))) {
      if (!file.endsWith('.json')) throw new Error(`Unexpected file in base ${LEDGER_DIR}: ${file}`);
      const parsed: unknown = JSON.parse(git(root, ['show', `${commit}:${file}`]));
      if (file === MANUAL_SOURCES_PATH) {
        if (!Array.isArray(parsed)) throw new Error(`Base ${MANUAL_SOURCES_PATH} must be an array`);
        manualSources = parsed;
      } else {
        records.push(parsed);
      }
    }
    if (manualSources === undefined) throw new Error(`Base ledger is missing ${MANUAL_SOURCES_PATH}`);
    return { records, manualSources };
  }
  const legacy = JSON.parse(git(root, ['show', `${commit}:${LEGACY_LEDGER_PATH}`])) as {
    records: unknown[];
    manualSources: unknown[];
  };
  return { records: legacy.records, manualSources: legacy.manualSources };
}

/** Pull-request context from the event payload and git history. Throws, never guesses, when anything is missing. */
export function pullRequestContext(
  root: string,
  eventPath: string | undefined,
  manualSources: readonly ManualSource[],
): PullRequestEvalContext {
  if (!eventPath) throw new Error('pull_request run has no GITHUB_EVENT_PATH; cannot determine changed files');
  let payload: { pull_request?: { base?: { sha?: unknown }; head?: { sha?: unknown } } };
  try { payload = JSON.parse(readFileSync(eventPath, 'utf8')) as typeof payload; }
  catch (error) { throw new Error(`Cannot read the pull_request event payload: ${error instanceof Error ? error.message : String(error)}`); }
  const shaPattern = /^(?:[a-f0-9]{40}|[a-f0-9]{64})$/;
  const base = payload?.pull_request?.base?.sha;
  const head = payload?.pull_request?.head?.sha;
  if (typeof base !== 'string' || typeof head !== 'string' || !shaPattern.test(base) || !shaPattern.test(head)) {
    throw new Error('The pull_request event payload lacks valid base and head SHAs');
  }
  // On a pull_request checkout HEAD is GitHub's merge commit of base and head: diff and read the base ledger against
  // its first parent, which is the exact base the checked-out ledger was merged onto. Otherwise (checkout of the head
  // itself, tests) fall back to the merge base of the payload SHAs.
  const parents = git(root, ['rev-list', '--parents', '-n', '1', 'HEAD']).trim().split(' ').slice(1);
  let from: string;
  let to = head;
  if (parents.length === 2 && parents[1] === head) {
    [from] = parents;
    to = 'HEAD';
  } else {
    from = git(root, ['merge-base', base, head]).trim();
    if (!shaPattern.test(from)) throw new Error('git merge-base returned no commit; fetch full history (fetch-depth: 0)');
  }
  const changedFiles = git(root, ['diff', '--name-only', '--no-renames', '-z', from, to]).split('\0').filter(Boolean);
  let baseRecords: unknown[] | undefined;
  let baseManualSources: unknown[] | undefined;
  if (changedFiles.some(isLedgerPath)) {
    try {
      const baseLedger = readBaseLedgerFromGit(root, from);
      baseRecords = baseLedger.records;
      baseManualSources = baseLedger.manualSources;
    } catch (error) { throw new Error(`Cannot read the base ledger: ${error instanceof Error ? error.message : String(error)}`); }
  }
  return { changedFiles, baseRecords, baseManualSources, manualSources };
}

export function formatLatestHistory(entry: { history?: readonly HistoryEntry[] } | undefined): string {
  const latest = Array.isArray(entry?.history) ? entry.history[0] : undefined;
  if (!latest) return '';
  const pr = latest.pr ? ` (${latest.pr})` : '';
  const text = Array.isArray(latest.summary) ? latest.summary.join(' ') : '';
  return `${latest.date}${pr} [${latest.kind}]: ${text}`;
}

export function overdueMarkdown(overdue: readonly OverdueItem[], runUrl = '', errors: readonly string[] = []): string {
  const escape = (value: unknown): string => String(value).replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('|', '\\|');
  return [
    ...(overdue.length ? [] : ['No review is known to be overdue, but the check could not confirm that every review is current.', '']),
    `${overdue.length} temporary dependency review${overdue.length === 1 ? ' is' : 's are'} overdue. Pull requests that touch a ` +
      `covered file fail until the record is renewed, and every pull request fails once a review is more than ` +
      `${OVERDUE_ESCALATION_DAYS} days overdue.`, '',
    '| Record | Tracker | Due | Days overdue | Scope | Next action |', '| --- | --- | --- | ---: | --- | --- |',
    ...overdue.map(item => `| ${escape(item.id)} | ${escape(item.issue)} | ${escape(item.reviewDue)} | ${item.daysOverdue} | ${escape(item.responsibleScope)} | ${escape(item.nextAction)} |`), '',
    'Renew a record by rechecking its upstream status and updating `lastVerified`, `reviewDue` and `history` in ' +
      `\`${LEDGER_DIR}/<id>.json\`; see \`docs/dependency-maintenance.md\`.`,
    ...(errors.length ? ['', '### Check errors', '', ...errors.map(error => `- ${escape(error)}`)] : []),
    ...(runUrl ? ['', `Latest scheduled run: ${runUrl}`] : []), '',
  ].join('\n');
}

function main(args: string[]): void {
  let root = resolve(fileURLToPath(new URL('../..', import.meta.url)));
  let list = false;
  let now = new Date();
  let reportDir: string | undefined;
  let warnOverdue = false;
  for (let index = 0; index < args.length; index++) {
    if (args[index] === '--root' && args[index + 1]) root = resolve(args[++index]);
    else if (args[index] === '--inventory') list = true;
    else if (args[index] === '--report-dir' && args[index + 1]) reportDir = resolve(args[++index]);
    else if (args[index] === '--warn-overdue') warnOverdue = true;
    else if (args[index] === '--now' && validDate(args[index + 1])) now = new Date(`${args[++index]}T12:00:00Z`);
    else throw new Error('Usage: dependency-maintenance.mts [--root DIR] [--inventory] [--report-dir DIR] [--warn-overdue] [--now YYYY-MM-DD]');
  }
  const paths = execFileSync('git', ['ls-files', '--cached', '--others', '--exclude-standard', '-z'], { cwd: root, encoding: 'utf8' }).split('\0').filter(Boolean);
  const ledger = loadLedger(root);
  const manualPaths = new Set(Array.isArray(ledger.manualSources) ? ledger.manualSources.map(source => source.path) : []);
  const files = new Map<string, string>();
  for (const path of new Set(paths)) {
    if (existsSync(resolve(root, path)) && (/\.(?:bzl|bazel|patch)$|(?:^|\/)WORKSPACE$/.test(path) || manualPaths.has(path))) {
      files.set(path, readFileSync(resolve(root, path), 'utf8'));
    }
  }
  const discovered = inventory(files, ledger.manualSources);
  if (list) {
    console.log(JSON.stringify(discovered, null, 2));
    return;
  }
  // Only pull requests scope overdue reviews to their changes; scheduled, push and local runs fail on any overdue review.
  const context = process.env.GITHUB_EVENT_NAME === 'pull_request'
    ? pullRequestContext(root, process.env.GITHUB_EVENT_PATH, ledger.manualSources) : undefined;
  const result = evaluate(discovered, ledger.records, now, context, { warnOverdue });
  const coverErrors = checkCoverPaths(ledger.records, ledger.manualSources, new Set(paths));
  result.errors.push(...coverErrors);
  result.ok &&= coverErrors.length === 0;
  if (reportDir) {
    mkdirSync(reportDir, { recursive: true });
    const runUrl = process.env.GITHUB_RUN_ID && process.env.GITHUB_REPOSITORY
      ? `${process.env.GITHUB_SERVER_URL ?? 'https://github.com'}/${process.env.GITHUB_REPOSITORY}/actions/runs/${process.env.GITHUB_RUN_ID}` : '';
    const { ok, complete, overdue, errors } = result;
    writeFileSync(resolve(reportDir, 'overdue.json'), JSON.stringify({ ok, complete, overdue, errors }, null, 2));
    writeFileSync(resolve(reportDir, 'overdue.md'), overdueMarkdown(overdue, runUrl, errors));
  }
  const escape = (value: unknown): string => String(value).replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;');
  const summary = [
    '## Temporary dependency maintenance', '',
    `**${result.ok ? 'PASS' : 'FAIL'}**: ${discovered.length} exact sources; ${ledger.records?.length ?? 0} owned records.`, '',
    ...result.errors.map(error => `- ${escape(error)}`), '',
    ...(result.warnings.length ? ['> [!WARNING]', `> ${result.warnings.length} overdue review${result.warnings.length === 1 ? '' : 's'} not touched by this pull request:`,
      ...result.warnings.map(warning => `> - ${escape(warning)}`), ''] : []),
    ...(Array.isArray(ledger.records) ? ledger.records : []).map(entry =>
      `- **${escape(entry.id)}** ([tracker](${escape(entry.issue)})); ${escape(entry.responsibleScope)}; verified ${escape(entry.lastVerified)}, review due ${escape(entry.reviewDue)}. Status: ${escape(entry.upstreamStatus)} Trigger: ${escape(entry.upstreamTrigger)} Latest: ${escape(formatLatestHistory(entry))} Next: ${escape(entry.nextAction)} Removal: ${escape(entry.removalCriteria)}`), '',
    'See docs/dependency-maintenance.md. Inventory is static; a passing check is not candidate integration evidence.', '',
  ].join('\n');
  console.log(summary);
  // A notice, not a warning: an untouched overdue review is reported here and enforced after OVERDUE_ESCALATION_DAYS
  // (or when a pull request touches it). Validation Check fails on any new warning annotation
  // (check-runner-diagnostics.mts), which would otherwise turn this report into an immediate failure for every PR.
  for (const warning of result.warnings) console.log(`::notice title=Dependency review overdue::${warning.replaceAll('%', '%25').replaceAll('\r', '%0D').replaceAll('\n', '%0A')}`);
  if (process.env.GITHUB_STEP_SUMMARY) appendFileSync(process.env.GITHUB_STEP_SUMMARY, summary);
  if (!result.ok) process.exitCode = 1;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try { main(process.argv.slice(2)); }
  catch (error) { console.error(error instanceof Error ? error.message : String(error)); process.exitCode = 1; }
}
