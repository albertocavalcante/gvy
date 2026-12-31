// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { isUtf8 } from 'node:buffer';
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { closeSync, constants, fstatSync, ftruncateSync, lstatSync, openSync, readdirSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { isDeepStrictEqual } from 'node:util';
import { evaluateEvidence, type BazelEvidenceEvaluation } from './check-bazel-evidence.mts';
import { MAX_BEP_BYTES, MAX_PROFILE_BYTES, PUBLIC_CONTRACT, projectBep, validatePublicProfile, type BazelEvidenceContext } from './public-bazel-evidence.mts';
import { readEvidenceBytes, readEvidenceText } from './read-evidence.mts';

export interface PublicInvocationStatus {
  commandExitCode: number;
  captureExitCode: number;
  commandSignal?: string | null;
}

export interface PublicSummary extends BazelEvidenceEvaluation {
  producer: string;
  remoteTelemetry: 'disabled-by-owner';
  worktreeDirty: boolean | null;
  commandSignal: string | null;
  publicEvidenceContract: typeof PUBLIC_CONTRACT;
}

export interface ExpectedPublicContext {
  headSha?: string;
  testedSha?: string;
  runId?: string;
  runAttempt?: string | number;
}

export interface PublicAuditReport {
  schemaVersion: 1;
  contract: typeof PUBLIC_CONTRACT;
  ok: boolean;
  errors: string[];
  invocations: number;
}

type PublicFileName = 'context.json' | 'bep.json' | 'profile.json' | 'summary.json';
type JsonObject = Record<string, unknown>;

const files: readonly PublicFileName[] = ['context.json', 'bep.json', 'profile.json', 'summary.json'];
const sha256 = (bytes: Buffer): string => createHash('sha256').update(bytes).digest('hex');
const canonicalJson = (value: unknown): string => `${JSON.stringify(value, null, 2)}\n`;
const isObject = (value: unknown): value is JsonObject => value !== null && typeof value === 'object' && !Array.isArray(value);

export function publicSummary(
  bep: string,
  context: unknown,
  status: PublicInvocationStatus,
  producer: string,
  dirty: boolean | null,
): PublicSummary {
  return {
    ...evaluateEvidence(bep, context, status.commandExitCode, status.captureExitCode),
    producer, remoteTelemetry: 'disabled-by-owner', worktreeDirty: dirty,
    commandSignal: status.commandSignal ?? null, publicEvidenceContract: PUBLIC_CONTRACT,
  };
}

export function writePublicManifest(dir: string, context: BazelEvidenceContext): void {
  const descriptions: Record<string, { bytes: number; sha256: string }> = {};
  for (const name of files) {
    const bytes = readEvidenceBytes(join(dir, name), name === 'bep.json' ? MAX_BEP_BYTES : name === 'profile.json' ? MAX_PROFILE_BYTES : 4 * 1024 * 1024);
    descriptions[name] = { bytes: bytes.length, sha256: sha256(bytes) };
  }
  writeFileSync(join(dir, 'public-evidence.json'), canonicalJson({ schemaVersion: 1, contract: PUBLIC_CONTRACT, context, files: descriptions }), { flag: 'wx', mode: 0o600 });
}

function validateContext(context: unknown, expected: ExpectedPublicContext): asserts context is BazelEvidenceContext {
  const checked = evaluateEvidence('', context, 0).context;
  if (!checked || !isDeepStrictEqual(checked, context)) throw new Error('Invalid public invocation context');
  if (!/^[1-9][0-9]*$/.test(checked.runId) && checked.runId !== `local-${checked.invocationId}`) throw new Error('Invalid public run identifier');
  for (const key of ['headSha', 'testedSha', 'runId', 'runAttempt'] as const) {
    if (expected[key] !== undefined && String(checked[key]) !== String(expected[key])) throw new Error('Stale public invocation context');
  }
}

/** Verify the projection contract, not just the presence of a marker. */
export function auditPublicRoot(
  root: string,
  expected: ExpectedPublicContext = {},
  readBytes: (path: string, limit: number) => Buffer = readEvidenceBytes,
): PublicAuditReport {
  const result: PublicAuditReport = { schemaVersion: 1, contract: PUBLIC_CONTRACT, ok: false, errors: [], invocations: 0 };
  const text = (bytes: Buffer): string => {
    if (!isUtf8(bytes)) throw new Error('Invalid public UTF-8');
    return bytes.toString('utf8');
  };
  const parseJson = (bytes: Buffer): unknown => {
    try {
      const serialized = text(bytes);
      const value: unknown = JSON.parse(serialized);
      // Parsed objects lose shadowed duplicate keys and noncanonical escapes.
      // Certify the producer's exact public bytes, not only its last values.
      if (canonicalJson(value) !== serialized) throw new Error('Noncanonical public JSON');
      return value;
    } catch { throw new Error('Invalid public JSON'); }
  };
  const json = (path: string): unknown => parseJson(readBytes(path, 4 * 1024 * 1024));
  try {
    if (lstatSync(root).isSymbolicLink() || !lstatSync(root).isDirectory()) throw new Error('Public root must be a real directory');
    const entries = readdirSync(root, { withFileTypes: true });
    if (entries.length > 101) throw new Error('Public invocation count exceeds limit');
    for (const entry of entries) {
      if (entry.name === 'public-audit.json') {
        if (!entry.isFile() || entry.isSymbolicLink()) throw new Error('Unsafe public audit marker');
        const marker = json(join(root, entry.name));
        const allowedErrors = ['Public evidence audit failed', 'Public evidence audit rejected unknown, stale, malformed, oversized or unprojected evidence'];
        if (!isObject(marker)
          || !isDeepStrictEqual(Object.keys(marker).sort(), ['contract', 'errors', 'invocations', 'ok', 'schemaVersion'])
          || marker.schemaVersion !== 1
          || marker.contract !== PUBLIC_CONTRACT
          || typeof marker.ok !== 'boolean'
          || typeof marker.invocations !== 'number'
          || !Number.isInteger(marker.invocations)
          || marker.invocations < 0
          || marker.invocations > 100
          || !Array.isArray(marker.errors)
          || marker.errors.some(error => typeof error !== 'string' || !allowedErrors.includes(error))) {
          throw new Error('Invalid public audit marker');
        }
        continue;
      }
      if (!entry.isDirectory() || entry.isSymbolicLink()) throw new Error('Unknown public-root entry');
      const dir = join(root, entry.name);
      const names = readdirSync(dir, { withFileTypes: true });
      if (names.length !== 5 || names.some(item => !item.isFile() || item.isSymbolicLink() || ![...files, 'public-evidence.json'].includes(item.name))) {
        throw new Error('Unknown or unsafe public invocation file');
      }
      // Parse, validate and hash each exact bounded buffer. Reopening paths for
      // hashes could bind a later, unprojected replacement to an earlier check.
      const contents = Object.fromEntries(
        files.map(name => [name, readBytes(join(dir, name), name === 'bep.json' ? MAX_BEP_BYTES : name === 'profile.json' ? MAX_PROFILE_BYTES : 4 * 1024 * 1024)]),
      ) as Record<PublicFileName, Buffer>;
      const context = parseJson(contents['context.json']);
      validateContext(context, expected);
      const summary = parseJson(contents['summary.json']);
      if (!isObject(summary)) throw new Error('Invalid public summary');
      const producer = typeof summary.producer === 'string' ? summary.producer : '';
      if (!/^[a-z0-9][a-z0-9-]{0,79}$/.test(producer) || entry.name !== `${producer}-${context.command}-${context.invocationId}`) {
        throw new Error('Invalid public invocation directory');
      }
      const bep = text(contents['bep.json']);
      if (projectBep(bep, context, { publicInput: true }) !== bep) throw new Error('Unprojected public BEP fields');
      const profile = contents['profile.json'];
      validatePublicProfile(profile);
      const worktreeDirty = summary.worktreeDirty;
      const commandSignal = summary.commandSignal;
      if ((worktreeDirty !== null && typeof worktreeDirty !== 'boolean')
        || (commandSignal !== null && (typeof commandSignal !== 'string' || !['SIGINT', 'SIGTERM', 'SIGKILL', 'SIGHUP', 'SIGQUIT', 'SIGABRT'].includes(commandSignal)))) {
        throw new Error('Invalid public invocation status');
      }
      const commandExitCode = summary.commandExitCode;
      const captureExitCode = summary.captureExitCode;
      if (typeof commandExitCode !== 'number' || !Number.isInteger(commandExitCode) || commandExitCode < 0 || commandExitCode > 255
        || typeof captureExitCode !== 'number' || !Number.isInteger(captureExitCode) || captureExitCode < 0 || captureExitCode > 255) {
        throw new Error('Invalid public exit status');
      }
      const recomputed = publicSummary(bep, context, { commandExitCode, captureExitCode, commandSignal }, producer, worktreeDirty);
      if (!isDeepStrictEqual(recomputed, summary)) throw new Error('Unprojected or inconsistent public summary');
      const manifest = json(join(dir, 'public-evidence.json'));
      const descriptions: Record<string, { bytes: number; sha256: string }> = {};
      for (const name of files) {
        const bytes = contents[name];
        descriptions[name] = { bytes: bytes.length, sha256: sha256(bytes) };
      }
      if (!isDeepStrictEqual(manifest, { schemaVersion: 1, contract: PUBLIC_CONTRACT, context, files: descriptions })) {
        throw new Error('Missing or inconsistent public evidence manifest');
      }
      result.invocations++;
    }
    if (result.invocations === 0) throw new Error('No projected public invocations');
    result.ok = true;
  } catch { result.errors.push('Public evidence audit rejected unknown, stale, malformed, oversized or unprojected evidence'); }
  return result;
}

function expectedContext(): ExpectedPublicContext {
  if (process.env.GITHUB_ACTIONS === 'true') {
    if (!process.env.GITHUB_EVENT_PATH || !process.env.GITHUB_SHA || !process.env.GITHUB_RUN_ID || !process.env.GITHUB_RUN_ATTEMPT) {
      throw new Error('Missing audit workflow context');
    }
    let event: { pull_request?: { head?: { sha?: string } } };
    try { event = JSON.parse(readEvidenceText(process.env.GITHUB_EVENT_PATH, 4 * 1024 * 1024)) as { pull_request?: { head?: { sha?: string } } }; }
    catch { throw new Error('Invalid audit workflow context'); }
    return { headSha: event.pull_request?.head?.sha ?? process.env.GITHUB_SHA, testedSha: process.env.GITHUB_SHA, runId: process.env.GITHUB_RUN_ID, runAttempt: process.env.GITHUB_RUN_ATTEMPT };
  }
  const git = spawnSync('git', ['rev-parse', 'HEAD'], { encoding: 'utf8' });
  if (git.status !== 0) throw new Error('Cannot determine local audit revision');
  return { headSha: git.stdout.trim(), testedSha: git.stdout.trim() };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  let report: PublicAuditReport = { schemaVersion: 1, contract: PUBLIC_CONTRACT, ok: false, errors: ['Public evidence audit failed'], invocations: 0 };
  const root = process.argv.length === 4 && process.argv[2] === '--report-root' ? resolve(process.argv[3]) : null;
  try {
    if (!root) throw new Error('Missing public report root');
    report = auditPublicRoot(root, expectedContext());
    if (!Number.isInteger(constants.O_NOFOLLOW) || constants.O_NOFOLLOW === 0) throw new Error('No-follow audit publication is unavailable');
    // Never follow a pre-existing audit marker symlink when replacing it.
    const fd = openSync(join(root, 'public-audit.json'), constants.O_WRONLY | constants.O_CREAT | constants.O_NOFOLLOW | constants.O_NONBLOCK, 0o600);
    try {
      if (!fstatSync(fd).isFile()) throw new Error('Invalid audit marker');
      // Descriptor-based write avoids a second path lookup; no raw input text.
      ftruncateSync(fd, 0);
      writeFileSync(fd, canonicalJson(report));
    } finally { closeSync(fd); }
  } catch { report.ok = false; }
  console.log(`Public Bazel evidence audit: ${report.ok ? 'passed' : 'failed'}`);
  process.exitCode = report.ok ? 0 : 1;
}
