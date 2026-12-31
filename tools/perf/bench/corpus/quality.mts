// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { createHash } from 'node:crypto';

const MAX_BYTES = 1024 * 1024;
const MAX_SPANS = 65536;
const CATEGORIES = ['keyword', 'comment', 'string', 'number', 'operator', 'punctuation'] as const;
const FIXTURES = ['basic', 'unicode-crlf', 'semantic-core', 'empty', 'whitespace', 'unterminated',
  'corrected', 'gstrings-dollar', 'slashy'].sort();
const TRACES = ['repair-string', 'unicode-rename', 'crlf-to-lf', 'grow-prefix'].sort();
const EDITOR_FIXTURES = ['Edit', 'Invoice', 'Labels', 'Pattern', 'Query', 'Safety', 'Status'] as const;
const EDITOR_ROLES = ['class', 'method', 'parameter', 'property', 'variable', 'decorator'] as const;
const EDITOR_SYNTAX = ['control', 'number', 'primitive', 'map-key', 'named-label', 'closure-arrow', 'safe-navigation',
  'elvis', 'regex', 'regex-escape', 'string', 'interpolation', 'comment', 'package', 'import', 'alias'] as const;

export type SyntaxCategory = (typeof CATEGORIES)[number];
export type AssertionMode = 'exact' | 'required';
export type FixtureOutcome = 'valid' | 'recovered';

export interface SyntaxSpan {
  startByte: number;
  endByte: number;
  category: SyntaxCategory;
}

export interface ExpectedSyntaxSpan extends SyntaxSpan {
  text: string;
}

export interface SemanticAnchor {
  startByte: number;
  endByte: number;
  text: string;
  role: 'class-declaration' | 'method-declaration' | 'parameter-declaration' | 'parameter-reference';
}

export interface QualityFixture {
  id: string;
  source: string;
  sourceSha256: string;
  byteLength: number;
  compilerProfile: 'conversion-recovery-empty-external-classpath' | 'canonical-core-empty-external-classpath';
  expectation: {
    documentVersion: number;
    outcome: FixtureOutcome;
    assertionMode: AssertionMode;
    spans: ExpectedSyntaxSpan[];
    semanticAnchors: SemanticAnchor[];
  };
}

export interface SyntaxObservation {
  fixtureId: string;
  sourceSha256: string;
  documentVersion: number;
  completed: boolean;
  outcome: FixtureOutcome;
  spans: SyntaxSpan[];
}

export interface SyntaxObservationReport {
  assertionMode: AssertionMode;
  checkedSpans: number;
  observedSpans: number;
  exactLexicalSpansChecked: boolean;
  semanticChecked: false;
}

export interface Utf16Position {
  line: number;
  character: number;
}

export interface TreeSitterPoint {
  row: number;
  column: number;
}

export interface DocumentState {
  source: string;
  sourceSha256: string;
  documentVersion: number;
}

export interface ByteEdit {
  fromVersion: number;
  toVersion: number;
  startByte: number;
  endByte: number;
  replacement: string;
  sourceSha256: string;
}

export interface QualityTrace {
  id: string;
  initialFixtureId: string;
  edit: ByteEdit;
  expectedSource: string;
  expectedSourceSha256: string;
}

export interface QualitySuite {
  schemaVersion: 1;
  id: 'gvy-authored-quality-v1';
  categories: SyntaxCategory[];
  fixtures: QualityFixture[];
  traces: QualityTrace[];
}

export interface QualitySuiteReport {
  fixtures: number;
  traces: number;
  exactFixtures: number;
  requiredOnlyFixtures: number;
  compilerCompatibility: 'not-executed';
  semanticAnchors: 'metadata-only';
}

export interface EditorRoleAnchor {
  id: string;
  startByte: number;
  endByte: number;
  text: string;
  role: (typeof EDITOR_ROLES)[number];
  binding: string;
  modifiers: Array<'readonly' | 'static'>;
}

