import * as assert from "assert";
import type * as vscode from "vscode";
import type { LanguageClient } from "vscode-languageclient/node";
import { DependencySourceService } from "../../../../src/features/sources/DependencySourceService";

const uri = "gvy-source://context/source/CompileStatic.java";
const token = { isCancellationRequested: false } as vscode.CancellationToken;
const position = { line: 4, character: 8 } as vscode.Position;
const source = {
  uri,
  content: "public @interface CompileStatic {}",
  languageId: "java",
  displayName: "CompileStatic.java",
  readOnly: true,
};
const details = {
  uri,
  displayName: "CompileStatic.java",
  originLabel: "Groovy 4.0.33",
  languageId: "java",
  sourceDigest: "a".repeat(64),
  contentDigest: "b".repeat(64),
  suggestedFileName: "CompileStatic.java",
  readOnly: true,
};
function setup(result: unknown) {
  const calls: unknown[][] = [];
  const client = {
    sendRequest: async (...args: unknown[]) => {
      calls.push(args);
      return result;
    },
  } as unknown as LanguageClient;
  return { service: new DependencySourceService(() => client), calls, client };
}

describe("DependencySourceService", () => {
  it("passes cancellation and content identity to the server without reading the file", async () => {
    const { service, calls } = setup(source);
    assert.deepStrictEqual(await service.content(uri, token), source);
    assert.deepStrictEqual(calls, [["groovy/sourceContent", { uri }, token]]);
  });

  it("uses the current client after a restart", async () => {
    const first = setup(source);
    const second = setup(null);
    let current = first.client;
    const dynamic = new DependencySourceService(() => current);
    assert.deepStrictEqual(await dynamic.content(uri, token), source);
    current = second.client;
    assert.strictEqual(await dynamic.content(uri, token), null);
    assert.strictEqual(first.calls.length, 1);
    assert.strictEqual(second.calls.length, 1);
  });

  for (const changed of [
    { ...source, uri: "file:///different.java" },
    { ...source, readOnly: false },
    { ...source, languageId: "javascript" },
    { ...source, content: 1 },
  ]) {
    it(
      "rejects a mismatched or malformed source reply: " +
        JSON.stringify(changed),
      async () => {
        await assert.rejects(
          setup(changed).service.content(uri, token),
          /Invalid dependency source response/,
        );
      },
    );
  }

  it("distinguishes unavailable content from a failed request", async () => {
    assert.strictEqual(await setup(null).service.content(uri, token), null);
    const expected = new Error("transport failed");
    const client = {
      sendRequest: async () => {
        throw expected;
      },
    } as unknown as LanguageClient;
    await assert.rejects(
      new DependencySourceService(() => client).content(uri, token),
      (error) => error === expected,
    );
  });

  it("preserves the exact definition ranges and cancellation token", async () => {
    const link = {
      targetUri: "gvy-source://context/source/TypeCheckingMode.java",
      targetRange: {
        start: { line: 1, character: 0 },
        end: { line: 6, character: 1 },
      },
      targetSelectionRange: {
        start: { line: 2, character: 12 },
        end: { line: 2, character: 28 },
      },
      originSelectionRange: {
        start: { line: 4, character: 2 },
        end: { line: 4, character: 18 },
      },
    };
    const { service, calls } = setup([link]);
    assert.deepStrictEqual(await service.definition(uri, position, token), [
      link,
    ]);
    assert.deepStrictEqual(calls, [
      ["groovy/sourceDefinition", { uri, position }, token],
    ]);
  });

  it("rejects links outside their declaration or into unrelated web content", async () => {
    for (const targetUri of [
      "https://example.com/source",
      "gvy-source://c/source/A.java",
    ]) {
      const link = {
        targetUri,
        targetRange: {
          start: { line: 1, character: 0 },
          end: { line: 2, character: 1 },
        },
        targetSelectionRange: {
          start: { line: 3, character: 0 },
          end: { line: 3, character: 1 },
        },
      };
      await assert.rejects(
        setup([link]).service.definition(uri, position, token),
        /Invalid dependency source definition/,
      );
    }
  });

  it("accepts only a safe suggested filename for an explicit copy", async () => {
    assert.deepStrictEqual(await setup(details).service.details(uri), details);
    for (const suggestedFileName of [
      "../Foo.java",
      "a/Foo.java",
      "a\\Foo.java",
      "Foo.java\n",
      "Foo.java\r",
      "Foo.java\0",
      ".",
      "..",
    ]) {
      await assert.rejects(
        setup({ ...details, suggestedFileName }).service.details(uri),
        /Invalid dependency source details/,
      );
    }
  });
  it("forwards the original version and cursor to explicit acquisition requests", async () => {
    const result = {
      status: "UNAVAILABLE",
      locations: [],
      reason: "NO_ATTACHMENT",
    };
    const { service, calls } = setup(result);
    const selected = {
      documentUri: "file:///Money.groovy",
      documentVersion: 7,
      position: { line: 4, character: 2 },
    };
    assert.deepStrictEqual(
      await service.resolve(selected, true, token),
      result,
    );
    assert.deepStrictEqual(
      await service.attach(selected, "file:///sources.jar", token),
      result,
    );
    assert.deepStrictEqual(calls, [
      ["groovy/sourceResolve", { ...selected, allowDownload: true }, token],
      [
        "groovy/sourceAttach",
        { ...selected, sourcesUri: "file:///sources.jar" },
        token,
      ],
    ]);
  });

  it("rejects resolution statuses that misrepresent declaration locations", async () => {
    const selected = {
      documentUri: "file:///Money.groovy",
      documentVersion: 7,
      position: { line: 4, character: 2 },
    };
    for (const result of [
      { status: "LOCATED", locations: [] },
      { status: "SUCCESS", locations: [] },
      { status: "FAILED", locations: [], message: 1 },
      { status: "UNAVAILABLE", locations: "not locations" },
    ]) {
      await assert.rejects(
        setup(result).service.resolve(selected, false, token),
        /Invalid dependency source resolution/,
      );
    }
  });
  it("requires a Boolean destination classification from the server", async () => {
    assert.strictEqual(await setup(true).service.isManaged(uri), true);
    assert.strictEqual(await setup(false).service.isManaged(uri), false);
    await assert.rejects(
      setup(null).service.isManaged(uri),
      /Invalid dependency source classification/,
    );
  });
  it("accepts a known source file without inventing declaration coordinates", async () => {
    const selected = {
      documentUri: "file:///Money.groovy",
      documentVersion: 7,
      position: { line: 4, character: 2 },
    };
    const result = {
      status: "FILE_ONLY",
      locations: [],
      fileUri: uri,
      reason: "DECLARATION_NOT_LOCATED",
    };
    assert.deepStrictEqual(
      await setup(result).service.resolve(selected, false, token),
      result,
    );
    for (const changed of [
      { ...result, fileUri: undefined },
      { ...result, fileUri: "https://example.com/source" },
      { ...result, status: "UNAVAILABLE" },
    ])
      await assert.rejects(
        setup(changed).service.resolve(selected, false, token),
        /Invalid dependency source resolution/,
      );
  });
  it("normalizes nullable optional JSON fields without accepting a file-only result without a file", async () => {
    const selected = {
      documentUri: "file:///Money.groovy",
      documentVersion: 7,
      position: { line: 4, character: 2 },
    };
    const result = {
      status: "UNAVAILABLE",
      locations: [],
      fileUri: null,
      reason: null,
      message: null,
    };
    assert.deepStrictEqual(
      await setup(result).service.resolve(selected, false, token),
      { status: "UNAVAILABLE", locations: [] },
    );
    await assert.rejects(
      setup({ ...result, status: "FILE_ONLY" }).service.resolve(
        selected,
        false,
        token,
      ),
      /Invalid dependency source resolution/,
    );
  });
});
