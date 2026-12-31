// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import test from 'node:test';
import { bindRawArtifact, canonicalizeContext, verifyRawArtifact } from './context.mts';
import type { BenchmarkContext, BenchmarkImplementation, JvmRuntime, MeasurementLane, NativeGrammar, NativeRuntime, RawArtifactKind } from './context.mts';

const digest = 'a'.repeat(64);
const commit = 'b'.repeat(40);
const bytes = (value: unknown): Buffer => Buffer.from(JSON.stringify(value));
const hash = (value: Buffer): string => createHash('sha256').update(value).digest('hex');
const asRecord = (value: unknown): Record<string, unknown> => value as Record<string, unknown>;

function context(): BenchmarkContext {
  return {
    schemaVersion: 1, scope: 'benchmark-context-declaration', implementation: 'tree-sitter',
    source: { commit, dirty: false }, artifact: { kind: 'native', sha256: digest },
    runtime: {
      kind: 'native', compiler: { version: [1, 96, 1], revision: commit, sha256: digest },
      cCompiler: { kind: 'clang', version: [17, 0, 0], sha256: digest },
      profile: 'release', targetCpu: 'generic', optLevel: 3, lto: 'off', codegenUnits: 16,
      options: { rustFlags: 'default', cFlags: 'default' },
    },
    grammar: {
      repository: 'dekobon/tree-sitter-groovy', revision: commit, parserSha256: digest,
      runtimeVersion: [0, 27, 2], runtimeRevision: commit,
      queries: Object.fromEntries(['highlights', 'locals', 'injections'].map(kind => [kind,
        { rawSha256: digest, effectiveSha256: digest, policy: 'upstream-unchanged' }])) as NativeGrammar['queries'],
    },
    workload: { corpusSha256: digest, scenarioSha256: digest, classpathSha256: digest, oracleSha256: digest },
    measurement: { lane: 'P', boundary: 'parse', compilePhase: 'not-applicable' },
    state: { process: 'warm', jit: 'not-applicable', structure: 'absent', resultCache: 'off', osPages: 'unknown' },
    host: { os: 'linux', arch: 'x64', cpuModelSha256: digest, powerMode: 'ac', thermal: 'unknown', contention: 'unknown' },
    instrumentation: 'none',
  };
}
function jvmContext(): BenchmarkContext & { runtime: JvmRuntime } {
  const value = context();
  const runtime: JvmRuntime = {
    kind: 'jvm', vendor: 'temurin', vm: 'hotspot', version: [17, 0, 17, 0, 10], earlyAccess: false,
    distributionSha256: digest, launcherSha256: digest, vmSha256: digest, heapMinBytes: 268435456, heapMaxBytes: 2147483648, gc: 'g1',
    options: { tieredCompilation: 'on', backgroundCompilation: 'on', cds: 'default', otherOptions: 'none' },
    cacheSha256: null,
  };
  return {
    ...value,
    implementation: 'gvy-facade',
    artifact: { ...value.artifact, kind: 'jar' },
    grammar: null,
    runtime,
    measurement: { ...value.measurement, compilePhase: 'conversion' },
    state: { ...value.state, jit: 'warm' },
  };
}

test('native and JVM declarations retain exact typed runtime identity', () => {
  for (const value of [context(), jvmContext()]) assert.deepEqual(JSON.parse(canonicalizeContext(bytes(value)).toString('utf8')), value);
});

test('direct compiler parsing has a distinct identity at each supported phase', () => {
  for (const phase of ['conversion', 'canonicalization'] as const) {
    const compiler = jvmContext(); compiler.implementation = 'gvy-compiler'; compiler.measurement.compilePhase = phase;
    const canonical = canonicalizeContext(bytes(compiler));
    assert.deepEqual(JSON.parse(canonical.toString('utf8')), compiler);
    for (const implementation of ['gvy-facade', 'gvy-semantic'] as const satisfies readonly BenchmarkImplementation[]) {
      const other = structuredClone(compiler); other.implementation = implementation;
      assert.notEqual(hash(canonical), hash(canonicalizeContext(bytes(other))));
    }
  }
});