export interface EditorSyntaxAnchor {
  id: string;
  startByte: number;
  endByte: number;
  text: string;
  category: (typeof EDITOR_SYNTAX)[number];
}

export interface EditorForbiddenAnchor {
  id: string;
  startByte: number;
  endByte: number;
  text: string;
}

export interface EditorStyleGroup {
  declaration: string;
  reference: string;
  method: string;
}

export interface EditorHighlightingFixture {
  id: (typeof EDITOR_FIXTURES)[number];
  source: string;
  sourceSha256: string;
  byteLength: number;
  documentVersion: number;
  roles: EditorRoleAnchor[];
  syntax: EditorSyntaxAnchor[];
  forbidden: EditorForbiddenAnchor[];
  style: EditorStyleGroup | null;
}

export interface HighlightingSuite {
  schemaVersion: 1;
  id: 'gvy-editor-highlighting-v1';
  language: 'groovy';
  profile: 'synthetic-empty-external-classpath';
  fixtures: EditorHighlightingFixture[];
  trace: {
    fixture: string;
    edits: [ByteEdit, ByteEdit];
    retained: string[];
    removed: string[];
    restoredSha256: string;
  };
}

export interface HighlightingSuiteReport {
  fixtures: number;
  roleTargets: number;
  editTargets: number;
  styleGroups: number;
  edits: number;
  observed: false;
}

const equal = (left: unknown, right: unknown): boolean => JSON.stringify(left) === JSON.stringify(right);
function fail(code: string): never { throw new Error(code); }
const integer = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;
const digest = (value: unknown): value is string => typeof value === 'string' && /^[a-f0-9]{64}$/.test(value);

function object(value: unknown, keys: readonly string[], code: string): asserts value is Record<string, unknown> {
  if (!value || typeof value !== 'object' || Array.isArray(value)
    || Object.getPrototypeOf(value) !== Object.prototype
    || !equal(Object.keys(value).sort(), [...keys].sort())) fail(code);
}

function validateSource(source: unknown): asserts source is string {
  if (typeof source !== 'string') fail('QUALITY_INVALID_SOURCE');
  if (Buffer.byteLength(source, 'utf8') > MAX_BYTES) fail('QUALITY_SIZE_LIMIT');
  for (let index = 0; index < source.length; index += 1) {
    const unit = source.charCodeAt(index);
    if (unit >= 0xd800 && unit <= 0xdbff) {
      const next = source.charCodeAt(index + 1);
      if (!(next >= 0xdc00 && next <= 0xdfff)) fail('QUALITY_INVALID_SOURCE');
      index += 1;
    } else if (unit >= 0xdc00 && unit <= 0xdfff) fail('QUALITY_INVALID_SOURCE');
  }
}

function sourceBytes(source: unknown): Buffer {
  validateSource(source);
  return Buffer.from(source, 'utf8');
}

export function sourceSha256(source: string): string {
  return createHash('sha256').update(sourceBytes(source)).digest('hex');
}

function byteBoundaries(bytes: Buffer): Uint8Array {
  const flags = new Uint8Array(bytes.length + 1);
  for (let byte = 0; byte < bytes.length; byte += 1) {
    if ((bytes[byte] & 0xc0) !== 0x80) flags[byte] = 1;
  }
  flags[bytes.length] = 1;
  return flags;
}

