// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { createHash } from 'node:crypto';

export type RawArtifactKind = 'quality-json' | 'jmh-json' | 'native-json';
export type BenchmarkImplementation = 'gvy-compiler' | 'gvy-facade' | 'gvy-semantic' | 'tree-sitter';
export type MeasurementLane = 'P' | 'H' | 'F' | 'E' | 'C';

export interface NativeRuntime {
  kind: 'native';
  compiler: { version: [number, number, number]; revision: string; sha256: string };
  cCompiler: { kind: 'clang' | 'gcc'; version: [number, number, number]; sha256: string };
  profile: 'release' | 'debug';
  targetCpu: 'generic' | 'native' | 'unknown';
  optLevel: number;
  lto: 'off' | 'thin' | 'fat' | 'unknown';
  codegenUnits: number;
  options: { rustFlags: 'default' | 'unknown'; cFlags: 'default' | 'unknown' };
}

export interface JvmRuntime {
  kind: 'jvm';
  vendor: 'openjdk' | 'temurin' | 'oracle' | 'graalvm' | 'zulu';
  vm: 'hotspot' | 'graal';
  version: [number, number, number, number, number];
  earlyAccess: boolean;
  distributionSha256: string;
  launcherSha256: string;
  vmSha256: string;
  heapMinBytes: number;
  heapMaxBytes: number;
  gc: 'g1' | 'serial' | 'parallel' | 'zgc' | 'shenandoah';
  options: {
    tieredCompilation: 'on' | 'off' | 'unknown';
    backgroundCompilation: 'on' | 'off' | 'unknown';
    cds: 'default' | 'off' | 'application' | 'unknown';
    otherOptions: 'none' | 'unknown';
  };
  cacheSha256: string | null;
}

export interface GrammarQuery {
  rawSha256: string;
  effectiveSha256: string;
  policy: 'upstream-unchanged' | 'adapted';
}

export interface NativeGrammar {
  repository: 'dekobon/tree-sitter-groovy' | 'murtaza64/tree-sitter-groovy';
  revision: string;
  parserSha256: string;
  runtimeVersion: [number, number, number];
  runtimeRevision: string;
  queries: {
    highlights: GrammarQuery;
    locals: GrammarQuery;
    injections: GrammarQuery;
  };
}

export interface BenchmarkContext {
  schemaVersion: 1;
  scope: 'benchmark-context-declaration';
  implementation: BenchmarkImplementation;
  source: { commit: string; dirty: boolean };
  artifact: { kind: 'native' | 'jar'; sha256: string };
  runtime: NativeRuntime | JvmRuntime;
  grammar: NativeGrammar | null;
  workload: {
    corpusSha256: string;
    scenarioSha256: string;
    classpathSha256: string;
    oracleSha256: string;
  };
  measurement: {
    lane: MeasurementLane;
    boundary: 'parse' | 'highlight-existing' | 'parse-highlight' | 'edit-highlight' | 'startup';
    compilePhase: 'not-applicable' | 'conversion' | 'canonicalization';
  };
  state: {
    process: 'fresh' | 'warm' | 'unknown';
    jit: 'not-applicable' | 'cold' | 'warm' | 'unknown';
    structure: 'absent' | 'existing' | 'incremental' | 'unknown';
    resultCache: 'off' | 'hit' | 'miss' | 'unknown';
    osPages: 'cold' | 'warm' | 'unknown';
  };
  host: {
    os: 'macos' | 'linux' | 'windows';
    arch: 'arm64' | 'x64';
    cpuModelSha256: string;
    powerMode: 'ac' | 'battery' | 'unknown';
    thermal: 'nominal' | 'elevated' | 'unknown';
    contention: 'observed-idle' | 'observed-busy' | 'unknown';
  };
  instrumentation: 'none' | 'gc' | 'jfr' | 'async-profiler' | 'allocator';
}

