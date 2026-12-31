// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { spawn } from 'node:child_process';
import { closeSync, constants, lstatSync, openSync, opendirSync, writeFileSync } from 'node:fs';
import { isAbsolute, join } from 'node:path';
import { readEvidenceBytes } from './read-evidence.mts';
import { gradleMemoryObservationProfile } from './gradle-memory-options.mts';
import type { GradleMemoryIdentity } from './gradle-memory-options.mts';

export interface GcSample {
  vmUptimeSeconds: number;
  heapUsedKiB: number;
  heapCommittedKiB: number;
  metaspaceUsedKiB: number;
  metaspaceCommittedKiB: number;
  compressedClassUsedKiB: number | null;
  compressedClassCommittedKiB: number | null;
  youngGcCount: number;
  youngGcTimeSeconds: number;
  fullGcCount: number;
  fullGcTimeSeconds: number;
  concurrentGcCount: number | null;
  concurrentGcTimeSeconds: number | null;
  totalGcTimeSeconds: number;
}

export interface ClassSample {
  vmUptimeSeconds: number;
  loadedClasses: number;
  loadedClassBytesKiB: number | null;
  unloadedClasses: number;
  unloadedClassBytesKiB: number | null;
  classLoadTimeSeconds: number | null;
}

export interface DaemonProcessIdentity {
  pid: number;
  startTicks: number;
}

export interface ProcDaemonRecord {
  pid: number;
  stat: string | Buffer;
  status: string;
  cmdline: string | Buffer;
}

export interface IdentifyOwnedGradleDaemonOptions {
  ownerArgument: string;
  uid: number;
}

export type JstatToolResult =
  | { kind: 'ok'; stdout: Buffer | string }
  | {
      kind: 'stopped' | 'timeout' | 'output_limit' | 'stderr' | 'exit' | 'start_failed' | 'termination_timeout' | string;
      cause?: string;
      exitObserved?: boolean;
      closeObserved?: boolean;
      exitCode?: number | null;
      exitSignal?: NodeJS.Signals | null;
      termSent?: boolean;
      killSent?: boolean;
    };

export interface GradleMemoryProbeOptions {
  ownerArgument: string;
  identity: GradleMemoryIdentity;
  reportPath: string;
  profile?: string;
  intervalMs?: number;
  maxDurationMs?: number;
  discoveryTimeoutMs?: number;
  maxSamples?: number;
  maxReportBytes?: number;
  toolTimeoutMs?: number;
}

export interface GradleMemoryProbeOverrides {
  platform?: NodeJS.Platform | string;
  procRoot?: string;
  uid?: number;
  now?: () => number;
  sleep?: (ms: number, signal: AbortSignal) => Promise<void>;
  readBytes?: (path: string, maxBytes: number) => Buffer;
  runTool?: (args: string[], signal: AbortSignal) => Promise<JstatToolResult>;
  jstatPath?: string;
}

export interface GradleMemoryProbeLimits {
  intervalMs: number;
  maxDurationMs: number;
  discoveryTimeoutMs: number;
  maxSamples: number;
  maxReportBytes: number;
  toolTimeoutMs: number;
  maxProcEntries: number;
  maxProcScanBytes: number;
  maxToolOutputBytes: number;
}

export interface GradleMemoryProbeReport {
  schemaVersion: 1;
  kind: 'gradle-daemon-memory';
  identity: GradleMemoryIdentity;
  status: 'complete' | 'incomplete' | 'unsupported';
  complete: boolean;
  reasonCodes: string[];
  limits: GradleMemoryProbeLimits;
  discovery: {
    attempts: number;
    processEntriesScanned: number;
    unreadableProcessRecords: number;
    matchedDaemonCount: number | null;
    daemon: DaemonProcessIdentity | null;
    ambiguousDaemons?: {
      commandClass: string;
      identities: DaemonProcessIdentity[];
      truncated: boolean;
    };
  };
  startedAtEpochMs: number;
  endedAtEpochMs: number | null;
  durationMs: number | null;
  lastIdentityCheckElapsedMs: number | null;
  tools: {
    calls: number;
    failures: number;
    cancelled: number;
    lastFailure: Record<string, unknown> | null;
  };
  sampleColumns: string[];
  samples: (number | null)[][];
  sampledMax: Record<string, number | null>;
}

