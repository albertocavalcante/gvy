// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { sha256 } from './source-files.mts';

const fail = (): never => { throw new Error('FEASIBILITY_PRIMARY_RESULT_INVALID'); };
const isRecord = (value: unknown): value is Record<string, unknown> => Boolean(value) && typeof value === 'object' && !Array.isArray(value);
const keys = (value: unknown, expected: string): value is Record<string, unknown> => isRecord(value) && Object.keys(value).sort().join(',') === expected;
const boundary = (bytes: Buffer, offset: unknown): offset is number => typeof offset === 'number' && Number.isSafeInteger(offset) && offset >= 0 && offset <= bytes.length && (offset === bytes.length || (bytes[offset] & 0xc0) !== 0x80);
const canonical = (value: unknown): string => JSON.stringify(value, (_, item: unknown) => isRecord(item) ? Object.fromEntries(Object.entries(item).sort(([a], [b]) => a.localeCompare(b))) : item);

/** Check B01 byte coverage, predicate anchors and recovery location, not complete lexical or semantic parity. */
export function validatePrimaryResult(native: unknown, fixtures: unknown, expected: unknown, digests: unknown): void {
  if (!isRecord(native) || !keys(fixtures, 'malformed,valid') || !isRecord(expected) || !isRecord(digests) || native.grammarAbi !== expected.grammarAbi || canonical(native.limitations) !== canonical(expected.limitations)) fail();
  const checkedNative = native as Record<string, unknown>;
  const checkedFixtures = fixtures as Record<string, unknown>;
  const checkedDigests = digests as Record<string, unknown>;
  const bytes: Record<string, Buffer> = {};
  for (const [name, source] of Object.entries(checkedFixtures)) {
    if (typeof source !== 'string' || source.length > 1024) fail();
    bytes[name] = Buffer.from(source as string);
    if (bytes[name].length > 1024 || sha256(bytes[name]) !== checkedDigests[name]) fail();
  }
  if (!Array.isArray(checkedNative.validSpans) || checkedNative.validSpans.length === 0 || checkedNative.validSpans.length > 8192) fail();
  const validSpans = checkedNative.validSpans as unknown[];
  let end = 0;
  for (const span of validSpans) {
    if (!keys(span, 'category,endByte,startByte') || span.startByte !== end || !boundary(bytes.valid, span.startByte) || !boundary(bytes.valid, span.endByte) || span.endByte <= span.startByte || (span.category !== null && (typeof span.category !== 'string' || !/^[a-z][a-z0-9_.-]{0,127}$/.test(span.category)))) fail();
    end = (span as { endByte: number }).endByte;
  }
  if (end !== bytes.valid.length) fail();
  const checkedSpans = validSpans as { startByte: number; endByte: number; category: string | null }[];
  for (const [word, category] of [['int', 'type.builtin'], ['String', 'type']] as const) {
    const start = bytes.valid.indexOf(word);
    if (start < 0 || !checkedSpans.some(span => span.startByte === start && span.endByte === start + Buffer.byteLength(word) && span.category === category)) fail();
  }
  if (!Array.isArray(checkedNative.malformedIssues) || checkedNative.malformedIssues.length === 0 || checkedNative.malformedIssues.length > 256) fail();
  const delimiter = bytes.malformed.indexOf('(');
  const ends = [bytes.malformed.length, Buffer.byteLength((checkedFixtures.malformed as string).trimEnd())];
  let found = false;
  for (const issue of checkedNative.malformedIssues as unknown[]) {
    if (!keys(issue, 'endByte,kind,startByte') || (issue.kind !== 'ERROR' && issue.kind !== 'MISSING') || !boundary(bytes.malformed, issue.startByte) || !boundary(bytes.malformed, issue.endByte) || (issue.kind === 'ERROR' ? issue.endByte <= issue.startByte : issue.endByte !== issue.startByte)) fail();
    const checked = issue as { kind: 'ERROR' | 'MISSING'; startByte: number; endByte: number };
    if ((checked.kind === 'ERROR' && delimiter >= 0 && checked.startByte <= delimiter && delimiter < checked.endByte) || (checked.kind === 'MISSING' && ends.includes(checked.startByte))) found = true;
  }
  if (!found) fail();
}
