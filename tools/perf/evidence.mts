// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { createHash } from 'node:crypto';
import { constants } from 'node:fs';
import type { Stats } from 'node:fs';
import fs from 'node:fs/promises';
import { join } from 'node:path';

export interface EvidenceManifest {
  schemaVersion: 1;
  source: { commit: string; dirty: boolean };
  artifact: { sha256: string };
  workload: {
    id: 'startup' | 'navigation' | 'editing' | 'formatting' | 'workspace-scale' | 'project-churn' | 'soak';
    version: number;
    corpusSha256: string;
    scenarioSha256: string;
  };
  runtime: {
    os: 'macos' | 'linux' | 'windows';
    arch: 'arm64' | 'x64';
    vendor: 'oracle' | 'openjdk' | 'graalvm' | 'other';
    majorVersion: number;
    heapBytes: number;
    gc: 'g1' | 'serial' | 'parallel' | 'zgc' | 'shenandoah' | 'other';
  };
  cacheState: 'cold' | 'warm' | 'unknown';
  instrumentation: 'none' | 'jfr' | 'async-profiler' | 'other';
  launch: { redactions: true; reproducible: boolean };
}

export interface EvidenceOutcome {
  sequence: number;
  operation:
    | 'initialize' | 'first-answer' | 'completion' | 'hover' | 'definition' | 'references'
    | 'rename' | 'symbols' | 'semantic-tokens' | 'diagnostics' | 'formatting' | 'edit'
    | 'open' | 'close' | 'workspace' | 'other';
  documentVersion?: number;
  plannedNs: number | null;
  sendNs: number;
  finishNs: number;
  status: 'success' | 'failed' | 'timeout' | 'cancelled' | 'coalesced';
  correctness: 'pass' | 'fail' | 'not-evaluated';
  failureCategory?: 'protocol' | 'timeout' | 'process' | 'assertion' | 'other';
  supersededBy?: number;
}

export interface EvidenceSummary {
  completed: true;
  expectedOutcomes: number;
}

export interface EvidenceRun {
  manifest: EvidenceManifest;
  outcomes: EvidenceOutcome[];
  summary: EvidenceSummary;
}

const MAX_BYTES = 4 * 1024 * 1024;
const MAX_OUTCOMES = 10000;
function fail(): never { throw new Error('INVALID_EVIDENCE'); }
function object(value: unknown, keys: readonly string[], optional: readonly string[] = []): asserts value is Record<string, unknown> {
  if (!value || typeof value !== 'object' || Array.isArray(value)) fail();
  for (const key of Object.keys(value)) if (!keys.includes(key)) fail();
  for (const key of keys) if (!optional.includes(key) && !Object.hasOwn(value, key)) fail();
}
function digest(value: unknown): asserts value is string {
  if (typeof value !== 'string' || !/^[a-f0-9]{64}$/.test(value)) fail();
}
function number(value: unknown): asserts value is number {
  if (typeof value !== 'number' || !Number.isSafeInteger(value) || value < 0) fail();
}
function oneOf<T extends string>(value: unknown, values: readonly T[]): asserts value is T {
  if (typeof value !== 'string' || !values.includes(value as T)) fail();
}
function bool(value: unknown): asserts value is boolean {
  if (typeof value !== 'boolean') fail();
}

function validate(run: unknown): asserts run is EvidenceRun {
  object(run, ['manifest', 'outcomes', 'summary']);
  const m = run.manifest;
  object(m, ['schemaVersion', 'source', 'artifact', 'workload', 'runtime', 'cacheState', 'instrumentation', 'launch']);
  if (m.schemaVersion !== 1) fail();
  object(m.source, ['commit', 'dirty']);
  if (typeof m.source.commit !== 'string' || !/^[a-f0-9]{40}$/.test(m.source.commit)) fail();
  bool(m.source.dirty);
  object(m.artifact, ['sha256']); digest(m.artifact.sha256);
  object(m.workload, ['id', 'version', 'corpusSha256', 'scenarioSha256']);
  oneOf(m.workload.id, ['startup', 'navigation', 'editing', 'formatting', 'workspace-scale', 'project-churn', 'soak']);
  number(m.workload.version); digest(m.workload.corpusSha256); digest(m.workload.scenarioSha256);
  object(m.runtime, ['os', 'arch', 'vendor', 'majorVersion', 'heapBytes', 'gc']);
  oneOf(m.runtime.os, ['macos', 'linux', 'windows']); oneOf(m.runtime.arch, ['arm64', 'x64']);
  oneOf(m.runtime.vendor, ['oracle', 'openjdk', 'graalvm', 'other']);
  number(m.runtime.majorVersion); number(m.runtime.heapBytes);
  oneOf(m.runtime.gc, ['g1', 'serial', 'parallel', 'zgc', 'shenandoah', 'other']);
  oneOf(m.cacheState, ['cold', 'warm', 'unknown']); oneOf(m.instrumentation, ['none', 'jfr', 'async-profiler', 'other']);
  object(m.launch, ['redactions', 'reproducible']);
  if (m.launch.redactions !== true) fail(); bool(m.launch.reproducible);
  if (!Array.isArray(run.outcomes) || !run.outcomes.length || run.outcomes.length > MAX_OUTCOMES) fail();
  const sequences = new Map<number, Record<string, unknown>>();
  for (const o of run.outcomes) {
    object(o, ['sequence', 'operation', 'documentVersion', 'plannedNs', 'sendNs', 'finishNs', 'status', 'correctness', 'failureCategory', 'supersededBy'], ['documentVersion', 'failureCategory', 'supersededBy']);
    number(o.sequence); if (sequences.has(o.sequence)) fail(); sequences.set(o.sequence, o);
    oneOf(o.operation, ['initialize', 'first-answer', 'completion', 'hover', 'definition', 'references', 'rename', 'symbols', 'semantic-tokens', 'diagnostics', 'formatting', 'edit', 'open', 'close', 'workspace', 'other']);
    if (o.documentVersion !== undefined) number(o.documentVersion);
    if (o.plannedNs !== null) number(o.plannedNs);
    number(o.sendNs); number(o.finishNs); if (o.finishNs < o.sendNs) fail();
    oneOf(o.status, ['success', 'failed', 'timeout', 'cancelled', 'coalesced']);
    oneOf(o.correctness, ['pass', 'fail', 'not-evaluated']);
    if (o.failureCategory !== undefined) oneOf(o.failureCategory, ['protocol', 'timeout', 'process', 'assertion', 'other']);
    if (o.supersededBy !== undefined) number(o.supersededBy);
    if ((o.status === 'coalesced') !== (o.supersededBy !== undefined)) fail();
  }
  for (const o of run.outcomes as EvidenceOutcome[]) {
    if (o.status === 'coalesced' && (o.supersededBy === undefined || o.supersededBy <= o.sequence || !sequences.has(o.supersededBy))) fail();
  }
  object(run.summary, ['completed', 'expectedOutcomes']);
  if (run.summary.completed !== true) fail(); number(run.summary.expectedOutcomes);
  if (run.summary.expectedOutcomes !== run.outcomes.length) fail();
}
const hash = (data: Buffer): string => createHash('sha256').update(data).digest('hex');
const encode = (value: unknown): Buffer => Buffer.from(JSON.stringify(value) + '\n');
const bounded = (data: Buffer): Buffer => { if (data.length > MAX_BYTES) fail(); return data; };