export interface GradleMemoryProbeHandle {
  stop(): Promise<GradleMemoryProbeReport>;
}

class ProbeError extends Error {
  readonly probeCode: string;

  constructor(code: string) {
    super(code);
    this.probeCode = code;
  }
}

const MAIN = 'org.gradle.launcher.daemon.bootstrap.GradleDaemon';
const MAX_PROC_ENTRIES = 4096;
const MAX_PROC_BYTES = 4 * 1024 * 1024;
const MAX_AMBIGUOUS_IDENTITIES = 16;
const MAX_TOOL_BYTES = 32 * 1024;
const GC_REQUIRED = ['Timestamp', 'S0C', 'S1C', 'S0U', 'S1U', 'EC', 'EU', 'OC', 'OU', 'MC', 'MU', 'YGC', 'YGCT', 'FGC', 'FGCT', 'GCT'] as const;
const GC_OPTIONAL = ['CCSC', 'CCSU', 'CGC', 'CGCT'] as const;
const GC_ALL: readonly string[] = [...GC_REQUIRED, ...GC_OPTIONAL];
const GC_METRICS = ['heapUsedKiB', 'heapCommittedKiB', 'metaspaceUsedKiB', 'metaspaceCommittedKiB', 'compressedClassUsedKiB', 'compressedClassCommittedKiB', 'youngGcCount', 'youngGcTimeSeconds', 'fullGcCount', 'fullGcTimeSeconds', 'concurrentGcCount', 'concurrentGcTimeSeconds', 'totalGcTimeSeconds'] as const;
const CLASS_METRICS = ['loadedClasses', 'loadedClassBytesKiB', 'unloadedClasses', 'unloadedClassBytesKiB', 'classLoadTimeSeconds'] as const;
export const sampleColumns = Object.freeze(['elapsedMs', 'gcVmUptimeSeconds', 'classVmUptimeSeconds', ...GC_METRICS, ...CLASS_METRICS] as const);
function fail(code: string): never { throw new ProbeError(code); }

function rows(output: unknown): { header: string[]; values: string[] } {
  const text = Buffer.isBuffer(output) ? output.toString('utf8') : output;
  if (typeof text !== 'string' || Buffer.byteLength(text) > MAX_TOOL_BYTES || !/^[\x09\x0a\x0d\x20-\x7e]*$/.test(text)) throw new Error('Invalid jstat output');
  const lines = text.trim().split(/\r?\n/).filter(line => line.trim());
  if (lines.length !== 2) throw new Error('Invalid jstat output');
  const [header, values] = lines.map(line => line.trim().split(/\s+/));
  if (header.length !== values.length || header.length > 24) throw new Error('Invalid jstat output');
  return { header, values };
}

function parseRequiredNumber(value: string | undefined, integer = false): number {
  if (typeof value !== 'string' || !(integer ? /^\d+$/ : /^\d+(?:\.\d+)?$/).test(value)) throw new Error('Invalid jstat output');
  const result = Number(value);
  if (!Number.isFinite(result) || result > Number.MAX_SAFE_INTEGER || (integer && !Number.isSafeInteger(result))) throw new Error('Invalid jstat output');
  return result;
}

function parseOptionalNumber(value: string | undefined, integer = false): number | null {
  if (value === undefined || value === '-') return null;
  return parseRequiredNumber(value, integer);
}