/** Resolves representation only; captures must already have their precedence resolved. */
export function normalizeSyntaxSpans(source: string, spans: readonly SyntaxSpan[]): SyntaxSpan[] {
  const bytes = sourceBytes(source);
  const boundaries = byteBoundaries(bytes);
  if (!Array.isArray(spans)) fail('QUALITY_INVALID_SPAN');
  if (spans.length > MAX_SPANS) fail('QUALITY_SIZE_LIMIT');
  const sorted: SyntaxSpan[] = spans.map((span: unknown) => {
    object(span, ['startByte', 'endByte', 'category'], 'QUALITY_INVALID_SPAN');
    if (!integer(span.startByte) || !integer(span.endByte) || span.endByte <= span.startByte
      || span.endByte > bytes.length || !boundaries[span.startByte] || !boundaries[span.endByte]
      || typeof span.category !== 'string' || !CATEGORIES.includes(span.category as SyntaxCategory)) fail('QUALITY_INVALID_SPAN');
    return { startByte: span.startByte, endByte: span.endByte, category: span.category as SyntaxCategory };
  }).sort((left, right) => left.startByte - right.startByte || left.endByte - right.endByte);
  const result: SyntaxSpan[] = [];
  for (const span of sorted) {
    const previous = result.at(-1);
    if (previous && span.startByte < previous.endByte) fail('QUALITY_OVERLAPPING_SPANS');
    if (previous && span.startByte === previous.endByte && span.category === previous.category) {
      previous.endByte = span.endByte;
    } else result.push(span);
  }
  return result;
}

function expectedRange(bytes: Buffer, boundaries: Uint8Array, value: unknown, keys: readonly string[]): asserts value is Record<string, unknown> & { startByte: number; endByte: number; text: string } {
  object(value, keys, 'QUALITY_INVALID_EXPECTATION');
  if (!integer(value.startByte) || !integer(value.endByte) || value.endByte <= value.startByte
    || value.endByte > bytes.length || !boundaries[value.startByte] || !boundaries[value.endByte]
    || typeof value.text !== 'string'
    || bytes.subarray(value.startByte, value.endByte).toString('utf8') !== value.text) {
    fail('QUALITY_INVALID_EXPECTATION');
  }
}

function validateFixture(fixture: unknown): asserts fixture is QualityFixture {
  object(fixture, ['id', 'source', 'sourceSha256', 'byteLength', 'compilerProfile', 'expectation'],
    'QUALITY_INVALID_EXPECTATION');
  const bytes = sourceBytes(fixture.source);
  const sourceText = fixture.source as string;
  if (!digest(fixture.sourceSha256) || sourceSha256(sourceText) !== fixture.sourceSha256
    || fixture.byteLength !== bytes.length) fail('QUALITY_SOURCE_IDENTITY');
  if (typeof fixture.id !== 'string' || !FIXTURES.includes(fixture.id)) fail('QUALITY_INVALID_EXPECTATION');
  const expected = fixture.expectation;
  object(expected, ['documentVersion', 'outcome', 'assertionMode', 'spans', 'semanticAnchors'],
    'QUALITY_INVALID_EXPECTATION');
  if (!integer(expected.documentVersion) || typeof expected.outcome !== 'string' || !['valid', 'recovered'].includes(expected.outcome)
    || typeof expected.assertionMode !== 'string' || !['exact', 'required'].includes(expected.assertionMode)
    || !Array.isArray(expected.spans) || expected.spans.length > MAX_SPANS
    || !Array.isArray(expected.semanticAnchors) || expected.semanticAnchors.length > 64) fail('QUALITY_INVALID_EXPECTATION');
  const profile = expected.outcome === 'recovered'
    ? 'conversion-recovery-empty-external-classpath' : 'canonical-core-empty-external-classpath';
  if (fixture.compilerProfile !== profile) fail('QUALITY_INVALID_EXPECTATION');
  const boundaries = byteBoundaries(bytes);
  const normalizedInput: SyntaxSpan[] = [];
  for (const span of expected.spans) {
    expectedRange(bytes, boundaries, span, ['startByte', 'endByte', 'category', 'text']);
    if (typeof span.category !== 'string' || !CATEGORIES.includes(span.category as SyntaxCategory)) fail('QUALITY_INVALID_EXPECTATION');
    normalizedInput.push({ startByte: span.startByte, endByte: span.endByte, category: span.category as SyntaxCategory });
  }
  normalizeSyntaxSpans(sourceText, normalizedInput);
  if (expected.spans.length === 0 && (expected.assertionMode !== 'exact' || sourceText.trim() !== '')) {
    fail('QUALITY_INVALID_EXPECTATION');
  }
  for (const anchor of expected.semanticAnchors) {
    expectedRange(bytes, boundaries, anchor, ['startByte', 'endByte', 'text', 'role']);
    if (typeof anchor.role !== 'string' || !['class-declaration', 'method-declaration', 'parameter-declaration', 'parameter-reference'].includes(anchor.role)) {
      fail('QUALITY_INVALID_EXPECTATION');
    }
  }
}