/**
 * Persist a structurally valid, completed run in a new private directory.
 * Completion is not a correctness or performance certification. All strings are
 * closed enums or identity digests; producers must hash only public artifacts,
 * never secret values. The parent directory must be trusted against mutation.
 * Each file is bounded; the integrity marker is written last. A failed write
 * removes its owned directory. This is not crash-durable or an atomic snapshot.
 * Filesystem and validation errors intentionally expose only fixed error codes.
 */
export async function writeRun(directory: string, run: EvidenceRun): Promise<void> {
  let owned: Stats | undefined;
  try {
    validate(run);
    if (typeof directory !== 'string' || Buffer.byteLength(directory) > 1024) fail();
    const files: Record<string, Buffer> = {
      'manifest.json': bounded(encode(run.manifest)),
      'outcomes.jsonl': bounded(Buffer.from(run.outcomes.map(o => JSON.stringify(o)).join('\n') + '\n')),
      'summary.json': bounded(encode(run.summary)),
    };
    const marker = encode(Object.fromEntries(Object.entries(files).map(([name, data]) => [name, hash(data)])));
    await fs.mkdir(directory, { mode: 0o700 }); owned = await fs.lstat(directory);
    for (const [name, data] of Object.entries(files)) await fs.writeFile(join(directory, name), data, { flag: 'wx', mode: 0o600 });
    await fs.writeFile(join(directory, 'complete.json'), marker, { flag: 'wx', mode: 0o600 });
  } catch {
    if (owned) {
      const current = await fs.lstat(directory).catch(() => null);
      if (current?.isDirectory() && current.dev === owned.dev && current.ino === owned.ino) {
        await fs.rm(directory, { recursive: true, force: true }).catch(() => {});
      }
    }
    throw new Error('EVIDENCE_WRITE_FAILED');
  }
}

async function readBounded(path: string): Promise<Buffer> {
  const file = await fs.open(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    if (!(await file.stat()).isFile()) fail();
    const data = Buffer.alloc(MAX_BYTES + 1); let length = 0;
    while (length < data.length) {
      const result = await file.read(data, length, data.length - length, null);
      if (!result.bytesRead) break; length += result.bytesRead;
    }
    return bounded(data.subarray(0, length));
  } finally { await file.close(); }
}

/** Read a complete integrity-checked run from a trusted parent; no validity claim is made. */
export async function readRun(directory: string): Promise<EvidenceRun> {
  try {
    if (typeof directory !== 'string' || Buffer.byteLength(directory) > 1024 || !(await fs.lstat(directory)).isDirectory()) fail();
    const marker: unknown = JSON.parse((await readBounded(join(directory, 'complete.json'))).toString('utf8'));
    const names = ['manifest.json', 'outcomes.jsonl', 'summary.json'] as const;
    object(marker, names);
    const files: Record<string, Buffer> = {};
    for (const name of names) {
      digest(marker[name]); files[name] = await readBounded(join(directory, name));
      if (hash(files[name]) !== marker[name]) fail();
    }
    const lines = files['outcomes.jsonl'].toString();
    if (!lines.endsWith('\n')) fail();
    const run: unknown = {
      manifest: JSON.parse(files['manifest.json'].toString('utf8')),
      outcomes: lines.trimEnd().split('\n').map(line => JSON.parse(line) as unknown),
      summary: JSON.parse(files['summary.json'].toString('utf8')),
    };
    validate(run); return run;
  } catch { throw new Error('EVIDENCE_READ_FAILED'); }
}
