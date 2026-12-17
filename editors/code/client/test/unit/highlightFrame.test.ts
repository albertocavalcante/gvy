// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { strict as assert } from "node:assert";
import { styles, type Frame } from "../../src/test/highlighting/frame";

const style = { color: "rgb(1, 2, 3)", fontStyle: "normal", fontWeight: "400" };
function frame(): Frame {
  return {
    time: 1,
    background: "rgb(30, 30, 30)",
    uri: "file:///sample.groovy",
    lines: [
      { number: 1, visible: true, runs: [{ text: "a\u00a0😀", ...style }] },
      { number: 2, visible: true, runs: [] },
    ],
  };
}
describe("highlight frame", () => {
  it("preserves UTF-16 and matches rendered spaces without changing literal NBSP", () => {
    assert.deepEqual(styles(frame(), "a 😀\n"), [
      [style, style, style, style],
      [],
    ]);
    assert.deepEqual(styles(frame(), "a\u00a0😀\n"), [
      [style, style, style, style],
      [],
    ]);
    assert.throws(() => styles(frame(), "aX😀\n"));
  });
  it("rejects missing, reordered, clipped and incomplete rows", () => {
    for (const mutate of [
      (f: Frame) => {
        f.lines.pop();
      },
      (f: Frame) => {
        f.lines[0].number = 2;
      },
      (f: Frame) => {
        f.lines[0].visible = false;
      },
      (f: Frame) => {
        f.lines[0].runs[0].text = "a";
      },
    ]) {
      const f = frame();
      mutate(f);
      assert.throws(() => styles(f, "a 😀\n"));
    }
  });
  it("rejects unsupported tabs, invalid styles, and surrogate splits", () => {
    assert.throws(() => styles(frame(), "a\t😀\n"));
    const bad = frame();
    bad.lines[0].runs[0].color = "";
    assert.throws(() => styles(bad, "a 😀\n"));
    const split = frame();
    split.lines[0].runs = [
      { text: "a\u00a0\ud83d", ...style },
      { text: "\ude00", ...style },
    ];
    assert.throws(() => styles(split, "a 😀\n"));
  });
});
