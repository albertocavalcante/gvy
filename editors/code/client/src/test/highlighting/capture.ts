// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

/** Independent lexical probes for the frozen Groovy corpus. Output contains no workspace paths. */
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import {
  assertFresh,
  capture,
  digest,
  engine,
  intersect,
  load,
  type Result,
} from "./textmate";

const root = resolve(__dirname, "../../../..");
export const pins = {
  corpus: "fbee329ee0d977b9d68a2debeb87dbe19b420ccc3cf9483137596db9266180f6",
  A: "8ca903345e29706c1d73e5bf57cad671b3b334fa105ef5e93137315df8c708ab",
  B: "f9708a19d8a67512a5cc929fd1fe6879f3f4e2001ce664202fe630543f6c80e9",
} as const;

// From VS Code 1.148.0 _workbench.captureSyntaxTokens, one ordered stack per
// UTF-16 unit. Equal adjacent scopes can be segmented differently by the editor.
const reference = {
  A: "de81b66c31f7497611c488a8d059547a27622594a6dc4e82a9fcf62e5ef6a437",
  B: "312040fe8ba0afa831ef42779259e6241fc4c63fa9bc96edd37809ecf1670add",
} as const;

interface Probe {
  id: string;
  startByte: number;
  endByte: number;
}
interface Fixture {
  id: string;
  source: string;
  sourceSha256: string;
  syntax: Probe[];
}
interface Suite {
  fixtures: Fixture[];
  trace: {
    fixture: string;
    edits: {
      startByte: number;
      endByte: number;
      replacement: string;
      sourceSha256: string;
      toVersion: number;
    }[];
    restoredSha256: string;
  };
}

// Only accept a classification supported across the whole anchor. The intended answer is not an input.
export function project(run: Result, start: number, end: number): string {
  const spans = intersect(run, start, end);
  const every = (scope: string) =>
    spans.length > 0 &&
    spans.every((s) =>
      s.scopes.some((t) => t === scope || t.startsWith(scope + ".")),
    );
  const exact =
    spans.length === 1 &&
    spans[0].startByte === start &&
    spans[0].endByte === end;
  const source = run.lines.find(
    (l) => l.byte <= start && end <= l.byte + Buffer.byteLength(l.text),
  );
  if (!source) throw new Error("invalid probe range");
  const text = Buffer.from(source.text)
    .subarray(start - source.byte, end - source.byte)
    .toString();
  if (every("comment")) return "comment";
  if (every("source.groovy.embedded") || every("variable.other.interpolated"))
    return "interpolation";
  if (every("string.regexp"))
    return every("constant.character.escape") ? "regex-escape" : "regex";
  if (every("string.quoted")) return "string";
  if (!exact) return "plain";
  if (every("constant.numeric")) return "number";
  if (every("keyword.control")) return "control";
  if (every("constant.other.key"))
    return every("meta.structure") ? "map-key" : "named-label";
  if (
    every("storage.type") &&
    /^(?:boolean|byte|char|short|int|long|float|double)$/.test(text)
  )
    return "primitive";
  if (every("keyword.operator")) {
    if (text === "?.") return "safe-navigation";
    if (text === "?:") return "elvis";
    if (text === "->") return "closure-arrow";
  }
  if (every("keyword.other") && (text === "package" || text === "import"))
    return text;
  if (every("storage.modifier.import") && text === "as") return "alias";
  return "plain";
}

function snapshot(run: Result, fixture: Fixture, version: number) {
  return {
    id: fixture.id,
    version,
    sha256: run.sha256,
    restart: run.restart,
    lines: run.lines.map(({ byte, text, eol, spans }) => ({
      byte,
      length: text.length,
      eol,
      spans,
    })),
    probes: fixture.syntax.map(
      ({ id, startByte, endByte }) =>
        [id, project(run, startByte, endByte)] as const,
    ),
  };
}

export function verifyReference(
  variant: "A" | "B",
  originals: Map<string, Result>,
) {
  const entries = Array.from(originals, ([id, result]) => [
    id + ".groovy",
    result.lines.flatMap((line) =>
      line.spans.flatMap((span) =>
        line.text
          .slice(span.start, span.end)
          .split("")
          .map((unit) => [unit, span.scopes.join(" ")]),
      ),
    ),
  ]);
  const sha256 = digest(Buffer.from(JSON.stringify(entries)));
  if (sha256 !== reference[variant])
    throw new Error("VS Code scope stacks differ");
  return { editorVersion: "1.148.0", sha256 };
}

export async function collect(variant: "A" | "B", grammarBytes: Buffer) {
  const expected = pins[variant];
  const originals = new Map<string, Result>();
  const input = readFileSync(
    resolve(root, "../../tools/perf/bench/corpus/highlighting.json"),
  );
  if (digest(input) !== pins.corpus)
    throw new Error("unreviewed highlight corpus");
  const suite: Suite = JSON.parse(input.toString("utf8"));
  const grammar = await load(variant, grammarBytes, expected);
  const files: ReturnType<typeof snapshot>[] = [];
  try {
    for (const fixture of suite.fixtures) {
      let bytes: Buffer = Buffer.from(fixture.source);
      if (digest(bytes) !== fixture.sourceSha256)
        throw new Error("wrong source");
      let result = capture(grammar, bytes);
      originals.set(fixture.id, result);
      files.push(snapshot(result, fixture, 1));
      if (fixture.id !== suite.trace.fixture) continue;
      for (const edit of suite.trace.edits) {
        if (digest(bytes) !== edit.sourceSha256) throw new Error("stale edit");
        bytes = Buffer.concat([
          bytes.subarray(0, edit.startByte),
          Buffer.from(edit.replacement),
          bytes.subarray(edit.endByte),
        ]);
        result = capture(grammar, bytes, result);
        assertFresh(result, capture(grammar, bytes));
        files.push(snapshot(result, fixture, edit.toVersion));
      }
      if (result.sha256 !== suite.trace.restoredSha256)
        throw new Error("undo diverged");
    }
    if (digest(grammarBytes) !== expected) throw new Error("changed grammar");
    return {
      version: 1,
      variant,
      reference: verifyReference(variant, originals),
      engine,
      grammar: expected,
      corpus: pins.corpus,
      unavailable: grammar.external,
      injections: [],
      files,
    };
  } finally {
    grammar.dispose();
  }
}

export async function both(app: string) {
  const product: { version?: unknown; commit?: unknown } = JSON.parse(
    readFileSync(resolve(app, "product.json"), "utf8"),
  );
  if (
    typeof product.version !== "string" ||
    !/^\d+\.\d+\.\d+(?:-insider)?$/.test(product.version) ||
    typeof product.commit !== "string" ||
    !/^[a-f0-9]{40}$/.test(product.commit)
  )
    throw new Error("missing editor build identity");
  const installation = { version: product.version, commit: product.commit };
  const stock = readFileSync(
    resolve(app, "extensions/groovy/syntaxes/groovy.tmLanguage.json"),
  );
  const bundled = readFileSync(
    resolve(root, "syntaxes/groovy.tmLanguage.json"),
  );
  return [await collect("A", stock), await collect("B", bundled)].map(
    (arm) => ({ ...arm, installation }),
  );
}

async function main() {
  const [, , app, ...extra] = process.argv;
  if (!app || extra.length) throw new Error("expected VS Code app root");
  process.stdout.write(JSON.stringify(await both(app)) + "\n");
}

if (require.main === module) {
  main().catch(() => {
    console.error(
      "Groovy grammar capture failed. Check the pinned editor, grammar and engine inputs.",
    );
    process.exitCode = 1;
  });
}