test('direct compiler identity requires JVM parsing without changing existing lane support', () => {
  const lanes: ReadonlyArray<readonly [MeasurementLane, BenchmarkContext['measurement']['boundary']]> = [
    ['H', 'highlight-existing'], ['F', 'parse-highlight'], ['E', 'edit-highlight'], ['C', 'startup'],
  ];
  for (const [lane, boundary] of lanes) {
    const value = jvmContext(); value.measurement = { ...value.measurement, lane, boundary };
    assert.doesNotThrow(() => canonicalizeContext(bytes(value)));
    value.implementation = 'gvy-compiler';
    assert.throws(() => canonicalizeContext(bytes(value)), /^Error: INVALID_BENCHMARK_CONTEXT$/);
  }
  const native = context(); native.implementation = 'gvy-compiler';
  const artifact = jvmContext(); artifact.implementation = 'gvy-compiler'; artifact.artifact.kind = 'native';
  const grammar = jvmContext(); grammar.implementation = 'gvy-compiler'; grammar.grammar = context().grammar;
  for (const value of [native, artifact, grammar]) {
    assert.throws(() => canonicalizeContext(bytes(value)), /^Error: INVALID_BENCHMARK_CONTEXT$/);
  }
});

test('compiler and facade declarations cannot reuse each other raw bindings', () => {
  const compiler = jvmContext(); compiler.implementation = 'gvy-compiler';
  const raw = Buffer.from('synthetic format control only\n');
  for (const [first, second] of [[compiler, jvmContext()], [jvmContext(), compiler]] as const) {
    const binding = bindRawArtifact(bytes(first), 'jmh-json', raw);
    assert.throws(() => verifyRawArtifact(bytes(second), binding, raw), /^Error: INVALID_BENCHMARK_BINDING$/);
  }
});

test('context identity is independent of JSON property insertion order', () => {
  const value = context();
  const reversed = Object.fromEntries(Object.entries(value).reverse());
  assert.equal(hash(canonicalizeContext(bytes(value))), hash(canonicalizeContext(bytes(reversed))));
});

test('each relevant runtime, phase, workload and state change changes context identity', () => {
  const original = hash(canonicalizeContext(bytes(jvmContext())));
  const mutations: ReadonlyArray<(value: BenchmarkContext & { runtime: JvmRuntime }) => void> = [
    value => { value.runtime.version[2] += 1; },
    value => { value.runtime.heapMaxBytes *= 2; },
    value => { value.runtime.options.cds = 'off'; },
    value => { value.measurement.compilePhase = 'canonicalization'; },
    value => { value.workload.classpathSha256 = 'c'.repeat(64); },
    value => { value.state.resultCache = 'hit'; },
  ];
  for (const mutate of mutations) {
    const value = jvmContext(); mutate(value);
    assert.notEqual(hash(canonicalizeContext(bytes(value))), original);
  }
});

test('native work cannot impersonate JVM work or lose its grammar identity', () => {
  const wrongArtifact = context(); wrongArtifact.artifact.kind = 'jar';
  const noGrammar = context(); noGrammar.grammar = null;
  const wrongJit = context(); wrongJit.state.jit = 'warm';
  const wrongPhase = context(); wrongPhase.measurement.compilePhase = 'canonicalization';
  for (const value of [wrongArtifact, noGrammar, wrongJit, wrongPhase]) {
    assert.throws(() => canonicalizeContext(bytes(value)), /^Error: INVALID_BENCHMARK_CONTEXT$/);
  }
});

test('unknown observed state remains unknown and cannot introduce certification flags', () => {
  const value = context(); value.state.process = 'unknown';
  assert.equal((JSON.parse(canonicalizeContext(bytes(value)).toString('utf8')) as BenchmarkContext).state.process, 'unknown');
  asRecord(value).comparable = true;
  assert.throws(() => canonicalizeContext(bytes(value)), /^Error: INVALID_BENCHMARK_CONTEXT$/);
});

