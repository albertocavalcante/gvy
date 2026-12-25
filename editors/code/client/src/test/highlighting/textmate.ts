// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

/** Test-only TextMate reader for reviewed grammars. Never execute the input as Groovy. */
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import * as onig from "vscode-oniguruma";
import * as tm from "vscode-textmate";

export const engine = {
  textmate: "9d6368b32205de5dc833f337f9c173e2c66b1c5629e088e15aea019ad12f367a",
  oniguruma: "d49f2bfcbffca8732aac82fb84db5aab2521bcf0acb612f27454dc75cab85b82",
  wasm: "76ebc1f0d87b2e7449a45ff3cd1a1546a9f05f54bdac44ee03e8a2b8348897be",
} as const;

export function digest(bytes: Buffer): string {
  return createHash("sha256").update(bytes).digest("hex");
}

function decode(bytes: Buffer): string {
  return new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(
    bytes,
  );
}

function checked(name: string, expected: string): Buffer {
  const data = readFileSync(require.resolve(name));
  if (digest(data) !== expected)
    throw new Error("TextMate engine identity changed");
  return data;
}

export type Tokenizer = Pick<tm.IGrammar, "tokenizeLine">;
type Loaded = Tokenizer & { dispose(): void; external: string[] };

export async function load(
  variant: "A" | "B",
  bytes: Buffer,
  expected: string,
): Promise<Loaded> {
  if (bytes.length > 1024 * 1024 || digest(bytes) !== expected)
    throw new Error("grammar identity changed");
  checked("vscode-textmate", engine.textmate);
  checked("vscode-oniguruma", engine.oniguruma);
  await onig.loadWASM(
    checked("vscode-oniguruma/release/onig.wasm", engine.wasm),
  );
  const raw = tm.parseRawGrammar(decode(bytes), "groovy.tmLanguage.json");
  if (raw.scopeName !== "source.groovy") throw new Error("wrong grammar scope");
  const external: string[] = [];
  const registry = new tm.Registry({
    onigLib: Promise.resolve({
      createOnigScanner: (patterns) => new onig.OnigScanner(patterns),
      createOnigString: (s) => new onig.OnigString(s),
    }),
    getInjections: () => [],
    loadGrammar: async (scope) => {
      if (scope === raw.scopeName) return raw;
      // No built-in extension contributes this optional scope in the reference editor.
      if (variant === "A" && scope === "text.html.javadoc") {
        external.push(scope);
        return null;
      }
      throw new Error("undeclared grammar include");
    },
  });
  try {
    const grammar = await registry.loadGrammar(raw.scopeName);
    if (!grammar) throw new Error("missing grammar");
    return {
      tokenizeLine: grammar.tokenizeLine.bind(grammar),
      external,
      dispose: () => registry.dispose(),
    };
  } catch (error) {
    registry.dispose();
    throw error;
  }
}

interface Line {
  text: string;
  byte: number;
  eol: string;
}

export interface Span {
  start: number;
  end: number;
  startByte: number;
  endByte: number;
  scopes: string[];
}

type Scanned = Line & { spans: Span[] };

export interface Result {
  sha256: string;
  lines: Scanned[];
  restart: number;
}

const histories = new WeakMap<
  Result,
  { grammar: Tokenizer; states: tm.StateStack[] }
>();

export function split(source: Buffer): Line[] {
  if (source.length > 64 * 1024) throw new Error("source limit");
  const value = decode(source);
  const lines: Line[] = [];
  let offset = 0;
  let byte = 0;
  for (const match of value.matchAll(/\r\n|\n|\r/g)) {
    const text = value.slice(offset, match.index);
    const eol = match[0];
    lines.push({ text, eol, byte });
    byte += Buffer.byteLength(text) + eol.length;
    offset = match.index + eol.length;
  }
  lines.push({ text: value.slice(offset), eol: "", byte });
  return lines;
}

function boundaries(line: Line): Map<number, number> {
  const offsets = new Map([[0, line.byte]]);
  let column = 0,
    byte = line.byte;
  for (const scalar of line.text) {
    column += scalar.length;
    byte += Buffer.byteLength(scalar);
    offsets.set(column, byte);
  }
  return offsets;
}

