// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { statSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { readEvidenceText } from './read-evidence.mts';
import { PINNED_BAZEL_VERSION, type BazelEvidenceContext } from './public-bazel-evidence.mts';

export interface BazelTestSummaryEntry {
  label: string;
  status: string;
  runs: number;
  cachedRuns: number;
  durationMillis: number | null;
}

export interface BazelEvidenceEvaluation {
  schemaVersion: number;
  ok: boolean;
  complete: boolean;
  context: BazelEvidenceContext | null;
  errors: string[];
  commandExitCode: number;
  captureExitCode: number;
  bazelExitCode: number | null;
  eventCount: number;
  repeatedFetches: number;
  actions: {
    reported: number;
    succeeded: number;
    failed: number;
    byMnemonic: Record<string, number>;
  };
  targets: {
    succeeded: number;
    failed: number;
    skipped: number;
    aborted: number;
  };
  tests: {
    attempts: number;
    locallyCachedAttempts: number;
    remotelyCachedAttempts: number;
    summaries: BazelTestSummaryEntry[];
  };
  metrics: Record<string, unknown>;
  timing: {
    started: string | null;
    finished: string | null;
    elapsedMillis: number | null;
  };
}

type JsonObject = Record<string, unknown>;

const MAX_BEP_BYTES = 256 * 1024 * 1024;
const METADATA_FIELDS = { headSha: 'HEAD_SHA', testedSha: 'TESTED_SHA', runId: 'RUN_ID', runAttempt: 'RUN_ATTEMPT' } as const;

// Protobuf map/object member order is not part of an event ID's identity.
function canonical(value: unknown, depth = 0): unknown {
  if (depth > 16) throw new Error('Event ID nesting exceeds limit');
  if (Array.isArray(value)) return value.map(item => canonical(item, depth + 1));
  if (value && typeof value === 'object') {
    const record = value as JsonObject;
    return Object.fromEntries(Object.keys(record).sort().map(key => [key, canonical(record[key], depth + 1)]));
  }
  return value;
}

const eventKey = (id: unknown): string => JSON.stringify(canonical(id));
const isObject = (value: unknown): value is JsonObject => value !== null && typeof value === 'object' && !Array.isArray(value);
const durationMillis = (value: unknown): number | null =>
  typeof value === 'string' && /^\d+(?:\.\d{1,9})?s$/.test(value) ? Number(value.slice(0, -1)) * 1000 : null;

function validateContext(context: unknown): asserts context is BazelEvidenceContext {
  if (!isObject(context) || context.schemaVersion !== 1) throw new Error('Context requires schemaVersion 1');
  for (const field of ['headSha', 'testedSha'] as const) {
    const value = context[field];
    if (typeof value !== 'string' || !/^[a-f0-9]{40}$/.test(value)) throw new Error(`Context requires full ${field}`);
  }
  if (typeof context.runId !== 'string' || !/^[A-Za-z0-9_.:-]{1,200}$/.test(context.runId)) throw new Error('Context requires runId');
  if ((typeof context.runAttempt !== 'string' && typeof context.runAttempt !== 'number')
    || !/^[1-9][0-9]*$/.test(String(context.runAttempt))
    || !Number.isSafeInteger(Number(context.runAttempt))) {
    throw new Error('Context requires positive integer runAttempt');
  }
  if (typeof context.invocationId !== 'string' || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(context.invocationId)) {
    throw new Error('Context requires UUID invocationId');
  }
  if (context.command !== 'build' && context.command !== 'test') throw new Error('Context requires build or test command');
}