test('unsafe extra fields and malformed versions fail with fixed errors', () => {
  const mutations: ReadonlyArray<(value: BenchmarkContext) => void> = [
    value => { asRecord(value.runtime).environment = { SECRET: 'canary-private-token' }; },
    value => { asRecord(value.host).path = '/private/canary-private-token'; },
    value => { asRecord((value.runtime as NativeRuntime).compiler).version = 'rustc canary-private-token'; },
    value => { asRecord((value.runtime as NativeRuntime).compiler).version = [1, 96]; },
    value => { value.grammar!.queries.highlights.rawSha256 = 'invalid'; },
  ];
  for (const mutate of mutations) {
    const value = context(); mutate(value);
    assert.throws(() => canonicalizeContext(bytes(value)), (error: unknown) => {
      assert.ok(error instanceof Error);
      assert.equal(error.message, 'INVALID_BENCHMARK_CONTEXT');
      assert.ok(!error.message.includes('canary-private-token'));
      return true;
    });
  }
});

test('schema, input size, number and UTF-8 boundaries are enforced', () => {
  const wrongVersion = context(); asRecord(wrongVersion).schemaVersion = 2;
  const fractional = context(); (fractional.runtime as NativeRuntime).codegenUnits = 1.5;
  const invalidHeap = jvmContext(); invalidHeap.runtime.heapMinBytes = invalidHeap.runtime.heapMaxBytes + 1;
  for (const value of [bytes(wrongVersion), bytes(fractional), bytes(invalidHeap), Buffer.alloc(32769), Buffer.from([0xff]), 'unencoded'] as unknown[]) {
    assert.throws(() => canonicalizeContext(value as Buffer), /^Error: INVALID_BENCHMARK_CONTEXT$/);
  }
});

test('raw binding records actual bytes and the canonical context digest', () => {
  const declaration = bytes(jvmContext());
  const raw = Buffer.from('[{"benchmark":"example"}]\n');
  const binding = bindRawArtifact(declaration, 'jmh-json', raw);
  assert.deepEqual(JSON.parse(binding.toString('utf8')), {
    bytes: raw.length, contextSha256: hash(canonicalizeContext(declaration)), kind: 'jmh-json', sha256: hash(raw),
  });
  verifyRawArtifact(declaration, binding, raw);
});

test('same-length corruption, truncation and a changed context cannot reuse a raw binding', () => {
  const declaration = bytes(context());
  const raw = Buffer.from('native-record\n');
  const binding = bindRawArtifact(declaration, 'native-json', raw);
  const changed = context(); changed.source.commit = 'd'.repeat(40);
  for (const [ctx, content] of [
    [declaration, Buffer.from('Native-record\n')], [declaration, raw.subarray(1)], [bytes(changed), raw],
  ] as const) assert.throws(() => verifyRawArtifact(ctx, binding, content), /^Error: INVALID_BENCHMARK_BINDING$/);
});

test('unknown raw kinds, oversized records and producer certification fields are rejected', () => {
  const declaration = bytes(context());
  assert.throws(() => bindRawArtifact(declaration, 'other' as unknown as RawArtifactKind, Buffer.from('x')), /^Error: INVALID_BENCHMARK_BINDING$/);
  assert.throws(() => bindRawArtifact(declaration, 'native-json', Buffer.alloc(16 * 1024 * 1024 + 1)), /^Error: INVALID_BENCHMARK_BINDING$/);
  const binding = JSON.parse(bindRawArtifact(declaration, 'quality-json', Buffer.from('{}')).toString('utf8')) as Record<string, unknown>;
  binding.correctnessPassed = true;
  assert.throws(() => verifyRawArtifact(declaration, bytes(binding), Buffer.from('{}')), /^Error: INVALID_BENCHMARK_BINDING$/);
});

test('a native raw-kind label cannot impersonate JMH or vice versa', () => {
  assert.throws(() => bindRawArtifact(bytes(context()), 'jmh-json', Buffer.from('[]')), /^Error: INVALID_BENCHMARK_BINDING$/);
  assert.throws(() => bindRawArtifact(bytes(jvmContext()), 'native-json', Buffer.from('{}')), /^Error: INVALID_BENCHMARK_BINDING$/);
});