export function parseGcSample(output: unknown): GcSample {
  const { header, values } = rows(output);
  if (new Set(header).size !== header.length || GC_REQUIRED.some(name => !header.includes(name)) || header.some(name => !GC_ALL.includes(name))) throw new Error('Invalid jstat output');
  const readRequired = (name: string, integer = false): number => parseRequiredNumber(values[header.indexOf(name)], integer);
  const readOptional = (name: string, integer = false): number | null => {
    const idx = header.indexOf(name);
    return parseOptionalNumber(idx >= 0 ? values[idx] : undefined, integer);
  };
  const sum = (names: readonly string[]): number => {
    const result = names.reduce((value, name) => value + readRequired(name), 0);
    if (result > Number.MAX_SAFE_INTEGER) throw new Error('Invalid jstat output');
    return result;
  };
  return {
    vmUptimeSeconds: readRequired('Timestamp'),
    heapUsedKiB: sum(['S0U', 'S1U', 'EU', 'OU']),
    heapCommittedKiB: sum(['S0C', 'S1C', 'EC', 'OC']),
    metaspaceUsedKiB: readRequired('MU'),
    metaspaceCommittedKiB: readRequired('MC'),
    compressedClassUsedKiB: readOptional('CCSU'),
    compressedClassCommittedKiB: readOptional('CCSC'),
    youngGcCount: readRequired('YGC', true),
    youngGcTimeSeconds: readRequired('YGCT'),
    fullGcCount: readRequired('FGC', true),
    fullGcTimeSeconds: readRequired('FGCT'),
    concurrentGcCount: readOptional('CGC', true),
    concurrentGcTimeSeconds: readOptional('CGCT'),
    totalGcTimeSeconds: readRequired('GCT'),
  };
}

export function parseClassSample(output: unknown): ClassSample {
  const { header, values } = rows(output);
  // jstat intentionally repeats Bytes: the positions refer to loaded/unloaded classes.
  if (header.join(' ') !== 'Timestamp Loaded Bytes Unloaded Bytes Time') throw new Error('Invalid jstat output');
  return {
    vmUptimeSeconds: parseRequiredNumber(values[0]),
    loadedClasses: parseRequiredNumber(values[1], true),
    loadedClassBytesKiB: parseOptionalNumber(values[2]),
    unloadedClasses: parseRequiredNumber(values[3], true),
    unloadedClassBytesKiB: parseOptionalNumber(values[4]),
    classLoadTimeSeconds: parseOptionalNumber(values[5]),
  };
}

export function parseProcStat(text: unknown, pid: number): DaemonProcessIdentity {
  const normalized = Buffer.isBuffer(text) ? text.toString('utf8') : text;
  const end = typeof normalized === 'string' ? normalized.lastIndexOf(') ') : -1;
  if (typeof normalized !== 'string' || end < 0 || !normalized.startsWith(`${pid} (`)) throw new Error('Invalid process evidence');
  const fields = normalized.slice(end + 2).trim().split(/\s+/);
  const startTicks = Number(fields[19]);
  if (!/^[A-Za-z]$/.test(fields[0] ?? '') || !/^\d+$/.test(fields[19] ?? '') || !Number.isSafeInteger(startTicks) || startTicks < 1) throw new Error('Invalid process evidence');
  return { pid, startTicks };
}

function sameUid(status: string, uid: number): boolean {
  const entries = [...String(status).matchAll(/^Uid:\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s*$/gm)];
  return entries.length === 1 && entries[0].slice(1).every(value => Number(value) === uid);
}

function javaMainIndex(argv: readonly string[]): number {
  if (argv[0]?.split('/').at(-1) !== 'java') return -1;
  const valued = new Set(['-cp', '-classpath', '--class-path', '-p', '--module-path', '--upgrade-module-path', '--add-exports', '--add-opens', '--add-reads', '--add-modules', '--limit-modules', '--patch-module', '--enable-native-access']);
  for (let index = 1; index < argv.length; index++) {
    const arg = argv[index];
    if (valued.has(arg)) { if (++index >= argv.length) return -1; continue; }
    if (arg === '-jar' || arg === '-m' || arg === '--module' || arg.startsWith('--module=')) return -1;
    if (/^(?:-D|-X|-javaagent:|-agentlib:|-agentpath:|--[a-z-]+=)/.test(arg) || /^(?:-server|-client|-ea(?::.*)?|-da(?::.*)?|-esa|-dsa|--enable-preview)$/.test(arg)) continue;
    return arg.startsWith('-') ? -1 : index;
  }
  return -1;
}