// Only selected metrics are retained. Raw BEP may contain credentials/paths in
// command-line, environment, stdout and log URI fields; summaries never copy them.
export function evaluateEvidence(text: string, context: unknown, exitCode: number, captureExitCode = 0): BazelEvidenceEvaluation {
  const result: BazelEvidenceEvaluation = {
    schemaVersion: 1, ok: false, complete: false, context: null, errors: [],
    commandExitCode: exitCode, captureExitCode, bazelExitCode: null, eventCount: 0, repeatedFetches: 0,
    actions: { reported: 0, succeeded: 0, failed: 0, byMnemonic: {} },
    targets: { succeeded: 0, failed: 0, skipped: 0, aborted: 0 },
    tests: { attempts: 0, locallyCachedAttempts: 0, remotelyCachedAttempts: 0, summaries: [] },
    metrics: {}, timing: { started: null, finished: null, elapsedMillis: null },
  };
  const fail = (message: string): void => { result.errors.push(message); };
  const contextRecord = isObject(context) ? context : null;
  try {
    validateContext(context);
    result.context = {
      schemaVersion: context.schemaVersion,
      headSha: context.headSha,
      testedSha: context.testedSha,
      runId: context.runId,
      runAttempt: context.runAttempt,
      invocationId: context.invocationId,
      command: context.command,
    };
  } catch (error) { fail(error instanceof Error ? error.message : String(error)); }
  if (!Number.isInteger(exitCode) || exitCode < 0 || exitCode > 255) fail('Invalid command exit code');
  if (!Number.isInteger(captureExitCode) || captureExitCode < 0 || captureExitCode > 255) fail('Invalid capture exit code');
  else if (captureExitCode !== 0) fail('Log capture failed');
  if (typeof text !== 'string' || !text.trim()) { fail('Missing or empty BEP'); return result; }
  if (Buffer.byteLength(text, 'utf8') > MAX_BEP_BYTES) { fail('BEP exceeds 256 MiB limit'); return result; }
  const seen = new Set<string>();
  const pending = new Set<string>();
  const testResults = new Map<string, { attempts: number; cached: number }>();
  const testSummaries = new Map<string, { runs: number; cached: number }>();
  const testIdentity = (id: unknown): string | null => {
    if (!isObject(id) || typeof id.label !== 'string' || !id.label.trim() ||
        (id.configuration !== undefined && (!isObject(id.configuration) || typeof id.configuration.id !== 'string' || !id.configuration.id))) return null;
    return eventKey({ label: id.label, configuration: id.configuration ?? null });
  };
  let started = 0;
  let finished = 0;
  let metadata = 0;
  let terminal = 0;
  let malformed = false;
  for (const line of text.split(/\r?\n/)) {
    if (!line.trim()) continue;
    if (terminal) { fail('Event after terminal lastMessage'); malformed = true; }
    let event: unknown;
    try { event = JSON.parse(line); } catch { fail(`Malformed BEP JSON at event ${result.eventCount + 1}`); malformed = true; break; }
    result.eventCount++;
    if (!isObject(event) || !isObject(event.id) || Object.keys(event.id).length !== 1) { fail('Invalid event ID'); malformed = true; continue; }
    let key: string;
    try { key = eventKey(event.id); } catch { fail('Invalid or deeply nested event ID'); malformed = true; continue; }
    if (seen.has(key)) {
      // Bazel emits one fetch event per download call keyed only by URL and downloader,
      // so shared URLs and allow_fail retries legitimately reuse a fetch event ID.
      if (Object.hasOwn(event.id, 'fetch')) result.repeatedFetches++;
      else { fail('Duplicate event ID'); malformed = true; }
    }
    seen.add(key);
    pending.delete(key);
    if (event.children !== undefined && !Array.isArray(event.children)) { fail('Invalid children list'); malformed = true; continue; }
    for (const child of (event.children as unknown[] | undefined) ?? []) {
      if (!isObject(child) || Object.keys(child).length !== 1) { fail('Invalid child event ID'); malformed = true; continue; }
      let childKey: string;
      try { childKey = eventKey(child); } catch { fail('Invalid or deeply nested child event ID'); malformed = true; continue; }
      if (!seen.has(childKey)) pending.add(childKey);
    }
    const payloadForId: Record<string, string> = {
      started: 'started', buildMetadata: 'buildMetadata', actionCompleted: 'action', targetCompleted: 'completed',
      testResult: 'testResult', testSummary: 'testSummary', buildFinished: 'finished', buildMetrics: 'buildMetrics',
    };
    const payload = payloadForId[Object.keys(event.id)[0]];
    if (payload && !isObject(event[payload]) && !isObject(event.aborted)) { fail('Missing tracked event payload'); malformed = true; }
    if (event.lastMessage === true) terminal++;
    if (isObject(event.started)) {
      started++;
      if (event.started.uuid !== contextRecord?.invocationId) fail('BEP invocation does not match context');
      if (event.started.command !== contextRecord?.command) fail('BEP command does not match context');
      if (event.started.buildToolVersion !== PINNED_BAZEL_VERSION) fail(`BEP tool version does not match pinned Bazel ${PINNED_BAZEL_VERSION}`);
      result.timing.started = typeof event.started.startTime === 'string' ? event.started.startTime : null;
    }
    if (isObject(event.buildMetadata)) {
      metadata++;
      const eventMetadata = isObject(event.buildMetadata.metadata) ? event.buildMetadata.metadata : null;
      for (const [field, name] of Object.entries(METADATA_FIELDS)) {
        if (eventMetadata?.[name] !== String(contextRecord?.[field])) fail(`BEP ${name} does not match context`);
      }
    }
    if (isObject(event.finished)) {
      finished++;
      const code = event.finished.exitCode;
      // Protobuf JSON may omit scalar zero. The exitCode message must exist.
      const rawCode = isObject(code) ? (code.code ?? 0) : null;
      result.bazelExitCode = typeof rawCode === 'number' ? rawCode : null;
      if (!Number.isInteger(result.bazelExitCode)) fail('Missing or invalid BEP terminal exit code');
      if (result.bazelExitCode !== exitCode) fail('BEP terminal exit code disagrees with command exit code');
      if (result.bazelExitCode !== 0) fail('Bazel invocation failed');
      result.timing.finished = typeof event.finished.finishTime === 'string' ? event.finished.finishTime : null;
    }
    if (isObject(event.action)) {
      result.actions.reported++;
      if (event.action.success === true) result.actions.succeeded++;
      else { result.actions.failed++; fail('Failed action'); }
      const mnemonic = typeof event.action.type === 'string' ? event.action.type : 'unknown';
      result.actions.byMnemonic = {
        ...result.actions.byMnemonic,
        [mnemonic]: (Object.hasOwn(result.actions.byMnemonic, mnemonic) ? result.actions.byMnemonic[mnemonic] : 0) + 1,
      };
    }
    if (isObject(event.completed)) {
      if (event.completed.success === true) result.targets.succeeded++;
      else { result.targets.failed++; fail('Failed target'); }
    }
    if (isObject(event.aborted)) {
      if (event.aborted.reason === 'SKIPPED') {
        result.targets.skipped++;
        fail('Skipped target requires reviewed disposition');
      } else { result.targets.aborted++; fail('Aborted build event'); }
    }
    if (isObject(event.testResult)) {
      const identity = testIdentity(event.id.testResult);
      if (identity === null) { fail('Invalid typed test result identity'); continue; }
      const observed = testResults.get(identity) ?? { attempts: 0, cached: 0 };
      observed.attempts++;
      const local = event.testResult.cachedLocally;
      const execInfo = isObject(event.testResult.executionInfo) ? event.testResult.executionInfo : null;
      const remote = execInfo?.cachedRemotely;
      if ([local, remote].some(value => value !== undefined && typeof value !== 'boolean')) fail('Invalid test cache evidence');
      if (local === true || remote === true) observed.cached++;
      testResults.set(identity, observed);
      result.tests.attempts++;
      if (event.testResult.cachedLocally) result.tests.locallyCachedAttempts++;
      if (execInfo?.cachedRemotely) result.tests.remotelyCachedAttempts++;
      if (event.testResult.status !== 'PASSED') fail('Non-passing test attempt');
      const testResultId = isObject(event.id.testResult) ? event.id.testResult : null;
      if (typeof testResultId?.attempt === 'number' && testResultId.attempt > 1) fail('Retried test attempt');
    }
    if (isObject(event.testSummary)) {
      const summary = event.testSummary;
      const identity = testIdentity(event.id.testSummary);
      if (identity === null) { fail('Invalid typed test summary identity'); continue; }
      const runs = summary.totalRunCount;
      const cached = summary.totalNumCached ?? 0;
      if (typeof runs !== 'number' || !Number.isSafeInteger(runs) || runs < 1
        || typeof cached !== 'number' || !Number.isSafeInteger(cached) || cached < 0 || cached > runs) {
        fail('Invalid or empty test execution counts');
      } else {
        testSummaries.set(identity, { runs, cached });
      }
      const testSummaryId = isObject(event.id.testSummary) ? event.id.testSummary : null;
      result.tests.summaries.push({
        label: typeof testSummaryId?.label === 'string' ? testSummaryId.label : 'unknown',
        status: typeof summary.overallStatus === 'string' ? summary.overallStatus : 'NO_STATUS',
        runs: typeof runs === 'number' ? runs : 0,
        cachedRuns: typeof summary.totalNumCached === 'number' ? summary.totalNumCached : 0,
        durationMillis: durationMillis(summary.totalRunDuration),
      });
      if (summary.overallStatus !== 'PASSED') fail('Non-passing test summary');
      if (typeof summary.attemptCount === 'number' && summary.attemptCount > 1) fail('Retried test summary');
    }
    if (isObject(event.buildMetrics)) {
      const metrics = event.buildMetrics;
      // These protocol fields contain counts and timing, not command/env data.
      for (const field of ['actionSummary', 'timingMetrics', 'memoryMetrics', 'targetMetrics'] as const) {
        if (metrics[field]) result.metrics[field] = metrics[field];
      }
    }
  }
  if (started !== 1) fail('Expected one build started event');
  if (finished !== 1) fail('Expected one build finished event');
  if (metadata !== 1) fail('Expected one build metadata event');
  if (terminal !== 1) fail('Missing final lastMessage');
  if (pending.size) fail(`${pending.size} announced events missing`);
  // Bazel 9 emits TestResult witnesses for both executed and cached shard attempts.
  // A complete graph containing only a PASSED summary does not prove execution.
  for (const [identity, summary] of testSummaries) {
    const observed = testResults.get(identity);
    if (!observed || observed.attempts !== summary.runs || observed.cached !== summary.cached) fail('Test summary lacks matching execution/cache evidence');
  }
  for (const identity of testResults.keys()) {
    if (!testSummaries.has(identity)) fail('Test execution lacks a matching summary');
  }
  result.complete = !malformed && started === 1 && finished === 1 && terminal === 1 && pending.size === 0;
  if (contextRecord?.command === 'test' && result.bazelExitCode === 0 && !result.tests.summaries.length) fail('Successful test invocation has no test summaries');
  if (result.timing.started && result.timing.finished) {
    const elapsed = Date.parse(result.timing.finished) - Date.parse(result.timing.started);
    if (Number.isFinite(elapsed) && elapsed >= 0) result.timing.elapsedMillis = elapsed;
    else fail('Invalid invocation timestamps');
  }
  result.errors = [...new Set(result.errors)];
  result.ok = result.complete && result.errors.length === 0;
  return result;
}

