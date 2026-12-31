// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

export type FactState = 'known' | 'unknown' | 'malformed';
export type HoverEngineState = 'known' | 'unknown' | 'not_instantiated';

export interface TargetVersionEntry {
  readonly source: 'override' | 'jenkins' | 'dependency';
  readonly mismatch: boolean;
  readonly version?: string;
  readonly loadedCompiler?: string;
}

export interface TargetVersions {
  readonly workspace?: TargetVersionEntry;
  readonly jenkins?: TargetVersionEntry;
}

export interface RuntimeFacts {
  readonly schemaVersion: 1;
  readonly runtime: {
    readonly processState: FactState;
    readonly processId?: number;
    readonly javaState: FactState;
    readonly javaFeature?: number;
    readonly javaVersion?: string;
    readonly heapState: FactState;
    readonly maxHeapBytes?: number;
  };
  readonly build: {
    readonly versionState: FactState;
    readonly version?: string;
    readonly commitState: FactState;
    readonly commit?: string;
    readonly dirtyState: FactState;
    readonly dirty?: boolean;
  };
  readonly hoverEngine: {
    readonly configured: 'native' | 'core' | 'openrewrite';
    readonly state: HoverEngineState;
    readonly instantiated?: 'native' | 'core' | 'rewrite';
  };
  readonly targetVersions?: TargetVersions;
}

const MAX_BYTES = 16 * 1024;
function invalid(): never { throw new Error('INVALID_RUNTIME_FACTS'); }
const has = (value: object, key: string): boolean => Object.hasOwn(value, key);

function fields(value: unknown, required: readonly string[], optional: readonly string[] = []): asserts value is Record<string, unknown> {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) invalid();
  if (required.some(key => !has(value, key)) || Object.keys(value).some(key => !required.includes(key) && !optional.includes(key))) invalid();
}

function stateFields(value: Record<string, unknown>, stateKey: string, keys: readonly string[], validate: () => void): void {
  const state = value[stateKey];
  if (typeof state !== 'string' || !['known', 'unknown', 'malformed'].includes(state)) invalid();
  if (state === 'known') {
    if (keys.some(key => !has(value, key) || value[key] === null)) invalid();
    validate();
  } else if (keys.some(key => has(value, key))) invalid();
}

const positive = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value > 0;
const text = (value: unknown, pattern: RegExp): value is string => typeof value === 'string' && value.length <= 64 && pattern.test(value);

// JSON.parse has already checked grammar. Inspect the original spelling before any rounded number or
// overwritten duplicate can be accepted. Runtime-facts schema 1 has objects, strings and scalar values only.
function validateLexemes(json: string): void {
  let at = 0; let keys = 0;
  const whitespace = (): void => { while (at < json.length && /[\t\n\r ]/.test(json[at])) at++; };
  const string = (): string => {
    const start = at++;
    while (at < json.length) {
      if (json[at] === '\\') { at += 2; continue; }
      if (json[at++] === '"') return JSON.parse(json.slice(start, at)) as string;
    }
    invalid();
  };
  const value = (depth: number): void => {
    if (depth > 8) invalid();
    whitespace();
    if (json[at] === '"') { string(); return; }
    if (json[at] === '{') {
      at++; whitespace(); const names = new Set<string>();
      while (json[at] !== '}') {
        if (++keys > 64 || json[at] !== '"') invalid();
        const name = string();
        if (names.has(name)) invalid();
        names.add(name); whitespace();
        if (json[at++] !== ':') invalid();
        value(depth + 1); whitespace();
        if (json[at] !== ',') break;
        at++; whitespace();
      }
      if (json[at++] !== '}') invalid();
      return;
    }
    if (json[at] === '[') invalid();
    const start = at;
    while (at < json.length && !/[,}\]\t\n\r ]/.test(json[at])) at++;
    const token = json.slice(start, at);
    if (token === 'true' || token === 'false' || token === 'null') return;
    if (!/^(?:0|[1-9][0-9]*)$/.test(token) || token.length > 16 || BigInt(token) > BigInt(Number.MAX_SAFE_INTEGER)) invalid();
  };
  value(0); whitespace();
  if (at !== json.length) invalid();
}

