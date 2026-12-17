// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { strict as assert } from "node:assert";
import {
  mappingDelta,
  background,
  rgb,
  confirm,
  witnessed,
  stable,
  mapping,
  type Ticket,
} from "../../src/test/highlighting/overlay";

const ticket: Ticket = {
  id: "Invoice",
  uri: "file:///case/Invoice.groovy",
  hash: "ab",
  variant: "E",
  generation: 2,
  version: 1,
};
const response = { ...ticket, started: 4, completed: 6, words: 10 };
const style = (color: string) => ({
  color,
  fontStyle: "normal",
  fontWeight: "400",
});
const row = (color: string) => Array.from({ length: 26 }, () => style(color));
const name = "class Invoice {\n    final BigDecimal price = 12.50G";
const fixture = { id: "Invoice", source: name };
const blue = "rgb(156, 220, 254)";
const cyan = "rgb(79, 193, 255)";
const green = "rgb(78, 201, 176)";
const syntax = [row("rgb(86, 156, 214)"), row(blue)];
const overlay = [
  syntax[0],
  [...row(blue).slice(0, 21), ...row(cyan).slice(0, 5)],
];
describe("real editor overlay evidence", () => {
  it("matches the three measured editor backgrounds including Dark 2026", () => {
    assert.deepEqual(background.map(rgb), [
      "rgb(30, 30, 30)",
      "rgb(255, 255, 255)",
      "rgb(18, 19, 20)",
    ]);
  });
  it("requires successful delivery for this particular view before paint can count", () => {
    confirm(ticket, response, 10);
    for (const r of [
      undefined,
      { ...response, uri: "file:///Edit.groovy" },
      { ...response, generation: 1 },
      { ...response, version: 2 },
      { ...response, hash: "ba" },
      { ...response, variant: "C" as const },
      { ...response, words: 0 },
      { ...response, completed: undefined },
      { ...response, completed: 3 },
      { ...response, completed: NaN },
    ])
      assert.throws(() => confirm(ticket, r, 10), /delivery/);
    assert.throws(
      () => confirm({ ...ticket, variant: "A" }, response, 0),
      /delivery/,
    );
    confirm({ ...ticket, variant: "B" }, undefined, 0);
  });
  it("rejects the missed Invoice overlay, wrong grammar, blank startup and a partially colored semantic name", () => {
    const screen = (
      variant: "A" | "B" | "E",
      view: typeof syntax,
      control?: typeof syntax,
    ) => witnessed(fixture, variant, "Dark+", view, control);
    assert.ok(screen("B", syntax));
    assert.ok(!screen("A", syntax));
    assert.ok(!screen("B", [row(blue), row(blue)]));
    assert.ok(!screen("E", syntax, syntax));
    assert.ok(!screen("E", overlay, overlay));
    assert.ok(!screen("E", [syntax[0], row(green)], syntax));
    assert.ok(screen("E", overlay, syntax));
    assert.ok(
      !screen(
        "E",
        [overlay[0], [...overlay[1].slice(0, 25), style(blue)]],
        syntax,
      ),
    );
  });
  it("requires different frame times and equal paint across the entire source", () => {
    const first = { time: 1, paint: syntax };
    const second = { ...first, time: 2 };
    const third = { ...first, time: 3 };
    assert.ok(stable([first, second, third]));
    assert.ok(!stable([first, second]));
    assert.ok(!stable([first, second, second]));
    assert.ok(!stable([second, first, third]));
    assert.ok(!stable([first, second, { ...third, paint: overlay }]));
  });
  it("counts changes outside a complete declaration and retains ambiguous controls", () => {
    const example = {
      id: "Edit",
      source: "😀 me xy xy",
      roles: [
        { id: "m", startByte: 5, endByte: 7 },
        { id: "d", startByte: 8, endByte: 10 },
        { id: "r", startByte: 11, endByte: 13 },
      ],
      style: { method: "m", declaration: "d", reference: "r" },
    };
    const paints = (text: string) => [text.split("").map(style)];
    const base = paints("aa bB bb cc");
    const corrected = paints("aa bb cc cc");
    const report = mappingDelta(example, base, corrected);
    assert.equal(report.changed, 3);
    assert.equal(report.outside, 1);
    assert.equal(report.current?.method, null);
    assert.equal(report.narrow?.declaration?.color, "c");
    assert.equal(report.narrow?.reference?.color, "c");
    assert.equal(report.narrow?.method?.color, "b");
  });
  it("isolates the two Groovy fallbacks without changing the input or other rules", () => {
    const wide = {
      "*.declaration": ["entity.name.function.definition"],
      "*.definition": ["entity.name.function.definition"],
      method: ["keep"],
    };
    const input = [
      { language: "groovy", scopes: wide },
      { language: "jenkinsfile", scopes: { method: ["wrong"] } },
    ];
    assert.deepEqual(mapping(input, "E"), { method: ["keep"] });
    assert.deepEqual(mapping(input, "D"), wide);
    assert.equal(mapping(input, "A"), undefined);
    assert.throws(() => mapping(input.slice(1), "C"));
    assert.throws(() => mapping([...input, input[0]], "C"));
    assert.throws(() => mapping([{ language: "groovy", scopes: {} }], "E"));
  });
});