/** Checks a declared six-category projection, not engine execution or semantic-token completeness. */
export function verifySyntaxObservation(fixture: QualityFixture, observed: SyntaxObservation): SyntaxObservationReport {
  validateFixture(fixture);
  object(observed, ['fixtureId', 'sourceSha256', 'documentVersion', 'completed', 'outcome', 'spans'],
    'QUALITY_INVALID_OBSERVATION');
  if (observed.fixtureId !== fixture.id || observed.sourceSha256 !== fixture.sourceSha256) fail('QUALITY_STALE_SOURCE');
  if (observed.documentVersion !== fixture.expectation.documentVersion) fail('QUALITY_STALE_VERSION');
  if (observed.completed !== true) fail('QUALITY_INCOMPLETE');
  if (observed.outcome !== fixture.expectation.outcome) fail('QUALITY_OUTCOME_MISMATCH');
  const actual = normalizeSyntaxSpans(fixture.source, observed.spans as SyntaxSpan[]);
  const expected = normalizeSyntaxSpans(fixture.source,
    fixture.expectation.spans.map(({ startByte, endByte, category }) => ({ startByte, endByte, category })));
  if (fixture.expectation.assertionMode === 'exact') {
    if (!equal(actual, expected)) fail('QUALITY_SPAN_MISMATCH');
  } else {
    const actualKeys = new Set(actual.map(span => JSON.stringify(span)));
    if (expected.some(span => !actualKeys.has(JSON.stringify(span)))) fail('QUALITY_SPAN_MISMATCH');
  }
  return { assertionMode: fixture.expectation.assertionMode, checkedSpans: expected.length,
    observedSpans: actual.length, exactLexicalSpansChecked: fixture.expectation.assertionMode === 'exact',
    semanticChecked: false };
}

/** Visits scalar boundaries using constant auxiliary memory; only LF advances tree-sitter's row. */
function walkBoundaries(
  source: string,
  visit: (byte: number, line: number, character: number, representable: boolean, row: number, column: number) => boolean,
): void {
  validateSource(source);
  let byte = 0;
  let line = 0;
  let character = 0;
  let row = 0;
  let column = 0;
  let pendingCr = false;
  if (visit(byte, line, character, true, row, column)) return;
  for (let index = 0; index < source.length;) {
    const point = source.codePointAt(index);
    if (point === undefined) fail('QUALITY_INVALID_SOURCE');
    const units = point > 0xffff ? 2 : 1;
    const width = point <= 0x7f ? 1 : point <= 0x7ff ? 2 : point <= 0xffff ? 3 : 4;
    if (point === 13 && source.charCodeAt(index + 1) === 10) pendingCr = true;
    else if (point === 13 || point === 10) {
      line += 1;
      character = 0;
      pendingCr = false;
    } else character += units;
    if (point === 10) { row += 1; column = 0; } else column += width;
    byte += width;
    index += units;
    if (visit(byte, line, character, !pendingCr, row, column)) return;
  }
}

