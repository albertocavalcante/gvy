// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { strict as assert } from "node:assert";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { INITIAL } from "vscode-textmate";
import {
  assertFresh,
  capture,
  load,
  split,
  validate,
  type Tokenizer,
} from "../../src/test/highlighting/textmate";
import {
  collect,
  pins,
  project,
  verifyReference,
} from "../../src/test/highlighting/capture";

const root = resolve(__dirname, "../../..");
const bytes = readFileSync(resolve(root, "syntaxes/groovy.tmLanguage.json"));

describe("isolated Groovy highlighting", function () {
  this.timeout(15000);
  it("refuses wrong identities and undeclared external grammar includes", async () => {
    await assert.rejects(
      load("B", Buffer.concat([bytes, Buffer.of(32)]), pins.B),
      /grammar identity/,
    );
    const unknown = Buffer.from(
      JSON.stringify({
        scopeName: "source.groovy",
        patterns: [{ include: "source.other" }],
        repository: {},
      }),
    );
    await assert.rejects(
      load("B", unknown, createHash("sha256").update(unknown).digest("hex")),
      /include/,
    );
  });

  it("preserves source bytes, logical line ends and scalar offsets", async () => {
    const data = Buffer.from("\uFEFF\t😀a\u0301 \r\n\r// x\n");
    assert.deepEqual(
      split(data).map((l) => [l.byte, l.text, l.eol]),
      [
        [0, "\uFEFF\t😀a\u0301 ", "\r\n"],
        [14, "", "\r"],
        [15, "// x", "\n"],
        [20, "", ""],
      ],
    );
    assert.throws(() => split(Buffer.of(0xc0, 0x80)), {
      code: "ERR_ENCODING_INVALID_ENCODED_DATA",
    });
    const grammar = await load("B", bytes, pins.B);
    try {
      const output = capture(grammar, data);
      validate(output, data);
      assert.equal(output.lines[0].spans.at(-1)?.endByte, 12);
      assert.equal(output.lines[0].spans.at(-1)?.end, 7);
      assert.throws(() => validate(output, Buffer.from("same?")), /source/);
      assert.throws(() => project(output, 12, 13), /range/);
      assert.throws(() => project(output, 5, 7), /range/);
    } finally {
      grammar.dispose();
    }
  });

  it("rejects partial work, gaps and a split surrogate", () => {
    const source = Buffer.from("😀x");
    const fake = (first: number, last: number, early = false): Tokenizer => ({
      tokenizeLine: () => ({
        fonts: [],
        ruleStack: INITIAL,
        stoppedEarly: early,
        tokens: [
          { startIndex: first, endIndex: last, scopes: ["source.groovy"] },
        ],
      }),
    });
    assert.throws(() => capture(fake(0, 3, true), source), /early/);
    for (const [start, end] of [
      [1, 3],
      [0, 1],
      [0, 2],
      [0, 5],
    ]) {
      assert.throws(
        () => capture(fake(start, end), source),
        /coverage|boundary/,
      );
    }
  });

  it("carries state from a valid prefix, recomputes the suffix and agrees with a cold read", async () => {
    const grammar = await load("B", bytes, pins.B);
    try {
      const before = Buffer.from(
        "def a = 1\n/* open\nreturn 1\n*/\nreturn 2\n",
      );
      const after = Buffer.from(
        "def a = 1\n/* closed */\nreturn 1\n*/\nreturn 2\n",
      );
      const previous = capture(grammar, before);
      const edited = capture(grammar, after, previous);
      const cold = capture(grammar, after);
      assert.equal(edited.restart, 1);
      assertFresh(edited, cold);
      assert.throws(() => assertFresh(edited, edited), /diverged/);
      assert.throws(
        () => previous.lines[0].spans[0].scopes.push("other"),
        TypeError,
      );
      assert.throws(
        () => verifyReference("A", new Map([["Edit", edited]])),
        /stacks/,
      );
      assert.notDeepEqual(edited.lines[2].spans, previous.lines[2].spans);
      assert.deepEqual(edited.lines, cold.lines);
      assert.deepEqual(capture(grammar, before, edited).lines, previous.lines);
      const other = await load("B", bytes, pins.B);
      try {
        assert.throws(() => capture(other, after, previous), /registry/);
      } finally {
        other.dispose();
      }
    } finally {
      grammar.dispose();
    }
  });

  it("checks a multiline interpolation edit against fresh states through the last number", async () => {
    const grammar = await load("B", bytes, pins.B);
    try {
      const before =
        'def a = 6 / 2\ndef b = /a\\/b/\ndef c = """hello\n${outer("${inner}")}\nend"""\ndef n = 12.50G\n';
      const source = Buffer.from(before);
      const original = capture(grammar, source);
      assert.ok(
        original.lines[0].spans
          .find((span) => span.start === 10)
          ?.scopes.includes("keyword.operator.arithmetic.groovy"),
      );
      const inner = before.indexOf("inner");
      assert.equal(project(original, inner, inner + 5), "interpolation");
      const end = before.indexOf("12.50G");
      assert.equal(project(original, end, end + 6), "number");
      const changed = Buffer.from(before.replace('end"""', "end"));
      const partial = capture(grammar, changed, original);
      assert.equal(partial.restart, 4);
      assert.notDeepEqual(partial.lines[5].spans, original.lines[5].spans);
      assertFresh(partial, capture(grammar, changed));
      assertFresh(capture(grammar, source, partial), original);
    } finally {
      grammar.dispose();
    }
  });

  it("projects measured scopes without receiving desired categories", async () => {
    const grammar = await load("B", bytes, pins.B);
    try {
      const data = Buffer.from("def n = 12.50G\n// return\n");
      const run = capture(grammar, data);
      assert.equal(project(run, 8, 14), "number");
      assert.equal(project(run, 15, 24), "comment");
      assert.equal(project(run, 0, 14), "plain");
      assert.throws(() => project(run, 0, 24), /range/);
    } finally {
      grammar.dispose();
    }
  });

  it("captures all reviewed cases, including the partial edit and exact undo", async () => {
    const report = await collect("B", bytes);
    assert.equal(report.files.length, 9);
    assert.equal(
      report.files.filter((f) => f.version === 1).flatMap((f) => f.probes)
        .length,
      26,
    );
    const edit = report.files.filter((f) => f.id === "Edit");
    assert.deepEqual(
      edit.map((f) => f.version),
      [1, 2, 3],
    );
    assert.equal(edit[0].sha256, edit[2].sha256);
    assert.notEqual(edit[0].sha256, edit[1].sha256);
    assert.deepEqual(edit[0].lines, edit[2].lines);
    assert.ok(!JSON.stringify(report).includes(root));
  });
});