const CONTEXT_LIMIT = 32 * 1024;
const RAW_LIMIT = 16 * 1024 * 1024;
function fail(): never { throw new Error('INVALID_BENCHMARK_CONTEXT'); }
function bindingFail(): never { throw new Error('INVALID_BENCHMARK_BINDING'); }
const hash = (bytes: Buffer): string => createHash('sha256').update(bytes).digest('hex');
function member<T extends string>(value: unknown, values: readonly T[]): asserts value is T {
  if (typeof value !== 'string' || !values.includes(value as T)) fail();
}
function integer(value: unknown, minimum = 0, maximum = Number.MAX_SAFE_INTEGER): asserts value is number {
  if (typeof value !== 'number' || !Number.isSafeInteger(value) || value < minimum || value > maximum) fail();
}
function bool(value: unknown): asserts value is boolean {
  if (typeof value !== 'boolean') fail();
}
function digest(value: unknown): asserts value is string {
  if (typeof value !== 'string' || !/^[a-f0-9]{64}$/.test(value)) fail();
}
function revision(value: unknown): asserts value is string {
  if (typeof value !== 'string' || !/^[a-f0-9]{40}$/.test(value)) fail();
}
function record(value: unknown, fields: readonly string[]): asserts value is Record<string, unknown> {
  if (!value || typeof value !== 'object' || Array.isArray(value)) fail();
  const keys = Object.keys(value);
  if (keys.length !== fields.length || keys.some(key => !fields.includes(key))) fail();
}
function version(value: unknown, count: number, minimumMajor = 1): asserts value is number[] {
  if (!Array.isArray(value) || value.length !== count) fail();
  value.forEach(item => integer(item, 0, 1000000));
  integer(value[0], minimumMajor, 1000000);
}
function decode(bytes: unknown, limit: number): unknown {
  if (!Buffer.isBuffer(bytes) || !bytes.length || bytes.length > limit) fail();
  return JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes));
}
function ordered(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(ordered);
  if (value !== null && typeof value === 'object') {
    const entries = value as Record<string, unknown>;
    return Object.fromEntries(Object.keys(entries).sort().map(key => [key, ordered(entries[key])]));
  }
  return value;
}
const encode = (value: unknown): Buffer => Buffer.from(JSON.stringify(ordered(value)) + '\n');
const compatibleKind = (kind: unknown, runtime: unknown): kind is RawArtifactKind => kind === 'quality-json' ||
  (kind === 'jmh-json' && runtime === 'jvm') || (kind === 'native-json' && runtime === 'native');

function validateRuntime(runtime: unknown): asserts runtime is NativeRuntime | JvmRuntime {
  if (!runtime || typeof runtime !== 'object' || Array.isArray(runtime)) fail();
  const kind = (runtime as Record<string, unknown>).kind;
  if (kind === 'native') {
    record(runtime, ['kind', 'compiler', 'cCompiler', 'profile', 'targetCpu', 'optLevel', 'lto', 'codegenUnits', 'options']);
    record(runtime.compiler, ['version', 'revision', 'sha256']);
    version(runtime.compiler.version, 3); revision(runtime.compiler.revision); digest(runtime.compiler.sha256);
    record(runtime.cCompiler, ['kind', 'version', 'sha256']);
    member(runtime.cCompiler.kind, ['clang', 'gcc']); version(runtime.cCompiler.version, 3); digest(runtime.cCompiler.sha256);
    member(runtime.profile, ['release', 'debug']); member(runtime.targetCpu, ['generic', 'native', 'unknown']);
    integer(runtime.optLevel, 0, 3); member(runtime.lto, ['off', 'thin', 'fat', 'unknown']); integer(runtime.codegenUnits, 1, 512);
    record(runtime.options, ['rustFlags', 'cFlags']);
    for (const setting of Object.values(runtime.options)) member(setting, ['default', 'unknown']);
  } else if (kind === 'jvm') {
    record(runtime, ['kind', 'vendor', 'vm', 'version', 'earlyAccess', 'distributionSha256', 'launcherSha256', 'vmSha256', 'heapMinBytes', 'heapMaxBytes', 'gc', 'options', 'cacheSha256']);
    member(runtime.vendor, ['openjdk', 'temurin', 'oracle', 'graalvm', 'zulu']);
    member(runtime.vm, ['hotspot', 'graal']); version(runtime.version, 5); bool(runtime.earlyAccess);
    digest(runtime.distributionSha256); digest(runtime.launcherSha256); digest(runtime.vmSha256);
    integer(runtime.heapMinBytes, 1); integer(runtime.heapMaxBytes, runtime.heapMinBytes);
    member(runtime.gc, ['g1', 'serial', 'parallel', 'zgc', 'shenandoah']);
    record(runtime.options, ['tieredCompilation', 'backgroundCompilation', 'cds', 'otherOptions']);
    member(runtime.options.tieredCompilation, ['on', 'off', 'unknown']);
    member(runtime.options.backgroundCompilation, ['on', 'off', 'unknown']);
    member(runtime.options.cds, ['default', 'off', 'application', 'unknown']);
    member(runtime.options.otherOptions, ['none', 'unknown']);
    if (runtime.cacheSha256 !== null) digest(runtime.cacheSha256);
  } else fail();
}