function spansFor(line: Line, tokens: tm.IToken[]): Span[] {
  const offsets = boundaries(line);
  const spans: Span[] = [];
  let cursor = 0;
  for (const { startIndex: start, endIndex, scopes } of tokens) {
    // TextMate appends one synthetic newline, including on the last line.
    if (
      !Number.isSafeInteger(endIndex) ||
      start !== cursor ||
      endIndex <= start ||
      endIndex > line.text.length + 1 ||
      scopes[0] !== "source.groovy"
    ) {
      throw new Error("invalid token coverage");
    }
    cursor = endIndex;
    const end = Math.min(endIndex, line.text.length);
    if (start === end) continue;
    const startByte = offsets.get(start),
      endByte = offsets.get(end);
    if (startByte === undefined || endByte === undefined)
      throw new Error("invalid scalar boundary");
    spans.push({ start, end, startByte, endByte, scopes: [...scopes] });
  }
  if (cursor < line.text.length) throw new Error("partial token coverage");
  return spans;
}

export function capture(
  grammar: Tokenizer,
  data: Buffer,
  previous?: Result,
): Result {
  const sha256 = digest(data);
  const input = split(data);
  const history = previous && histories.get(previous);
  if (previous && history?.grammar !== grammar)
    throw new Error("wrong registry");
  let restart = 0;
  while (
    previous &&
    restart < input.length &&
    input[restart].text === previous.lines[restart]?.text &&
    input[restart].eol === previous.lines[restart].eol
  )
    restart++;
  const lines = previous?.lines.slice(0, restart) ?? [];
  const states = history?.states.slice(0, restart) ?? [];
  for (const line of input.slice(restart)) {
    const result = grammar.tokenizeLine(
      line.text,
      states.at(-1) ?? tm.INITIAL,
      1000,
    );
    if (result.stoppedEarly) throw new Error("early termination");
    lines.push({ ...line, spans: spansFor(line, result.tokens) });
    states.push(result.ruleStack);
  }
  // A later edit must never reuse a caller-mutated prefix with the old parser state.
  for (const line of lines.slice(restart)) {
    for (const span of line.spans) {
      Object.freeze(span.scopes);
      Object.freeze(span);
    }
    Object.freeze(line.spans);
    Object.freeze(line);
  }
  Object.freeze(lines);
  const result = Object.freeze({ sha256, lines, restart });
  histories.set(result, { grammar, states });
  validate(result, data);
  return result;
}

export function validate(result: Result, data: Buffer): void {
  if (result.sha256 !== digest(data))
    throw new Error("changed source identity");
  const input = split(data);
  if (input.length !== result.lines.length)
    throw new Error("invalid line coverage");
  for (const [i, line] of result.lines.entries()) {
    const original = input[i];
    if (
      line.byte !== original.byte ||
      line.text !== original.text ||
      line.eol !== original.eol
    )
      throw new Error("changed source line");
    const offsets = boundaries(line);
    let cursor = 0;
    for (const span of line.spans) {
      if (
        span.start !== cursor ||
        span.end <= span.start ||
        offsets.get(span.start) !== span.startByte ||
        offsets.get(span.end) !== span.endByte ||
        span.scopes[0] !== "source.groovy"
      )
        throw new Error("invalid span coverage");
      cursor = span.end;
    }
    if (cursor !== line.text.length) throw new Error("partial line coverage");
  }
}

export function assertFresh(edited: Result, cold: Result): void {
  const left = histories.get(edited),
    right = histories.get(cold);
  if (
    !left ||
    !right ||
    cold.restart !== 0 ||
    left.grammar !== right.grammar ||
    edited.sha256 !== cold.sha256 ||
    JSON.stringify(edited.lines) !== JSON.stringify(cold.lines) ||
    !left.states.every((state, i) => state.equals(right.states[i]))
  )
    throw new Error("edited state diverged from fresh tokenization");
}

export function intersect(result: Result, start: number, end: number): Span[] {
  const line = result.lines.find(
    (l) => l.byte <= start && end <= l.byte + Buffer.byteLength(l.text),
  );
  if (!line || start >= end) throw new Error("invalid probe range");
  const offsets = new Set(boundaries(line).values());
  if (!offsets.has(start) || !offsets.has(end))
    throw new Error("invalid probe range");
  return line.spans.filter((s) => s.startByte < end && s.endByte > start);
}