export function byteOffsetToUtf16Position(source: string, offset: number): Utf16Position {
  if (!integer(offset)) fail('QUALITY_INVALID_BYTE_OFFSET');
  let result: Utf16Position | undefined;
  walkBoundaries(source, (byte, line, character, representable) => {
    if (byte !== offset) return false;
    if (!representable) fail('QUALITY_UNREPRESENTABLE_LINE_ENDING');
    result = { line, character };
    return true;
  });
  if (!result) fail('QUALITY_INVALID_BYTE_OFFSET');
  return result;
}

export function utf16PositionToByteOffset(source: string, position: Utf16Position): number {
  object(position, ['line', 'character'], 'QUALITY_INVALID_UTF16_POSITION');
  if (!integer(position.line) || !integer(position.character)) fail('QUALITY_INVALID_UTF16_POSITION');
  let result: number | undefined;
  walkBoundaries(source, (byte, line, character, representable) => {
    if (!representable || position.line !== line || position.character !== character) return false;
    result = byte;
    return true;
  });
  if (result === undefined) fail('QUALITY_INVALID_UTF16_POSITION');
  return result;
}

export function byteOffsetToTreeSitterPoint(source: string, offset: number): TreeSitterPoint {
  if (!integer(offset)) fail('QUALITY_INVALID_BYTE_OFFSET');
  let result: TreeSitterPoint | undefined;
  walkBoundaries(source, (byte, _line, _character, _representable, row, column) => {
    if (byte !== offset) return false;
    result = { row, column };
    return true;
  });
  if (!result) fail('QUALITY_INVALID_BYTE_OFFSET');
  return result;
}

/** Applies a hash/version-bound byte edit as data; no parser, compiler or source execution is involved. */
export function applyByteEdit(state: DocumentState, edit: ByteEdit): DocumentState {
  object(state, ['source', 'sourceSha256', 'documentVersion'], 'QUALITY_INVALID_EDIT');
  object(edit, ['fromVersion', 'toVersion', 'startByte', 'endByte', 'replacement', 'sourceSha256'], 'QUALITY_INVALID_EDIT');
  if (!integer(state.documentVersion) || !integer(edit.fromVersion) || !integer(edit.toVersion)
    || edit.toVersion <= edit.fromVersion) fail('QUALITY_INVALID_EDIT');
  if (state.documentVersion !== edit.fromVersion) fail('QUALITY_STALE_VERSION');
  const bytes = sourceBytes(state.source);
  const sourceText = state.source as string;
  if (!digest(state.sourceSha256) || sourceSha256(sourceText) !== state.sourceSha256) fail('QUALITY_SOURCE_IDENTITY');
  if (edit.sourceSha256 !== state.sourceSha256) fail('QUALITY_STALE_SOURCE');
  const boundaries = byteBoundaries(bytes);
  if (!integer(edit.startByte) || !integer(edit.endByte) || edit.endByte < edit.startByte
    || edit.endByte > bytes.length || !boundaries[edit.startByte] || !boundaries[edit.endByte]) {
    fail('QUALITY_INVALID_EDIT_RANGE');
  }
  const replacement = sourceBytes(edit.replacement);
  if (bytes.length - (edit.endByte - edit.startByte) + replacement.length > MAX_BYTES) fail('QUALITY_SIZE_LIMIT');
  const next = Buffer.concat([bytes.subarray(0, edit.startByte), replacement, bytes.subarray(edit.endByte)]).toString('utf8');
  if (next === sourceText) fail('QUALITY_NO_OP_EDIT');
  return { source: next, sourceSha256: sourceSha256(next), documentVersion: edit.toVersion };
}

