// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { strict as assert } from "node:assert";
import { type Frame, styles } from "../../src/test/highlighting/frame";
import {
  paintTheme,
  compareStyles,
  checkView,
  packageMapping,
} from "../../src/test/highlighting/paint";
import { fixtureUri, readSeries } from "../../src/test/highlighting/render";

describe("Live Groovy paint", () => {
  it("uses editor URI escaping for macOS fixture paths, including literal plus and percent", () => {
    const path = "/private/tmp/a+b/é A#%2B()!'*/Edit.groovy";
    assert.equal(
      fixtureUri(path),
      "file:///private/tmp/a%2Bb/%C3%A9%20A%23%252B%28%29%21%27%2A/Edit.groovy",
    );
    assert.notEqual(fixtureUri("/a+b"), fixtureUri("/a%2Bb"));
    assert.notEqual(fixtureUri("/a+b"), fixtureUri("/a b"));
  });
  const uri = "file:///test/Edit.groovy";
  const fixture = { id: "Edit", source: "class Edit {\n\n        return" };
  const method = "rgb(220, 220, 170)";
  const keyword = "rgb(86, 156, 214)";
  const frame = (time: number, color = keyword): Frame => ({
    uri,
    time,
    background: "rgb(30, 30, 30)",
    lines: fixture.source.split("\n").map((text, i) => ({
      number: i + 1,
      visible: true,
      runs: [
        {
          text,
          color: i === 2 ? color : keyword,
          fontWeight: "400",
          fontStyle: "normal",
        },
      ],
    })),
  });
  const control = styles(frame(0, method), fixture.source);
  const capture = (frames: Frame[]) =>
    readSeries(
      { fixture, variant: "C", theme: "Dark+", uri, control },
      async () => {
        const next = frames.shift();
        if (!next) throw Error("exhausted");
        return next;
      },
      () => {},
      async () => {},
    );
  it("only accepts explicit calibrated Groovy-first paint requests", () => {
    assert.equal(paintTheme("groovy", []), undefined);
    for (const theme of ["Dark+", "Light+", "Dark 2026"])
      assert.equal(paintTheme("groovy", ["--paint", theme]), theme);
    for (const args of [
      ["--paint"],
      ["Dark+"],
      ["--paint", "unknown"],
      ["--paint", "Dark+", "extra"],
    ])
      assert.throws(() => paintTheme("groovy", args));
    assert.throws(() => paintTheme("reopen", ["--paint", "Dark+"]));
  });
  it("rejects a different URI, generation, language source or receipt", () => {
    const expected = {
      id: "Edit",
      uri,
      hash: "abc",
      generation: 1,
      version: 1,
    };
    checkView(expected, expected);
    for (const change of [
      { uri: uri + "2" },
      { id: "Query" },
      { hash: "wrong" },
      { version: 2 },
      { generation: 0 },
      { delivery: {} },
    ])
      assert.throws(() => checkView(expected, { ...expected, ...change }));
  });
  it("rejects unscoped fallbacks and injections that the control would omit", () => {
    const grammar = {
      language: "groovy",
      scopeName: "source.groovy",
      path: "./syntaxes/groovy.tmLanguage.json",
    };
    const scopes = {
      language: "groovy",
      scopes: { parameter: ["variable.parameter"] },
    };
    const grammarWithExtraRules = {
      ...grammar,
      embeddedLanguages: { "meta.embedded": "javascript" },
    };
    const injection = {
      language: "other",
      scopeName: "unknown",
      path: "extra",
      injectTo: ["source.groovy"],
    };
    for (const grammars of [[grammarWithExtraRules], [grammar, injection]])
      assert.throws(() =>
        packageMapping({ grammars, semanticTokenScopes: [scopes] }),
      );
    assert.throws(() =>
      packageMapping({
        grammars: [grammar],
        semanticTokenScopes: [scopes, { ...scopes, language: "" }],
      }),
    );
  });
  it("binds the package to one known grammar and Groovy mapping", () => {
    const grammar = {
      language: "groovy",
      scopeName: "source.groovy",
      path: "./syntaxes/groovy.tmLanguage.json",
    };
    const scopes = {
      language: "groovy",
      scopes: { parameter: ["variable.parameter"] },
    };
    const actual = { grammars: [grammar], semanticTokenScopes: [scopes] };
    const aliases = ["jenkinsfile", "gdsl"].map((language) => ({
      ...grammar,
      language,
    }));
    assert.equal(
      packageMapping({ ...actual, grammars: [grammar, ...aliases] }),
      packageMapping(actual),
    );
    assert.match(packageMapping(actual), /^[a-f0-9]{64}$/);
    assert.notEqual(
      packageMapping(actual),
      packageMapping({
        ...actual,
        semanticTokenScopes: [{ ...scopes, scopes: {} }],
      }),
    );
    for (const grammars of [
      [],
      [grammar, grammar],
      [{ ...grammar, path: "./other" }],
      [grammar, { ...grammar, language: "other" }],
      [grammar, { ...aliases[0], path: "./different" }],
      [grammar, aliases[0], aliases[0]],
    ])
      assert.throws(() => packageMapping({ ...actual, grammars }));
    assert.throws(() => packageMapping({ ...actual, semanticTokenScopes: [] }));
  });
  it("does not accept stale, incomplete, lexical-only or nonconsecutive evidence", async () => {
    await assert.rejects(
      capture([{ ...frame(1), uri: "file:///other" }]),
      /document/,
    );
    await assert.rejects(capture([{ ...frame(1), lines: [] }]), /incomplete/);
    await assert.rejects(
      capture([frame(1, method), frame(2, method), frame(3, method)]),
      /exhausted/,
    );
    await assert.rejects(
      capture([frame(1), frame(2), frame(3, method), frame(4)]),
      /exhausted/,
    );
    await assert.rejects(
      capture([
        frame(1),
        frame(2),
        { ...frame(3), background: "white" },
        frame(4),
      ]),
      /exhausted/,
    );
    await assert.rejects(capture([frame(1), frame(1), frame(1)]), /exhausted/);
    const final = frame(6);
    Object.assign(final.lines[0].runs[0], { uri });
    const result = await capture([
      frame(1),
      frame(2),
      frame(3, method),
      frame(4),
      frame(5),
      final,
    ]);
    assert.deepEqual(
      result.map((f) => f.time),
      [4, 5, 6],
    );
    assert(!JSON.stringify(result).includes(uri));
  });
  it("preserves a single differing UTF-16 position despite different run boundaries", () => {
    const a = frame(1),
      b = frame(2);
    const run = b.lines[0].runs[0];
    b.lines[0].runs = [
      { ...run, text: run.text.slice(0, 6) },
      { ...run, text: run.text[6] },
      { ...run, text: run.text.slice(7) },
    ];
    const live = styles(a, fixture.source);
    assert.deepEqual(compareStyles(live, styles(b, fixture.source)), {
      units: 26,
      differences: [],
    });
    b.lines[0].runs[1].fontStyle = "italic";
    const replay = styles(b, fixture.source);
    assert.deepEqual(compareStyles(live, replay).differences, [
      { line: 0, column: 6, live: live[0][6], replay: replay[0][6] },
    ]);
    assert.throws(() => compareStyles(live, replay.slice(1)));
    assert.throws(() => compareStyles(live, [[], ...replay.slice(1)]));
  });
});
