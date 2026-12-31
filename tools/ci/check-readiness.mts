// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { appendFileSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const APPLICABILITY_FIELDS = [
  'run_main_ci',
  'run_maven_ci',
  'run_launcher_ci',
  'run_server_e2e_ci',
  'run_bazel_ci',
  'run_zed_ci',
  'run_jetbrains_ci',
] as const;

export type ApplicabilityField = (typeof APPLICABILITY_FIELDS)[number];

export interface NeedsJob {
  result?: unknown;
  outputs?: Record<string, unknown>;
}

export interface ReadinessGraphReport {
  schemaVersion: 1;
  ok: boolean;
  applicability?: Partial<Record<ApplicabilityField, unknown>>;
  jobs?: Record<string, NeedsJob | undefined>;
  errors: string[];
}

export interface ReadinessContext {
  headSha?: string;
  testedSha?: string;
  runId?: string;
  runAttempt?: string;
}

export interface CombinedReadinessReport extends ReadinessGraphReport {
  graphOk: boolean;
  context: ReadinessContext;
  runnerDiagnostics: unknown;
}

const errorMessage = (error: unknown): string => (error instanceof Error ? error.message : String(error));
const record = (value: unknown): value is Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value);

function timestampKey(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  const parts = value.match(/^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?Z$/);
  const parsed = new Date(value);
  if (!parts || !Number.isFinite(parsed.getTime()) || parsed.toISOString().slice(0, 19) !== parts[1]) return null;
  // Fixed-width UTC fractions compare without losing sub-millisecond precision.
  return `${parts[1]}.${(parts[2] ?? '').padEnd(9, '0')}`;
}

/** Evaluate the current workflow's needs graph, never an earlier run's status. */
export function evaluateReadiness(needs: unknown): ReadinessGraphReport {
  const errors: string[] = [];
  const jobs: Record<string, NeedsJob | undefined> = record(needs) ? (needs as Record<string, NeedsJob | undefined>) : {};
  const paths = jobs['check-paths'];
  if (paths?.result !== 'success') errors.push('Applicability check did not succeed.');
  const applicability: Partial<Record<ApplicabilityField, unknown>> = {};
  for (const field of APPLICABILITY_FIELDS) {
    const value = paths?.outputs?.[field];
    if (value !== 'true' && value !== 'false') errors.push(`Missing or invalid applicability: ${field}.`);
    applicability[field] = value;
  }
  if (paths?.outputs?.provisioning_triggered === 'true') {
    errors.push('Runner provisioning is pending; rerun this revision after the runner is available.');
  }
  const requirements: Record<string, unknown> = {
    license: 'true',
    lint: applicability.run_main_ci,
    build: applicability.run_main_ci,
    'no-batch-launch': applicability.run_maven_ci,
    'maven-release-lines': applicability.run_maven_ci,
    launcher: applicability.run_launcher_ci,
    'e2e-test': applicability.run_server_e2e_ci,
    'smoke-test': applicability.run_server_e2e_ci,
    bazel: applicability.run_bazel_ci,
    zed: applicability.run_zed_ci,
    jetbrains: applicability.run_jetbrains_ci,
  };
  for (const [name, applies] of Object.entries(requirements)) {
    const expected = applies === 'false' ? 'skipped' : 'success';
    const actual = jobs[name]?.result;
    if (actual !== expected) errors.push(`${name}: expected ${expected}, received ${String(actual ?? 'missing')}.`);
  }
  return { schemaVersion: 1, ok: errors.length === 0, applicability, jobs, errors };
}

