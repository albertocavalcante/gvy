// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { appendFileSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

export interface DiagnosticException {
  diagnostic: string;
  owner: string;
  issue: string;
  reason: string;
  nextAction: string;
  acceptance: string;
  expires: string;
  requiresProof?: string;
}

export interface DiagnosticEvaluation {
  ok: boolean;
  unexpected: string[];
  accepted: DiagnosticException[];
  exceptions: DiagnosticException[];
}

const errorMessage = (error: unknown): string => (error instanceof Error ? error.message : String(error));

// Exact diagnostics, never regex allowlists: another file/target is new debt.
export function collectDiagnostics(log: string): string[] {
  const diagnostics = new Set<string>();
  let dependency = '';
  let action = 'unknown target';
  for (const raw of log.split(/\r?\n/)) {
    const line = raw.replace(/\x1b\[[0-9;]*m/g, '').replace(/^\[35m\s*/, '')
      .replace(/\S*\/_srcjars\//g, 'generated/')
      .replaceAll(`${process.cwd()}/`, '')
      .replace(/bazel-out\/[^/]+\/bin\//g, 'bazel-out/bin/')
      .replace(/Test execution time \([0-9.]+s excluding execution overhead\)/g, 'Test execution time (<elapsed>s excluding execution overhead)')
      .trim().replace(/\s+/g, ' ');
    const actionHeader = line.match(/^INFO: From \S+ (@?@?\/\/\S+) /);
    if (actionHeader) action = actionHeader[1].replace(/^@+/, '');
    if (/Please add the following dependencies:/.test(line)) {
      dependency = line.replace(/^.*?Please add/, 'Please add');
      continue;
    }
    if (dependency && !/^(?:INFO:|DEBUG:|\[|buildozer)/.test(line) && line) {
      dependency += ` ${line}`;
      if (/ to @?@?\/\//.test(line)) {
        diagnostics.add(dependency);
        dependency = '';
      }
      continue;
    }
    if (/\bWARNING\b|\bwarning:|\bWARN\b|Found duplicate artifact versions|canonical reproducible form|Please remove the following dependencies:|There were tests whose specified size is too big/.test(line)) {
      diagnostics.add(line.startsWith('generated/') ? `[${action}] ${line}` : line);
    }
  }
  if (dependency) diagnostics.add(dependency);
  return [...diagnostics].sort();
}

const LEDGER_V2_KEYS = new Set(['schemaVersion', 'groups']);
const GROUP_V2_KEYS = new Set([
  'id', 'owner', 'issue', 'expires', 'reason', 'nextAction', 'acceptance', 'diagnostics', 'requiresProof',
]);
const DIAGNOSTIC_ITEM_KEYS = new Set(['diagnostic', 'requiresProof']);
const REQUIRED_FIELDS = ['diagnostic', 'owner', 'issue', 'reason', 'nextAction', 'acceptance', 'expires'] as const;

function normalizeTextField(value: unknown, field: string): string {
  if (typeof value === 'string') return value;
  if (Array.isArray(value) && value.length > 0 && value.every((line): line is string => typeof line === 'string' && line.trim().length > 0)) {
    return value.join(' ');
  }
  throw new Error(`Exception requires ${field}`);
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

/**
 * Expands either a v1 flat exception array or a v2 grouped diagnostic ledger
 * ({ schemaVersion: 2, groups: [...] }) into flat exact-diagnostic entries.
 */
export function expandDiagnosticExceptions(raw: unknown): DiagnosticException[] {
  if (Array.isArray(raw)) return raw as DiagnosticException[];
  if (!isPlainObject(raw)) throw new Error('Exceptions must be an array or schemaVersion 2 ledger');
  for (const key of Object.keys(raw)) {
    if (!LEDGER_V2_KEYS.has(key)) throw new Error(`Unknown diagnostic ledger key: ${key}`);
  }
  if (raw.schemaVersion !== 2) throw new Error(`Unsupported diagnostic ledger schemaVersion: ${String(raw.schemaVersion)}`);
  if (!Array.isArray(raw.groups)) throw new Error('Diagnostic ledger groups must be an array');
  const groupIds = new Set<string>();
  const expanded: DiagnosticException[] = [];
  for (const group of raw.groups) {
    if (!isPlainObject(group)) throw new Error('Diagnostic ledger group must be an object');
    for (const key of Object.keys(group)) {
      if (!GROUP_V2_KEYS.has(key)) throw new Error(`Unknown diagnostic group key: ${key}`);
    }
    if (typeof group.id !== 'string' || !/^[a-z0-9][a-z0-9-]*$/.test(group.id)) {
      throw new Error('Diagnostic group requires a kebab-case id');
    }
    if (groupIds.has(group.id)) throw new Error(`Duplicate diagnostic group id: ${group.id}`);
    groupIds.add(group.id);
    if (!Array.isArray(group.diagnostics) || group.diagnostics.length === 0) {
      throw new Error(`Diagnostic group ${group.id} requires a nonempty diagnostics array`);
    }
    const reason = normalizeTextField(group.reason, 'reason');
    const nextAction = normalizeTextField(group.nextAction, 'nextAction');
    const acceptance = normalizeTextField(group.acceptance, 'acceptance');
    for (const item of group.diagnostics) {
      let diagnostic: unknown;
      let itemRequiresProof: unknown;
      if (typeof item === 'string') {
        diagnostic = item;
      } else if (isPlainObject(item)) {
        for (const key of Object.keys(item)) {
          if (!DIAGNOSTIC_ITEM_KEYS.has(key)) throw new Error(`Unknown diagnostic item key: ${key}`);
        }
        diagnostic = item.diagnostic;
        itemRequiresProof = item.requiresProof;
      } else {
        throw new Error(`Diagnostic group ${group.id} contains an invalid diagnostic item`);
      }
      const entry: Record<string, unknown> = {
        diagnostic,
        owner: group.owner,
        issue: group.issue,
        reason,
        nextAction,
        acceptance,
        expires: group.expires,
      };
      const requiresProof = itemRequiresProof ?? group.requiresProof;
      if (requiresProof !== undefined) entry.requiresProof = requiresProof;
      expanded.push(entry as unknown as DiagnosticException);
    }
  }
  return expanded;
}

export function evaluate(diagnostics: readonly string[], exceptions: unknown, now: Date = new Date()): DiagnosticEvaluation {
  const expanded = expandDiagnosticExceptions(exceptions);
  const known = new Map<string, DiagnosticException>();
  for (const entry of expanded) {
    if (!isPlainObject(entry)) throw new Error('Exception requires diagnostic');
    for (const field of REQUIRED_FIELDS) {
      const value = entry[field];
      if (typeof value !== 'string' || !value.trim()) {
        throw new Error(`Exception requires ${field}`);
      }
    }
    if (!/^https:\/\/github\.com\/albertocavalcante\/gvy\/issues\/[1-9][0-9]*$/.test(entry.issue)) {
      throw new Error('Exception requires a gvy issue URL');
    }
    const expiry = new Date(`${entry.expires}T00:00:00Z`);
    if (!/^\d{4}-\d{2}-\d{2}$/.test(entry.expires) || !Number.isFinite(expiry.getTime()) ||
        expiry.toISOString().slice(0, 10) !== entry.expires) throw new Error('Exception has invalid expiry date');
    if (entry.expires < now.toISOString().slice(0, 10)) throw new Error(`Expired exception: ${entry.issue}`);
    if (known.has(entry.diagnostic)) throw new Error('Duplicate exception diagnostic');
    known.set(entry.diagnostic, entry);
  }
  const unexpected = diagnostics.filter(value => !known.has(value));
  const accepted = diagnostics.flatMap(value => {
    const entry = known.get(value);
    return entry ? [entry] : [];
  });
  return { ok: unexpected.length === 0, unexpected, accepted, exceptions: expanded };
}

function main(args: readonly string[]): void {
  let baseline: string | undefined;
  let report: string | undefined;
  const logs: string[] = [];
  for (let index = 0; index < args.length; index++) {
    if (args[index] === '--baseline') baseline = args[++index];
    else if (args[index] === '--report') report = args[++index];
    else logs.push(args[index]);
  }
  if (!baseline || !report || !logs.length) throw new Error('Usage: bazel-diagnostics.mts --baseline FILE --report DIR LOG...');
  mkdirSync(report, { recursive: true });
  const errors: string[] = [];
  let result: DiagnosticEvaluation = { ok: false, unexpected: [], accepted: [], exceptions: [] };
  const contents: string[] = [];
  for (const path of logs) {
    try {
      const log = readFileSync(path, 'utf8');
      if (!/INFO: Build completed successfully,/.test(log)) errors.push(`Missing successful completion in ${path}`);
      contents.push(log);
    } catch (error) {
      errors.push(errorMessage(error));
    }
  }
  try {
    result = evaluate(collectDiagnostics(contents.join('\n')), JSON.parse(readFileSync(baseline, 'utf8')));
  } catch (error) {
    errors.push(errorMessage(error));
  }
  result.ok &&= errors.length === 0;
  const escape = (value: unknown): string => String(value).replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;');
  const debts = new Map<string, DiagnosticException & { count: number }>();
  for (const entry of result.exceptions) {
    const key = JSON.stringify([entry.owner, entry.issue, entry.reason, entry.nextAction, entry.acceptance, entry.expires]);
    const debt = debts.get(key) ?? { ...entry, count: 0 };
    debt.count++;
    debts.set(key, debt);
  }
  const summary = [
    '## Bazel diagnostic accountability',
    '',
    `**${result.ok ? 'PASS' : 'FAIL'}**: ${result.unexpected.length} new diagnostics; ${result.accepted.length} observed tracked exceptions.`,
    '',
    ...errors.map(value => `- ${escape(value)}`),
    ...result.unexpected.map(value => `<pre>${escape(value)}</pre>`),
    '',
    '### Tracked debt (including exceptions not emitted by this cache state)',
    '',
    ...[...debts.values()].map(entry => `- ${entry.count} exact exception${entry.count === 1 ? '' : 's'}: [${escape(entry.owner)}](${entry.issue}), expires ${entry.expires}: ${escape(entry.reason)} Next: ${escape(entry.nextAction)} Acceptance: ${escape(entry.acceptance)}`),
    '',
    'Fix new diagnostics. Any unavoidable exception requires independent review, an exact diagnostic, an owner, an issue, a reason, a next action, acceptance criteria and an expiry. See docs/ci-diagnostics.md.',
    '',
  ].join('\n');
  writeFileSync(resolve(report, 'summary.md'), summary);
  writeFileSync(resolve(report, 'diagnostics.json'), `${JSON.stringify({ ...result, errors }, null, 2)}\n`);
  if (process.env.GITHUB_STEP_SUMMARY) appendFileSync(process.env.GITHUB_STEP_SUMMARY, summary);
  console.log(summary);
  if (!result.ok) {
    console.error('::error::Bazel diagnostics require action; see the job summary and diagnostics artifact.');
    process.exitCode = 1;
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try { main(process.argv.slice(2)); }
  catch (error) { console.error(errorMessage(error)); process.exitCode = 1; }
}