export function validateQualitySuite(suite: unknown): QualitySuiteReport {
  object(suite, ['schemaVersion', 'id', 'categories', 'fixtures', 'traces'], 'QUALITY_INVALID_SUITE');
  if (suite.schemaVersion !== 1 || suite.id !== 'gvy-authored-quality-v1' || !equal(suite.categories, CATEGORIES)
    || !Array.isArray(suite.fixtures) || suite.fixtures.length !== FIXTURES.length
    || !Array.isArray(suite.traces) || suite.traces.length !== TRACES.length) fail('QUALITY_INVALID_SUITE');
  const validatedFixtures: QualityFixture[] = [];
  for (const fixture of suite.fixtures) {
    validateFixture(fixture);
    validatedFixtures.push(fixture);
  }
  if (!equal(validatedFixtures.map(fixture => fixture.id).sort(), FIXTURES)) fail('QUALITY_INVALID_SUITE');
  const fixtures = new Map(validatedFixtures.map(fixture => [fixture.id, fixture]));
  const traceIds: string[] = [];
  for (const trace of suite.traces) {
    object(trace, ['id', 'initialFixtureId', 'edit', 'expectedSource', 'expectedSourceSha256'], 'QUALITY_INVALID_SUITE');
    if (typeof trace.id !== 'string' || !TRACES.includes(trace.id)
      || typeof trace.initialFixtureId !== 'string' || !fixtures.has(trace.initialFixtureId)) fail('QUALITY_INVALID_SUITE');
    if (!digest(trace.expectedSourceSha256) || sourceSha256(trace.expectedSource as string) !== trace.expectedSourceSha256) {
      fail('QUALITY_SOURCE_IDENTITY');
    }
    const fixture = fixtures.get(trace.initialFixtureId)!;
    const result = applyByteEdit({ source: fixture.source, sourceSha256: fixture.sourceSha256,
      documentVersion: fixture.expectation.documentVersion }, trace.edit as ByteEdit);
    if (result.source !== trace.expectedSource || result.sourceSha256 !== trace.expectedSourceSha256) fail('QUALITY_TRACE_MISMATCH');
    traceIds.push(trace.id);
  }
  if (!equal(traceIds.sort(), TRACES)) fail('QUALITY_INVALID_SUITE');
  return { fixtures: validatedFixtures.length, traces: suite.traces.length,
    exactFixtures: validatedFixtures.filter(fixture => fixture.expectation.assertionMode === 'exact').length,
    requiredOnlyFixtures: validatedFixtures.filter(fixture => fixture.expectation.assertionMode === 'required').length,
    compilerCompatibility: 'not-executed', semanticAnchors: 'metadata-only' };
}

const anchorId = (value: unknown): value is string => typeof value === 'string' && /^[a-z][a-z-]{0,63}$/.test(value);

function validateEditorAnchors(fixture: unknown): asserts fixture is EditorHighlightingFixture {
  const error = 'QUALITY_INVALID_EXPECTATION';
  object(fixture, ['id', 'source', 'sourceSha256', 'byteLength', 'documentVersion', 'roles', 'syntax', 'forbidden',
    'style'], error);
  const bytes = sourceBytes(fixture.source);
  const sourceText = fixture.source as string;
  if (sourceSha256(sourceText) !== fixture.sourceSha256 || fixture.byteLength !== bytes.length) {
    fail('QUALITY_SOURCE_IDENTITY');
  }
  if (fixture.documentVersion !== 1) fail(error);
  const boundaries = byteBoundaries(bytes);
  const ids = new Set<string>();
  const groupSpecs: ReadonlyArray<readonly [string, readonly string[]]> = [
    ['roles', ['role', 'binding', 'modifiers']],
    ['syntax', ['category']],
    ['forbidden', []],
  ];
  for (const [group, fields] of groupSpecs) {
    const anchors = fixture[group];
    if (!Array.isArray(anchors) || anchors.length > 64 || (group !== 'forbidden' && !anchors.length)) fail(error);
    let end = 0;
    for (const anchor of anchors) {
      expectedRange(bytes, boundaries, anchor, ['id', 'startByte', 'endByte', 'text', ...fields]);
      if (!anchorId(anchor.id) || ids.has(anchor.id) || anchor.startByte < end) fail(error);
      ids.add(anchor.id);
      end = anchor.endByte;
    }
  }
  const roleList = fixture.roles as EditorRoleAnchor[];
  const forbiddenList = fixture.forbidden as EditorForbiddenAnchor[];
  const syntaxList = fixture.syntax as EditorSyntaxAnchor[];
  for (const role of roleList) {
    if (!anchorId(role.binding) || !EDITOR_ROLES.includes(role.role) || !Array.isArray(role.modifiers)
      || !role.modifiers.every(modifier => ['readonly', 'static'].includes(modifier))
      || new Set(role.modifiers).size !== role.modifiers.length) fail(error);
    if (forbiddenList.some(span => span.startByte < role.endByte && role.startByte < span.endByte)) fail(error);
  }
  if (syntaxList.some(anchor => !EDITOR_SYNTAX.includes(anchor.category))) fail(error);
  if (fixture.style !== null) {
    object(fixture.style, ['declaration', 'reference', 'method'], error);
    const roles = new Map(roleList.map(role => [role.id, role]));
    const declaration = roles.get(fixture.style.declaration as string);
    const reference = roles.get(fixture.style.reference as string);
    if (declaration?.role !== 'parameter' || reference?.role !== 'parameter' || declaration === reference
      || declaration.binding !== reference.binding || declaration.text !== reference.text
      || roles.get(fixture.style.method as string)?.role !== 'method') fail(error);
  }
}