export function identifyOwnedGradleDaemon(
  record: ProcDaemonRecord,
  { ownerArgument, uid }: IdentifyOwnedGradleDaemonOptions,
): DaemonProcessIdentity | null {
  if (!sameUid(record.status, uid)) return null;
  const bytes = Buffer.isBuffer(record.cmdline) ? record.cmdline : Buffer.from(record.cmdline);
  if (!bytes.length || bytes.length > 64 * 1024 || bytes.at(-1) !== 0 || /[^\x00\x20-\x7e]/.test(bytes.toString('latin1'))) return null;
  const argv = bytes.toString('utf8').split('\0'); argv.pop();
  const mainIndex = javaMainIndex(argv);
  const owners = argv.flatMap((arg, index) => /^-XX:[+-]?ErrorFile/.test(arg) ? [{ arg, index }] : []);
  if (mainIndex < 0 || argv[mainIndex] !== MAIN || owners.length !== 1 || owners[0].arg !== ownerArgument || owners[0].index >= mainIndex) return null;
  return parseProcStat(record.stat, record.pid);
}

interface ValidatedProbeSettings {
  limits: {
    intervalMs: number;
    maxDurationMs: number;
    discoveryTimeoutMs: number;
    maxSamples: number;
    maxReportBytes: number;
    toolTimeoutMs: number;
  };
  identity: GradleMemoryIdentity;
  ownerArgument: string;
  reportPath: string;
}