export function combineReadiness(
  graph: ReadinessGraphReport,
  runner: unknown,
  context: ReadinessContext,
): CombinedReadinessReport {
  const report: CombinedReadinessReport = {
    ...graph,
    errors: [...graph.errors],
    graphOk: graph.ok,
    context,
    runnerDiagnostics: runner ?? null,
  };
  const runnerRecord = record(runner) ? runner : null;
  if (runnerRecord?.schemaVersion !== 1 || runnerRecord?.ok !== true || runnerRecord?.observationComplete !== true) {
    report.errors.push('Actions diagnostic observation failed or is missing/incomplete.');
  }
  const runnerContext = record(runnerRecord?.context) ? runnerRecord.context : null;
  for (const field of ['headSha', 'testedSha', 'runId', 'runAttempt'] as const) {
    if (!context[field] || String(runnerContext?.[field]) !== String(context[field])) {
      report.errors.push(`Actions diagnostic ${field} does not match this workflow.`);
    }
  }
  // Selective reruns relabel reused successes with new attempt IDs but can drop
  // their annotations. A fresh execution of this ancestor reruns its dependents.
  const jobs = Array.isArray(runnerRecord?.jobs) ? runnerRecord.jobs.filter(record) : [];
  const anchors = jobs.filter(job => job.name === 'check-paths');
  const anchor = anchors[0];
  const attemptStart = timestampKey(runnerRecord?.attemptStartedAt);
  const freshObserved = (job: Record<string, unknown>): boolean => {
    const executionStart = timestampKey(job.startedAt);
    return job.annotationsObserved === true && job.headSha === context.headSha &&
      attemptStart !== null && executionStart !== null && executionStart >= attemptStart;
  };
  if (anchors.length !== 1 || anchor?.status !== 'completed' || anchor.conclusion !== 'success' ||
      !freshObserved(anchor)) {
    report.errors.push('A fresh successful observed check-paths execution is required for this attempt; rerun all CI jobs.');
  }
  // License compliance is independent of check-paths. A successful needs result
  // alone may be reused from an earlier attempt or absent from this receipt.
  const licenseJobs = jobs.filter(job => job.name === 'License compliance');
  const licenseJob = licenseJobs[0];
  if (licenseJobs.length !== 1 || licenseJob?.status !== 'completed' ||
      licenseJob.conclusion !== 'success' || graph.jobs?.license?.result !== licenseJob.conclusion ||
      !freshObserved(licenseJob)) {
    report.errors.push('A fresh successful observed License compliance execution matching needs is required for this attempt; rerun all CI jobs.');
  }
  // Independent advisory jobs are not descendants of check-paths. Their reused
  // completed records can lose annotations too, so the ancestor alone is insufficient.
  const completed = jobs.filter(job => job.name !== 'Validation Check' && job.status === 'completed' && job.conclusion !== 'skipped');
  if (completed.some(job => !freshObserved(job))) {
    report.errors.push('A completed job has reused or unobserved execution evidence; rerun all CI jobs.');
  }
  report.ok = report.errors.length === 0;
  return report;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  let report: ReadinessGraphReport;
  try {
    report = evaluateReadiness(JSON.parse(process.env.NEEDS_JSON ?? 'null'));
  } catch (error) {
    report = { schemaVersion: 1, ok: false, errors: [`Invalid needs JSON: ${errorMessage(error)}`] };
  }
  const context: ReadinessContext = {
    headSha: process.env.SOURCE_HEAD_SHA,
    testedSha: process.env.GITHUB_SHA,
    runId: process.env.GITHUB_RUN_ID,
    runAttempt: process.env.GITHUB_RUN_ATTEMPT,
  };
  let runner: unknown;
  const runnerPath = process.argv[3];
  try {
    if (!runnerPath) throw new Error('Missing Actions diagnostic receipt path');
    runner = JSON.parse(readFileSync(runnerPath, 'utf8'));
  } catch (error) {
    report.errors.push(`Cannot read Actions diagnostic receipt: ${errorMessage(error)}`);
  }
  const combined = combineReadiness(report, runner, context);
  const output = process.argv[2];
  if (!output) throw new Error('Usage: NEEDS_JSON=... node check-readiness.mts REPORT.json RUNNER_REPORT.json');
  mkdirSync(dirname(output), { recursive: true });
  writeFileSync(output, `${JSON.stringify(combined, null, 2)}\n`);
  const summary = `## Required CI readiness: ${combined.ok ? 'passed' : 'failed'}\n\n${
    combined.errors.length ? combined.errors.map((error) => `- ${error}`).join('\n') : 'All applicable producers succeeded; excluded producers were explicitly skipped; completed-job Actions diagnostics were accounted for.'
  }\n`;
  if (process.env.GITHUB_STEP_SUMMARY) appendFileSync(process.env.GITHUB_STEP_SUMMARY, summary);
  console.log(summary);
  process.exitCode = combined.ok ? 0 : 1;
}