function validateTargetVersions(targets: unknown): void {
  fields(targets, [], ['workspace', 'jenkins']);
  const version = /^[0-9]+(?:\.[0-9]+){0,2}(?:[-.][A-Za-z0-9]+)*$/;
  for (const target of Object.values(targets)) {
    fields(target, ['source', 'mismatch'], ['version', 'loadedCompiler']);
    if (typeof target.source !== 'string' || !['override', 'jenkins', 'dependency'].includes(target.source) || typeof target.mismatch !== 'boolean' ||
        ['version', 'loadedCompiler'].some(key => has(target, key) && !text(target[key], version))) invalid();
    Object.freeze(target);
  }
  Object.freeze(targets);
}

/** Validate an observed runtimeFacts response, not the engine used by any particular request. */
export function parseRuntimeFacts(json: string): RuntimeFacts {
  try {
    if (typeof json !== 'string' || json.length > MAX_BYTES || Buffer.byteLength(json) > MAX_BYTES) invalid();
    const value: unknown = JSON.parse(json);
    validateLexemes(json);
    // Older servers omit targetVersions.
    fields(value, ['schemaVersion', 'runtime', 'build', 'hoverEngine'], ['targetVersions']);
    if (value.schemaVersion !== 1) invalid();
    const runtime = value.runtime;
    fields(runtime, ['processState', 'javaState', 'heapState'], ['processId', 'javaFeature', 'javaVersion', 'maxHeapBytes']);
    stateFields(runtime, 'processState', ['processId'], () => { if (!positive(runtime.processId)) invalid(); });
    stateFields(runtime, 'javaState', ['javaFeature', 'javaVersion'], () => {
      if (typeof runtime.javaFeature !== 'number' || !Number.isInteger(runtime.javaFeature) || runtime.javaFeature < 1 || runtime.javaFeature > 999 ||
          !text(runtime.javaVersion, /^[0-9][A-Za-z0-9.+_-]*$/)) invalid();
    });
    stateFields(runtime, 'heapState', ['maxHeapBytes'], () => { if (!positive(runtime.maxHeapBytes)) invalid(); });
    const build = value.build;
    fields(build, ['versionState', 'commitState', 'dirtyState'], ['version', 'commit', 'dirty']);
    stateFields(build, 'versionState', ['version'], () => {
      if (!text(build.version, /^[0-9]+\.[0-9]+\.[0-9]+(?:-SNAPSHOT|-dev\+(?:unknown|g[0-9a-fA-F]{7,64}(?:\.dirty)?))?$/)) invalid();
    });
    stateFields(build, 'commitState', ['commit'], () => {
      if (typeof build.commit !== 'string' || !/^(?:[0-9a-f]{40}|[0-9a-f]{64})$/.test(build.commit)) invalid();
    });
    stateFields(build, 'dirtyState', ['dirty'], () => { if (typeof build.dirty !== 'boolean') invalid(); });
    const hover = value.hoverEngine;
    fields(hover, ['configured', 'state'], ['instantiated']);
    if (typeof hover.configured !== 'string' || !['native', 'core', 'openrewrite'].includes(hover.configured) ||
        typeof hover.state !== 'string' || !['known', 'unknown', 'not_instantiated'].includes(hover.state)) invalid();
    if (hover.state === 'known' ? (typeof hover.instantiated !== 'string' || !['native', 'core', 'rewrite'].includes(hover.instantiated)) : has(hover, 'instantiated')) invalid();
    if (has(value, 'targetVersions')) validateTargetVersions(value.targetVersions);
    Object.freeze(runtime); Object.freeze(build); Object.freeze(hover);
    return Object.freeze(value) as unknown as RuntimeFacts;
  } catch {
    throw new Error('INVALID_RUNTIME_FACTS');
  }
}