function validate(value: unknown): asserts value is BenchmarkContext {
  record(value, ['schemaVersion', 'scope', 'implementation', 'source', 'artifact', 'runtime', 'grammar', 'workload', 'measurement', 'state', 'host', 'instrumentation']);
  if (value.schemaVersion !== 1 || value.scope !== 'benchmark-context-declaration') fail();
  member(value.implementation, ['gvy-compiler', 'gvy-facade', 'gvy-semantic', 'tree-sitter']);
  record(value.source, ['commit', 'dirty']); revision(value.source.commit); bool(value.source.dirty);
  record(value.artifact, ['kind', 'sha256']); digest(value.artifact.sha256);
  validateRuntime(value.runtime);
  const native = value.runtime.kind === 'native';
  if (native !== (value.implementation === 'tree-sitter') || value.artifact.kind !== (native ? 'native' : 'jar')) fail();
  if (native) {
    const grammar = value.grammar;
    record(grammar, ['repository', 'revision', 'parserSha256', 'runtimeVersion', 'runtimeRevision', 'queries']);
    member(grammar.repository, ['dekobon/tree-sitter-groovy', 'murtaza64/tree-sitter-groovy']);
    revision(grammar.revision); digest(grammar.parserSha256); version(grammar.runtimeVersion, 3, 0); revision(grammar.runtimeRevision);
    record(grammar.queries, ['highlights', 'locals', 'injections']);
    for (const query of Object.values(grammar.queries)) {
      record(query, ['rawSha256', 'effectiveSha256', 'policy']); digest(query.rawSha256); digest(query.effectiveSha256);
      member(query.policy, ['upstream-unchanged', 'adapted']);
      if (query.policy === 'upstream-unchanged' && query.rawSha256 !== query.effectiveSha256) fail();
    }
  } else if (value.grammar !== null) fail();
  record(value.workload, ['corpusSha256', 'scenarioSha256', 'classpathSha256', 'oracleSha256']);
  Object.values(value.workload).forEach(digest);
  record(value.measurement, ['lane', 'boundary', 'compilePhase']);
  const boundaries: Record<string, string> = { P: 'parse', H: 'highlight-existing', F: 'parse-highlight', E: 'edit-highlight', C: 'startup' };
  if (typeof value.measurement.lane !== 'string' || !Object.hasOwn(boundaries, value.measurement.lane) || value.measurement.boundary !== boundaries[value.measurement.lane]) fail();
  if (value.implementation === 'gvy-compiler' && value.measurement.lane !== 'P') fail();
  member(value.measurement.compilePhase, native ? ['not-applicable'] : ['conversion', 'canonicalization']);
  record(value.state, ['process', 'jit', 'structure', 'resultCache', 'osPages']);
  member(value.state.process, ['fresh', 'warm', 'unknown']);
  member(value.state.jit, native ? ['not-applicable'] : ['cold', 'warm', 'unknown']);
  member(value.state.structure, ['absent', 'existing', 'incremental', 'unknown']);
  member(value.state.resultCache, ['off', 'hit', 'miss', 'unknown']); member(value.state.osPages, ['cold', 'warm', 'unknown']);
  record(value.host, ['os', 'arch', 'cpuModelSha256', 'powerMode', 'thermal', 'contention']);
  member(value.host.os, ['macos', 'linux', 'windows']); member(value.host.arch, ['arm64', 'x64']); digest(value.host.cpuModelSha256);
  member(value.host.powerMode, ['ac', 'battery', 'unknown']); member(value.host.thermal, ['nominal', 'elevated', 'unknown']);
  member(value.host.contention, ['observed-idle', 'observed-busy', 'unknown']);
  member(value.instrumentation, ['none', 'gc', 'jfr', 'async-profiler', 'allocator']);
}

/** Validate a bounded declaration. This does not observe an execution or certify comparability. */
export function canonicalizeContext(bytes: Buffer): Buffer {
  try { const value = decode(bytes, CONTEXT_LIMIT); validate(value); return encode(value); }
  catch { fail(); }
}

/** Bind opaque raw bytes to a declaration. Format, completeness and correctness require separate readers. */
export function bindRawArtifact(contextBytes: Buffer, kind: RawArtifactKind, rawBytes: Buffer): Buffer {
  const context = canonicalizeContext(contextBytes);
  const contextSha256 = hash(context);
  const parsed = JSON.parse(context.toString('utf8')) as BenchmarkContext;
  if (!compatibleKind(kind, parsed.runtime.kind) || !Buffer.isBuffer(rawBytes) || !rawBytes.length || rawBytes.length > RAW_LIMIT) bindingFail();
  return encode({ contextSha256, kind, bytes: rawBytes.length, sha256: hash(rawBytes) });
}

/** Verify byte identity only; a producer's labels cannot attest successful benchmark work. */
export function verifyRawArtifact(contextBytes: Buffer, bindingBytes: Buffer, rawBytes: Buffer): void {
  const context = canonicalizeContext(contextBytes);
  const contextSha256 = hash(context);
  try {
    const binding = decode(bindingBytes, 1024);
    record(binding, ['contextSha256', 'kind', 'bytes', 'sha256']);
    const parsed = JSON.parse(context.toString('utf8')) as BenchmarkContext;
    if (!compatibleKind(binding.kind, parsed.runtime.kind) || !Buffer.isBuffer(rawBytes) || !rawBytes.length || rawBytes.length > RAW_LIMIT ||
        binding.contextSha256 !== contextSha256 || binding.bytes !== rawBytes.length || binding.sha256 !== hash(rawBytes)) bindingFail();
  } catch { bindingFail(); }
}