function main(args: string[]): void {
  const options: Record<string, string> = {};
  const allowed = new Set(['--bep', '--context', '--exit-code', '--capture-exit-code', '--profile', '--output']);
  for (let index = 0; index < args.length; index += 2) {
    const name = args[index];
    const value = args[index + 1];
    if (!allowed.has(name) || Object.hasOwn(options, name) || !value || value.startsWith('--')) throw new Error('Unknown, duplicate or missing option');
    options[name] = value;
  }
  for (const name of ['--bep', '--context', '--exit-code', '--output']) if (!options[name]) throw new Error(`Missing ${name}`);
  if (![options['--exit-code'], options['--capture-exit-code'] ?? '0'].every(value => /^(?:0|[1-9][0-9]{0,2})$/.test(value) && Number(value) <= 255)) {
    throw new Error('Invalid exit code option');
  }
  let text = '';
  let context: unknown;
  const inputErrors: string[] = [];
  try {
    text = readEvidenceText(options['--bep'], MAX_BEP_BYTES);
  } catch { inputErrors.push('Cannot read BEP or BEP exceeds 256 MiB limit'); }
  try { context = JSON.parse(readEvidenceText(options['--context'], 4 * 1024 * 1024)); } catch { inputErrors.push('Cannot read context JSON'); }
  if (options['--profile']) {
    try {
      const info = statSync(options['--profile']);
      if (!info.isFile() || info.size === 0) throw new Error('Empty profile');
    } catch { inputErrors.push('Missing or empty trace profile'); }
  }
  const result = evaluateEvidence(text, context, Number(options['--exit-code']), Number(options['--capture-exit-code'] ?? '0'));
  result.errors.push(...inputErrors);
  result.ok &&= inputErrors.length === 0;
  writeFileSync(options['--output'], `${JSON.stringify(result, null, 2)}\n`);
  console.log(`Bazel evidence: ${result.ok ? 'passed' : 'failed'} (${result.errors.length} errors; ${result.eventCount} events)`);
  process.exitCode = result.ok ? 0 : 1;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try { main(process.argv.slice(2)); } catch (error) { console.error(error instanceof Error ? error.message : String(error)); process.exitCode = 1; }
}