/** Check the separately reviewed editor requirements. No compiler, server or editor runs here. */
export function validateHighlightingSuite(suite: unknown): HighlightingSuiteReport {
  const error = 'QUALITY_INVALID_SUITE';
  object(suite, ['schemaVersion', 'id', 'language', 'profile', 'fixtures', 'trace'], error);
  if (suite.schemaVersion !== 1 || suite.id !== 'gvy-editor-highlighting-v1' || suite.language !== 'groovy'
    || suite.profile !== 'synthetic-empty-external-classpath' || !Array.isArray(suite.fixtures)
    || suite.fixtures.length !== EDITOR_FIXTURES.length
    || !equal(suite.fixtures.map(value => (value && typeof value === 'object' ? (value as Record<string, unknown>).id : undefined)), EDITOR_FIXTURES)) fail(error);
  const validatedFixtures: EditorHighlightingFixture[] = [];
  for (const fixture of suite.fixtures) {
    validateEditorAnchors(fixture);
    validatedFixtures.push(fixture);
  }

  const { trace } = suite;
  object(trace, ['fixture', 'edits', 'retained', 'removed', 'restoredSha256'], error);
  const [edit, ...complete] = validatedFixtures;
  if (trace.fixture !== edit.id || !Array.isArray(trace.edits) || trace.edits.length !== 2
    || !equal(trace.retained, ['show', 'who-declaration']) || !equal(trace.removed, ['trim'])) fail(error);
  const { source, sourceSha256: original, documentVersion } = edit;
  const edits = trace.edits as [ByteEdit, ByteEdit];
  const partial = applyByteEdit({ source, sourceSha256: original, documentVersion }, edits[0]);
  const restored = applyByteEdit(partial, edits[1]);
  if (partial.source !== source.replace('who.trim()', 'who.') || restored.source !== source
    || restored.sourceSha256 !== trace.restoredSha256) fail('QUALITY_SOURCE_IDENTITY');
  const roles = new Map(edit.roles.map(role => [role.id, role]));
  const retained = trace.retained as string[];
  if (retained.some(id => { const role = roles.get(id); return role === undefined || !(role.endByte <= edits[0].startByte); })
    || roles.get('trim')?.startByte !== edits[0].startByte) fail(error);
  return { fixtures: validatedFixtures.length, roleTargets: complete.reduce((sum, f) => sum + f.roles.length, 0),
    editTargets: edit.roles.length, styleGroups: validatedFixtures.filter(f => f.style !== null).length,
    edits: edits.length, observed: false };
}