function validate(rawOptions: unknown): ValidatedProbeSettings {
  const allowed = ['ownerArgument', 'identity', 'reportPath', 'profile', 'intervalMs', 'maxDurationMs', 'discoveryTimeoutMs', 'maxSamples', 'maxReportBytes', 'toolTimeoutMs'];
  const fields = ['headSha', 'testedSha', 'runId', 'runAttempt', 'producer', 'invocationId'];
  try {
    const copy = (object: unknown): Record<string, unknown> => {
      if (!object || typeof object !== 'object' || ![Object.prototype, null].includes(Object.getPrototypeOf(object)) || Object.getOwnPropertySymbols(object).length) throw new Error();
      return Object.fromEntries(Object.getOwnPropertyNames(object).map(key => {
        const property = Object.getOwnPropertyDescriptor(object, key);
        if (!property || !Object.hasOwn(property, 'value')) throw new Error();
        return [key, property.value];
      }));
    };
    const options = copy(rawOptions);
    if (Object.keys(options).some(key => !allowed.includes(key))) throw new Error();
    const identity = copy(options.identity);
    if (Object.keys(identity).sort().join() !== [...fields].sort().join()) throw new Error();
    const { headSha, testedSha, runId, runAttempt, producer, invocationId } = identity;
    if (typeof headSha !== 'string' || !/^[a-f0-9]{40}$/.test(headSha) ||
        typeof testedSha !== 'string' || !/^[a-f0-9]{40}$/.test(testedSha) ||
        typeof runId !== 'string' || !/^[1-9][0-9]{0,19}$/.test(runId) || !Number.isSafeInteger(Number(runId)) ||
        typeof runAttempt !== 'number' || !Number.isSafeInteger(runAttempt) || runAttempt < 1 ||
        typeof producer !== 'string' || !/^[a-z0-9][a-z0-9-]{0,79}$/.test(producer) ||
        typeof invocationId !== 'string' || !/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(invocationId)) throw new Error();
    const ownerArgument = options.ownerArgument;
    if (typeof ownerArgument !== 'string' || ownerArgument.length > 4096 || !/^-XX:ErrorFile=\/[A-Za-z0-9_./-]+\/gvy-memory-[a-f0-9]{64}-hs_err_pid%p\.log$/.test(ownerArgument) || /\/(?:\.|\.\.)\//.test(ownerArgument)) throw new Error();
    const reportPath = options.reportPath;
    if (typeof reportPath !== 'string' || !isAbsolute(reportPath) || reportPath.length > 4096 || reportPath.includes('\0')) throw new Error();
    if (options.profile !== undefined && typeof options.profile !== 'string') throw new Error();
    const profile = gradleMemoryObservationProfile(options.profile);
    const rawLimits: Record<keyof ValidatedProbeSettings['limits'], unknown> = {
      intervalMs: options.intervalMs ?? profile.intervalMs,
      maxDurationMs: options.maxDurationMs ?? profile.maxDurationMs,
      discoveryTimeoutMs: options.discoveryTimeoutMs ?? 60000,
      maxSamples: options.maxSamples ?? profile.maxSamples,
      maxReportBytes: options.maxReportBytes ?? profile.maxReportBytes,
      toolTimeoutMs: options.toolTimeoutMs ?? 2000,
    };
    const bounds: readonly [keyof ValidatedProbeSettings['limits'], number, number][] = [
      ['intervalMs', 1000, 60000],
      ['maxDurationMs', 1000, profile.maxDurationMs],
      ['discoveryTimeoutMs', 1, 60000],
      ['maxSamples', 1, 360],
      ['maxReportBytes', 4096, 256 * 1024],
      ['toolTimeoutMs', 10, 5000],
    ];
    for (const [key, min, max] of bounds) {
      const val = rawLimits[key];
      if (typeof val !== 'number' || !Number.isSafeInteger(val) || val < min || val > max) throw new Error();
    }
    const limits = rawLimits as ValidatedProbeSettings['limits'];
    return {
      limits,
      identity: { headSha, testedSha, runId, runAttempt, producer, invocationId },
      ownerArgument,
      reportPath,
    };
  } catch { throw new Error('Invalid memory probe options or identity'); }
}

function delay(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise<void>(resolve => {
    if (signal.aborted) { resolve(); return; }
    const finish = () => { clearTimeout(timer); signal.removeEventListener('abort', finish); resolve(); };
    const timer = setTimeout(finish, ms); signal.addEventListener('abort', finish, { once: true });
  });
}

function toolEnvironment(): NodeJS.ProcessEnv {
  const env = Object.fromEntries(['PATH', 'HOME', 'USER', 'LOGNAME', 'TMPDIR', 'JAVA_HOME'].flatMap(key => process.env[key] === undefined ? [] : [[key, process.env[key]]]));
  // Deliberately omit inherited Java option variables, agents and credentials.
  return { ...env, LANG: 'C', LC_ALL: 'C' };
}

function runJstat(path: string, args: readonly string[], signal: AbortSignal, timeoutMs: number): Promise<JstatToolResult> {
  if (signal.aborted) return Promise.resolve({ kind: 'stopped' });
  return new Promise<JstatToolResult>(resolve => {
    let child: ReturnType<typeof spawn>;
    let cause: string | undefined;
    let done = false;
    let total = 0;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let grace: ReturnType<typeof setTimeout> | undefined;
    let hard: ReturnType<typeof setTimeout> | undefined;
    let exitObserved = false;
    let closeObserved = false;
    let exitCode: number | null = null;
    let exitSignal: NodeJS.Signals | null = null;
    let termSent = false;
    let killSent = false;
    const chunks: Buffer[] = [];
    const finish = (result: JstatToolResult) => {
      if (done) return; done = true;
      clearTimeout(timer); clearTimeout(grace); clearTimeout(hard); signal.removeEventListener('abort', abort);
      resolve(result.kind === 'ok' ? result : {
        ...result, cause: cause ?? result.kind,
        exitObserved, closeObserved, exitCode, exitSignal, termSent, killSent,
      });
    };
    const terminate = (reason: string) => {
      if (done || cause) return; cause = reason;
      if (!exitObserved) termSent = child.kill('SIGTERM');
      grace = setTimeout(() => {
        if (done) return;
        if (!exitObserved) killSent = child.kill('SIGKILL');
        // Process exit does not guarantee pipe closure: a descendant can retain stdio.
        // Keep the initiating cause and the observed teardown state at the hard bound.
        hard = setTimeout(() => { child.stdout?.destroy(); child.stderr?.destroy(); child.unref(); finish({ kind: 'termination_timeout' }); }, 1000);
      }, 250);
    };
    const abort = () => terminate('stopped');
    try { child = spawn(path, args, { stdio: ['ignore', 'pipe', 'pipe'], env: toolEnvironment() }); }
    catch { finish({ kind: 'start_failed' }); return; }
    child.stdout?.on('data', (chunk: Buffer) => { total += chunk.length; if (total > MAX_TOOL_BYTES) terminate('output_limit'); else if (!cause) chunks.push(chunk); });
    child.stderr?.on('data', () => terminate('stderr'));
    child.on('error', () => { if (!cause) finish({ kind: 'start_failed' }); });
    child.on('exit', (code, sig) => { exitObserved = true; exitCode = code; exitSignal = sig; });
    child.on('close', code => {
      closeObserved = true;
      finish(cause ? { kind: cause } : code === 0 ? { kind: 'ok', stdout: Buffer.concat(chunks) } : { kind: 'exit' });
    });
    timer = setTimeout(() => terminate('timeout'), timeoutMs);
    signal.addEventListener('abort', abort, { once: true }); if (signal.aborted) abort();
  });
}

function errorCode(error: unknown): string | undefined {
  return error instanceof Error && 'code' in error && typeof error.code === 'string' ? error.code : undefined;
}

function probeCode(error: unknown): string | undefined {
  return error instanceof ProbeError ? error.probeCode : undefined;
}

/** Linux/JDK17 CI probe. Samples are observations, not true peaks; no GC is requested.
 * Fixed jstat17 headers/units: https://docs.oracle.com/en/java/javase/17/docs/specs/man/jstat.html
 * IO overrides are a test seam, never serialized.
 */
export function startGradleMemoryProbe(
  options: GradleMemoryProbeOptions,
  overrides: GradleMemoryProbeOverrides = {},
): GradleMemoryProbeHandle {
  const { limits: settings, identity, ownerArgument, reportPath } = validate(options); // Snapshot caller strings before IO.
  const io = {
    platform: process.platform as NodeJS.Platform | string,
    procRoot: '/proc',
    uid: process.getuid?.(),
    now: () => performance.now(),
    sleep: delay,
    readBytes: readEvidenceBytes as (path: string, maxBytes: number) => Buffer,
    ...overrides,
  };
  const started = io.now();
  const controller = new AbortController();
  let requested = false;
  let stopPromise: Promise<GradleMemoryProbeReport> | undefined;
  const report: GradleMemoryProbeReport = {
    schemaVersion: 1, kind: 'gradle-daemon-memory', identity, status: 'incomplete', complete: false, reasonCodes: [],
    limits: { ...settings, maxProcEntries: MAX_PROC_ENTRIES, maxProcScanBytes: MAX_PROC_BYTES, maxToolOutputBytes: MAX_TOOL_BYTES },
    discovery: { attempts: 0, processEntriesScanned: 0, unreadableProcessRecords: 0, matchedDaemonCount: null, daemon: null },
    startedAtEpochMs: Date.now(), endedAtEpochMs: null, durationMs: null, lastIdentityCheckElapsedMs: null,
    tools: { calls: 0, failures: 0, cancelled: 0, lastFailure: null }, sampleColumns: [...sampleColumns], samples: [],
    sampledMax: Object.fromEntries([...GC_METRICS, ...CLASS_METRICS].map(key => [key, null])),
  };
  const elapsed = (): number => Math.max(0, Math.floor(io.now() - started));
  const reason = (code: string): void => { if (!report.reasonCodes.includes(code)) report.reasonCodes.push(code); };
  const deadline = setTimeout(() => { reason('duration_limit'); controller.abort(); }, settings.maxDurationMs);

  function discover(uid: number): DaemonProcessIdentity[] {
    report.discovery.attempts++;
    let entries = 0;
    let bytesRead = 0;
    const matches: DaemonProcessIdentity[] = [];
    const read = (path: string, maximum: number): Buffer => {
      const bytes = io.readBytes(path, maximum);
      bytesRead += bytes.length;
      if (bytesRead > MAX_PROC_BYTES) fail('process_byte_limit');
      return bytes;
    };
    const directory = opendirSync(io.procRoot);
    try {
      for (let entry = directory.readSync(); entry !== null; entry = directory.readSync()) {
        if (++entries > MAX_PROC_ENTRIES) fail('process_scan_limit');
        report.discovery.processEntriesScanned++;
        if (!/^[1-9][0-9]*$/.test(entry.name) || !Number.isSafeInteger(Number(entry.name))) continue;
        const pid = Number(entry.name);
        const root = join(io.procRoot, entry.name);
        try {
          const info = lstatSync(root); if (!info.isDirectory() || info.uid !== uid) continue;
          const firstStat = read(join(root, 'stat'), 8 * 1024);
          const status = read(join(root, 'status'), 64 * 1024).toString('utf8');
          if (!sameUid(status, uid)) continue;
          const cmdline = read(join(root, 'cmdline'), 64 * 1024);
          const match = identifyOwnedGradleDaemon({ pid, stat: firstStat, status, cmdline }, { ownerArgument, uid });
          if (!match) continue;
          const after = parseProcStat(read(join(root, 'stat'), 8 * 1024), pid);
          if (after.startTicks !== match.startTicks) continue;
          matches.push(match);
        } catch (error) {
          const code = errorCode(error);
          if (code === 'ENOENT' || code === 'ESRCH') { report.discovery.unreadableProcessRecords++; continue; }
          fail(probeCode(error) ?? 'process_read_failed');
        }
      }
    } finally { directory.closeSync(); }
    report.discovery.matchedDaemonCount = matches.length;
    if (matches.length > 1) {
      // All matches have the same verified main class. Retain a bounded set of
      // identities within the reserved report headroom, never raw command lines.
      report.discovery.ambiguousDaemons = {
        commandClass: MAIN,
        identities: matches.sort((a, b) => a.pid - b.pid).slice(0, MAX_AMBIGUOUS_IDENTITIES),
        truncated: matches.length > MAX_AMBIGUOUS_IDENTITIES,
      };
      fail('ambiguous_daemons');
    }
    return matches;
  }

  function verifyPinned(uid: number): DaemonProcessIdentity {
    const matches = discover(uid);
    const pinned = report.discovery.daemon;
    if (!pinned) fail('no_owned_daemon');
    const current = parseProcStat(io.readBytes(join(io.procRoot, String(pinned.pid), 'stat'), 8 * 1024), pinned.pid);
    if (current.startTicks !== pinned.startTicks) fail('pid_reused');
    if (matches.length !== 1 || matches[0].pid !== pinned.pid || matches[0].startTicks !== pinned.startTicks) fail('daemon_ownership_changed');
    report.lastIdentityCheckElapsedMs = elapsed();
    return pinned;
  }

  async function sampleOutput(uid: number, mode: '-gc' | '-class'): Promise<Buffer | string | null> {
    const pinned = verifyPinned(uid);
    report.tools.calls++;
    const args = ['-J-Xmx64m', mode, '-t', String(pinned.pid), '1', '1'];
    const output = await (io.runTool ? io.runTool(args, controller.signal) : runJstat(io.jstatPath ?? (process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin/jstat') : 'jstat'), args, controller.signal, settings.toolTimeoutMs));
    if (output.kind === 'stopped') { report.tools.cancelled++; return null; }
    if (output.kind !== 'ok') {
      // A cancelled call counts once, as cancelled, even when its teardown stalls.
      if (output.kind === 'termination_timeout' && output.cause === 'stopped') report.tools.cancelled++;
      else report.tools.failures++;
      if (output.kind === 'termination_timeout' && output.cause !== undefined && ['timeout', 'output_limit', 'stderr'].includes(output.cause)) reason(`jstat_${output.cause}`);
      const failed = output as Record<string, unknown>;
      report.tools.lastFailure = Object.fromEntries(['kind', 'cause', 'exitObserved', 'closeObserved', 'exitCode', 'exitSignal', 'termSent', 'killSent']
        .filter(key => failed[key] !== undefined).map(key => [key, failed[key]]));
      fail(['timeout', 'output_limit', 'stderr', 'exit', 'start_failed', 'termination_timeout'].includes(output.kind) ? `jstat_${output.kind}` : 'jstat_failed');
    }
    verifyPinned(uid);
    return (output as { kind: 'ok'; stdout: Buffer | string }).stdout;
  }

  async function sampleGc(uid: number): Promise<GcSample | null> {
    const stdout = await sampleOutput(uid, '-gc');
    if (stdout === null) return null;
    try { return parseGcSample(stdout); }
    catch { return fail('jstat_invalid_output'); }
  }

  async function sampleClass(uid: number): Promise<ClassSample | null> {
    const stdout = await sampleOutput(uid, '-class');
    if (stdout === null) return null;
    try { return parseClassSample(stdout); }
    catch { return fail('jstat_invalid_output'); }
  }

  const collection = (async () => {
    if (io.platform !== 'linux') { report.status = 'unsupported'; reason('unsupported_platform'); return; }
    if (typeof io.uid !== 'number' || !Number.isSafeInteger(io.uid) || io.uid < 0) fail('uid_unavailable');
    const uid = io.uid;
    while (!controller.signal.aborted && !report.discovery.daemon) {
      if (elapsed() >= settings.maxDurationMs) fail('duration_limit');
      const matches = discover(uid);
      if (matches.length === 1) { report.discovery.daemon = matches[0]; break; }
      if (elapsed() >= settings.discoveryTimeoutMs) fail('discovery_timeout');
      await io.sleep(Math.min(250, settings.discoveryTimeoutMs - elapsed()), controller.signal);
    }
    while (!controller.signal.aborted && report.discovery.daemon) {
      if (elapsed() >= settings.maxDurationMs) fail('duration_limit');
      if (report.samples.length >= settings.maxSamples) fail('sample_limit');
      const gc = await sampleGc(uid); if (gc === null || controller.signal.aborted) break;
      const classes = await sampleClass(uid); if (classes === null || controller.signal.aborted) break;
      verifyPinned(uid);
      const row: (number | null)[] = [
        elapsed(),
        gc.vmUptimeSeconds,
        classes.vmUptimeSeconds,
        ...GC_METRICS.map(key => gc[key]),
        ...CLASS_METRICS.map(key => classes[key]),
      ];
      const previous = report.samples.at(-1);
      if (previous && (gc.vmUptimeSeconds < (previous[1] ?? 0) || classes.vmUptimeSeconds < (previous[2] ?? 0))) fail('jstat_time_reversed');
      if (Buffer.byteLength(JSON.stringify({ ...report, samples: [...report.samples, row] })) > settings.maxReportBytes - 2048) fail('report_size_limit');
      report.samples.push(row);
      for (const key of GC_METRICS) {
        const value = gc[key];
        if (value !== null) report.sampledMax[key] = Math.max(report.sampledMax[key] ?? value, value);
      }
      for (const key of CLASS_METRICS) {
        const value = classes[key];
        if (value !== null) report.sampledMax[key] = Math.max(report.sampledMax[key] ?? value, value);
      }
      await io.sleep(settings.intervalMs, controller.signal);
    }
  })().catch((error: unknown) => reason(probeCode(error) ?? 'probe_failed')).finally(() => clearTimeout(deadline));

  return {
    stop() {
      if (!stopPromise) {
        requested = true; controller.abort();
        stopPromise = collection.then(() => {
          if (!report.discovery.daemon && report.status !== 'unsupported') reason('no_owned_daemon');
          if (!report.samples.length && report.status !== 'unsupported') reason('no_samples');
          report.durationMs = elapsed(); report.endedAtEpochMs = Date.now();
          report.complete = requested && report.reasonCodes.length === 0 && report.samples.length > 0;
          if (report.status !== 'unsupported') report.status = report.complete ? 'complete' : 'incomplete';
          try {
            const bytes = Buffer.from(JSON.stringify(report) + '\n'); if (bytes.length > settings.maxReportBytes) throw new Error();
            if (!Number.isInteger(constants.O_NOFOLLOW) || constants.O_NOFOLLOW === 0) throw new Error();
            const fd = openSync(reportPath, constants.O_CREAT | constants.O_EXCL | constants.O_WRONLY | constants.O_NOFOLLOW, 0o600);
            try { writeFileSync(fd, bytes); } finally { closeSync(fd); }
          } catch { report.complete = false; report.status = 'incomplete'; reason('report_write_failed'); }
          return report;
        });
      }
      return stopPromise;
    },
  };
}
