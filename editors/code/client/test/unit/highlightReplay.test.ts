// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { strict as assert } from "node:assert";
import { createHash } from "node:crypto";
import { replay } from "../../src/test/highlighting/replay";

const hash = (s: string) => createHash("sha256").update(s).digest("hex");
const fixture = [{ id: "Edit", source: "abc\n" }];
function capture() {
  const commit = "a".repeat(40),
    digest = "b".repeat(64);
  const source = { commit, dirty: false };
  const launch = {
    expectedDigest: digest,
    observedDigest: digest,
    expectedSource: source,
    observedSource: source,
  };
  const request = {
    uri: "file:///Edit.groovy",
    generation: 1,
    version: 1,
    sourceHash: hash("abc\n"),
  };
  const result = { data: [0, 0, 3, 0, 0] };
  const token = {
    text: "abc",
    range: { start: { line: 0, character: 0 }, end: { line: 0, character: 3 } },
    type: "variable",
    modifiers: [],
  };
  const samples = Array.from({ length: 3 }, () => ({
    request,
    tokens: [token],
  }));
  const bindings = Array.from({ length: 3 }, (_, i) => ({
    ...request,
    clientVersion: 1,
    requestId: String(i),
    outgoingIndex: i + 2,
    responseIndex: i + 1,
    result,
  }));
  const initialize = {
    capabilities: {
      semanticTokensProvider: {
        legend: { tokenTypes: ["variable"], tokenModifiers: [] },
        full: true,
      },
    },
  };
  const sent = [
    { jsonrpc: "2.0", id: "init", method: "initialize" },
    {
      jsonrpc: "2.0",
      method: "textDocument/didOpen",
      params: {
        textDocument: {
          uri: request.uri,
          languageId: "groovy",
          version: 1,
          text: "abc\n",
        },
      },
    },
    ...bindings.map((binding) => ({
      jsonrpc: "2.0",
      id: binding.requestId,
      method: "textDocument/semanticTokens/full",
      params: { textDocument: { uri: request.uri } },
    })),
    {
      jsonrpc: "2.0",
      method: "textDocument/didClose",
      params: { textDocument: { uri: request.uri } },
    },
  ];
  const received = [
    { jsonrpc: "2.0", id: "init", result: initialize },
    ...bindings.map((binding) => ({
      jsonrpc: "2.0",
      id: binding.requestId,
      result,
    })),
  ];
  const stream = (messages: unknown[], eof: boolean) => {
    const bytes = Buffer.concat(
      messages.map((message) => {
        const body = Buffer.from(JSON.stringify(message));
        return Buffer.concat([
          Buffer.from(`Content-Length: ${body.length}\r\n\r\n`),
          body,
        ]);
      }),
    );
    return {
      prefixBase64: bytes.toString("base64"),
      retainedBytes: bytes.length,
      transferredBytes: bytes.length,
      inFlightOperations: 0,
      gaps: [] as string[],
      endOfInputObserved: eof,
    };
  };
  return {
    version: 1,
    session: "original",
    audited: true,
    observations: [{ case: "Edit", first: 0, settled: 1, confirmation: 2 }],
    samples,
    wire: {
      received: stream(received, true),
      transmitted: stream(sent, false),
    },
    evidence: {
      launch: { before: launch, afterStart: launch },
      runtimeFacts: { build: { commit, dirty: false } },
      initialize,
      bindings,
    },
  };
}

describe("highlight replay", () => {
  it("extracts settled data bound to the source and launch", () => {
    assert.deepEqual(replay(capture(), fixture).files.Edit, [0, 0, 3, 0, 0]);
  });
  it("rejects invented bindings backed by empty streams", () => {
    const value = capture();
    value.wire.received.prefixBase64 = "";
    value.wire.received.retainedBytes = 0;
    value.wire.received.transferredBytes = 0;
    assert.throws(() => replay(value, fixture));
  });
  it("rejects wire mutations even when projected bindings are unchanged", () => {
    for (const [side, from, to] of [
      [
        "transmitted",
        "textDocument/semanticTokens/full",
        "textDocument/semanticTokens/fool",
      ],
      ["transmitted", "abc\\n", "xbc\\n"],
      ["received", '"data":[0,0,3,0,0]', '"data":[0,0,2,0,0]'],
      ["received", '"tokenTypes":["variable"]', '"tokenTypes":["function"]'],
      ["received", "Content-Length:", "Content-Lengtx:"],
    ] as const) {
      const value = capture();
      const stream = value.wire[side];
      const original = Buffer.from(stream.prefixBase64, "base64").toString(
        "utf8",
      );
      assert.ok(original.includes(from));
      const changed = original.replace(from, to);
      stream.prefixBase64 = Buffer.from(changed).toString("base64");
      assert.throws(() => replay(value, fixture));
    }
    const noncanonical = capture();
    noncanonical.wire.received.prefixBase64 += "!";
    assert.throws(() => replay(noncanonical, fixture));
  });
  it("rejects stale, malformed and mismatched evidence", () => {
    const mutations: Array<(x: ReturnType<typeof capture>) => void> = [
      (x) => {
        x.audited = false;
      },
      (x) => {
        x.evidence.bindings[1].sourceHash = "0".repeat(64);
      },
      (x) => {
        x.evidence.bindings[2].result = { data: [0, 0, 2, 0, 0] };
      },
      (x) => {
        x.evidence.bindings[1].result = { data: [0, 0, 4, 0, 0] };
      },
      (x) => {
        x.evidence.launch.afterStart.observedDigest = "0".repeat(64);
      },
    ];
    for (const mutate of mutations) {
      const value = capture();
      mutate(value);
      assert.throws(() => replay(value, fixture));
    }
  });
});
