import * as assert from "assert";
import { readFileSync } from "fs";
import * as path from "path";
import type * as vscode from "vscode";
import proxyquire from "proxyquire";
import * as sinon from "sinon";

const uri = (value: string) => ({
  scheme: value.split(":")[0],
  toString: () => value,
});
const originalUri = "file:///workspace/Money.groovy";
const token = {
  isCancellationRequested: false,
  onCancellationRequested: () => ({ dispose() {} }),
};
const unavailable = { status: "UNAVAILABLE", locations: [] };

function setup() {
  const disposable = { dispose() {} };
  const commands = new Map<string, () => Promise<void>>();
  const calls: Array<{ method: string; args: unknown[] }> = [];
  const document = {
    uri: uri(originalUri),
    languageId: "groovy",
    version: 7,
    isClosed: false,
    isDirty: false,
    getText: () => "edited source text",
  };
  const state = {
    documents: [document],
    editor: { document, selection: { active: { line: 3, character: 5 } } },
    openDialog: async () => [uri("file:///sources/groovy-sources.jar")],
    saveDialog: async () => uri("file:///workspace/Copied.groovy"),
    resolve: async (): Promise<{
      status: string;
      locations: unknown[];
      fileUri?: string;
      message?: string;
    }> => unavailable,
    info: async (...args: unknown[]) => {
      calls.push({ method: "info", args });
      return undefined as string | undefined;
    },
    isManaged: false,
    activation: async (): Promise<void> => {},
    onCancel: () => {},
    cancelProgress: () => {},
    started: () => {},
    experimental: { groovySourceBrowser: { version: 1 } },
  };
  const content = new Map<string, vscode.TextDocumentContentProvider>();
  const definitions: Array<{
    selector: unknown;
    provider: vscode.DefinitionProvider;
  }> = [];
  const service = {
    async content(...args: unknown[]) {
      calls.push({ method: "content", args });
      return { content: "original source" };
    },
    async definition(...args: unknown[]) {
      calls.push({ method: "definition", args });
      return [];
    },
    async isManaged(value: string) {
      calls.push({ method: "isManaged", args: [value] });
      return state.isManaged;
    },
    async details(value: string) {
      calls.push({ method: "details", args: [value] });
      return value === originalUri
        ? {
            suggestedFileName: "Money.groovy",
            displayName: "Money.groovy",
            originLabel: "Bundled groovy",
            sourceDigest: "a".repeat(64),
            contextLabel: "/workspace/Money.groovy",
          }
        : null;
    },
    async resolve(...args: unknown[]) {
      calls.push({ method: "resolve", args });
      return state.resolve();
    },
    async attach(...args: unknown[]) {
      calls.push({ method: "attach", args });
      return unavailable;
    },
  };
  const module = proxyquire.noCallThru()(
    "../../../../src/features/sources/index",
    {
      vscode: {
        CancellationError: class CancellationError extends Error {},
        CancellationTokenSource: class {
          token = { isCancellationRequested: false };
          cancel() {
            this.token.isCancellationRequested = true;
            state.onCancel();
          }
          dispose() {}
        },
        ProgressLocation: { Notification: 1 },
        Uri: {
          parse: uri,
          joinPath: () => uri("file:///workspace/Money.groovy"),
        },
        Range: class {},
        workspace: {
          get textDocuments() {
            return state.documents;
          },
          workspaceFolders: [{ uri: uri("file:///workspace") }],
          registerTextDocumentContentProvider: (
            scheme: string,
            provider: vscode.TextDocumentContentProvider,
          ) => {
            content.set(scheme, provider);
            return disposable;
          },
          fs: {
            writeFile: async (...args: unknown[]) => {
              calls.push({ method: "write", args });
            },
          },
        },
        languages: {
          registerDefinitionProvider: (
            selector: unknown,
            provider: vscode.DefinitionProvider,
          ) => {
            definitions.push({ selector, provider });
            return disposable;
          },
        },
        commands: {
          registerCommand: (name: string, callback: () => Promise<void>) => {
            commands.set(name, callback);
            return disposable;
          },
          executeCommand: async (...args: unknown[]) => {
            calls.push({ method: "execute", args });
          },
        },
        window: {
          get activeTextEditor() {
            return state.editor;
          },
          withProgress: async (
            _options: unknown,
            run: (progress: unknown, token: unknown) => Promise<void>,
          ) => {
            calls.push({ method: "progress", args: [] });
            return run(
              {},
              {
                onCancellationRequested: (listener: () => void) => {
                  state.cancelProgress = listener;
                  return disposable;
                },
              },
            );
          },
          showOpenDialog: () => state.openDialog(),
          showSaveDialog: () => state.saveDialog(),
          showInformationMessage: (...args: unknown[]) => state.info(...args),
          showWarningMessage: (...args: unknown[]) => state.info(...args),
          showTextDocument: async (...args: unknown[]) => {
            calls.push({ method: "open", args });
          },
        },
      },
      "./DependencySourceService": {
        SOURCE_SCHEME: "gvy-source",
        DependencySourceService: class {
          constructor() {
            return service;
          }
        },
      },
      "../../server/client": {
        getClient: () => ({
          initializeResult: {
            capabilities: { experimental: state.experimental },
          },
        }),
        onClientStarted: (callback: () => void) => {
          state.started = callback;
          return disposable;
        },
      },
    },
  );
  const context = {
    subscriptions: [],
    extension: { activate: () => state.activation() },
  };
  module.registerDependencySourceFeatures(context);
  return {
    calls,
    commands,
    content,
    definitions,
    context,
    state,
    document,
    service,
  };
}

describe("dependency source presentation", () => {
  it("activates when a saved managed-source editor is restored before a Groovy editor", () => {
    const manifest: { activationEvents: string[] } = JSON.parse(
      readFileSync(
        path.resolve(__dirname, "../../../../../package.json"),
        "utf8",
      ),
    );
    assert.ok(manifest.activationEvents.includes("onFileSystem:gvy-source"));
  });

  it("registers a readonly source provider and a source-only definition provider", () => {
    const harness = setup();
    assert.strictEqual(harness.content.size, 1);
    assert.ok(harness.content.has("gvy-source"));
    assert.deepStrictEqual(
      harness.definitions.map(({ selector }) => selector),
      [{ scheme: "gvy-source" }],
    );
    assert.strictEqual(harness.commands.size, 5);
    assert.ok(harness.context.subscriptions.length >= 7);
  });

  it("enables source actions only for the negotiated server capability", () => {
    const { calls, state } = setup();
    state.started();
    state.experimental.groovySourceBrowser.version = 2;
    state.started();
    assert.deepStrictEqual(
      calls
        .filter(({ method }) => method === "execute")
        .map(({ args }) => args),
      [
        ["setContext", "groovy.sourceBrowser", true],
        ["setContext", "groovy.sourceBrowser", false],
      ],
    );
  });

  it("does not publish source content after cancellation", async () => {
    const { content, service } = setup();
    const cancellation = {
      isCancellationRequested: false,
      onCancellationRequested: () => ({ dispose() {} }),
    } as vscode.CancellationToken;
    service.content = async () => {
      (
        cancellation as { isCancellationRequested: boolean }
      ).isCancellationRequested = true;
      return { content: "original source" };
    };
    await assert.rejects(async () =>
      content
        .get("gvy-source")!
        .provideTextDocumentContent(
          uri("gvy-source://context/archive/Money.groovy") as vscode.Uri,
          cancellation,
        ),
    );
  });

  it("keeps the original cursor and document version when the attach dialog changes focus", async () => {
    const { calls, commands, state, document } = setup();
    state.openDialog = async () => {
      state.editor = {
        document: { ...document, uri: uri("file:///other.groovy") },
        selection: { active: { line: 0, character: 0 } },
      };
      return [uri("file:///sources/groovy-sources.jar")];
    };
    await commands.get("groovy.source.attach")!();
    assert.deepStrictEqual(
      calls.find(({ method }) => method === "attach")?.args.slice(0, 2),
      [
        {
          documentUri: originalUri,
          documentVersion: 7,
          position: { line: 3, character: 5 },
        },
        "file:///sources/groovy-sources.jar",
      ],
    );
  });

  it("abandons attach if the original document changes while the dialog is open", async () => {
    const { calls, commands, state, document } = setup();
    state.openDialog = async () => {
      document.version++;
      return [uri("file:///sources/groovy-sources.jar")];
    };
    await commands.get("groovy.source.attach")!();
    assert.ok(!calls.some(({ method }) => method === "attach"));
    assert.ok(calls.some(({ method }) => method === "info"));
  });

  it("abandons attach after close and reopen at the same URI and version", async () => {
    const { calls, commands, state, document } = setup();
    state.openDialog = async () => {
      document.isClosed = true;
      state.documents = [{ ...document, isClosed: false }];
      return [uri("file:///sources/groovy-sources.jar")];
    };
    await commands.get("groovy.source.attach")!();
    assert.ok(!calls.some(({ method }) => method === "attach"));
  });

  it("does not offer attachment or download for a stale context", async () => {
    const { calls, commands, state } = setup();
    state.resolve = async () => ({ status: "STALE", locations: [] });
    await commands.get("groovy.source.retry")!();
    assert.strictEqual(
      calls.find(({ method }) => method === "info")?.args.length,
      1,
    );
  });

  it("copies current portable view edits only to an explicitly chosen destination", async () => {
    const { calls, commands } = setup();
    await commands.get("groovy.source.copyToWorkspace")!();
    const written = calls.find(({ method }) => method === "write")?.args;
    assert.ok(written);
    assert.strictEqual(String(written[0]), "file:///workspace/Copied.groovy");
    assert.strictEqual(
      (written[1] as Buffer).toString("utf8"),
      "edited source text",
    );
  });
  it("rejects managed copy destinations even if their descriptor is unavailable", async () => {
    const { calls, commands, state } = setup();
    state.isManaged = true;
    await commands.get("groovy.source.copyToWorkspace")!();
    assert.ok(!calls.some(({ method }) => method === "write"));
  });

  it("preserves unsaved edits already open at the copy destination", async () => {
    const { calls, commands, state, document } = setup();
    state.documents.push({
      ...document,
      uri: uri("file:///workspace/Copied.groovy"),
      isDirty: true,
    });
    await commands.get("groovy.source.copyToWorkspace")!();
    assert.ok(!calls.some(({ method }) => method === "write"));
  });
  it("opens file-only source without a fabricated line selection", async () => {
    const { calls, commands, state } = setup();
    state.resolve = async () => ({
      status: "FILE_ONLY",
      locations: [],
      fileUri: "gvy-source://context/archive/Money.groovy",
    });
    await commands.get("groovy.source.retry")!();
    const opened = calls.find(({ method }) => method === "open")?.args;
    assert.ok(opened);
    assert.strictEqual(
      String(opened[0]),
      "gvy-source://context/archive/Money.groovy",
    );
    assert.deepStrictEqual(opened[1], { preview: true });
    assert.ok(
      String(calls.find(({ method }) => method === "info")?.args[0]).includes(
        "declaration",
      ),
    );
  });
  it("shows provenance and its digest in visible explicit source details", async () => {
    const { calls, commands } = setup();
    await commands.get("groovy.source.showDetails")!();
    const shown = calls.find(({ method }) => method === "info")?.args;
    assert.ok(shown);
    assert.strictEqual((shown[1] as { modal?: boolean }).modal, true);
    assert.ok(
      String((shown[1] as { detail?: string }).detail).includes(
        "/workspace/Money.groovy",
      ),
    );
    assert.ok(
      String((shown[1] as { detail?: string }).detail).includes("a".repeat(64)),
    );
  });
  it("cancels delayed source progress without presenting a command failure", async () => {
    const clock = sinon.useFakeTimers({
      toFake: ["setTimeout", "clearTimeout"],
    });
    try {
      const { calls, commands, state } = setup();
      state.resolve = () =>
        new Promise((_, reject) => {
          state.onCancel = () =>
            reject(
              Object.assign(new Error("Request cancelled"), { code: -32800 }),
            );
        });
      const pending = commands.get("groovy.source.download")!();
      await clock.tickAsync(301);
      assert.strictEqual(
        calls.filter(({ method }) => method === "progress").length,
        1,
      );
      state.cancelProgress();
      await pending;
      const requestToken = calls.find(({ method }) => method === "resolve")
        ?.args[2] as { isCancellationRequested: boolean };
      assert.strictEqual(requestToken.isCancellationRequested, true);
      assert.ok(!calls.some(({ method }) => ["info", "open"].includes(method)));
    } finally {
      clock.restore();
    }
  });

  it("preserves source command failures unrelated to cancellation", async () => {
    const { commands, state } = setup();
    const failure = Object.assign(new Error("Integrity verification failed"), {
      code: -32803,
    });
    state.resolve = async () => {
      throw failure;
    };
    await assert.rejects(
      commands.get("groovy.source.download")!(),
      (error) => error === failure,
    );
  });
  it("waits for the existing activation before concurrent restored source requests", async () => {
    const { calls, content, state } = setup();
    let complete!: () => void;
    const starting = new Promise<void>((resolve) => {
      complete = resolve;
    });
    state.activation = () => starting;
    const provider = content.get("gvy-source")!;
    const first = provider.provideTextDocumentContent(
      uri("gvy-source://context/archive/A.java") as vscode.Uri,
      token as vscode.CancellationToken,
    );
    const second = provider.provideTextDocumentContent(
      uri("gvy-source://context/archive/B.java") as vscode.Uri,
      token as vscode.CancellationToken,
    );
    assert.strictEqual(
      calls.filter(({ method }) => method === "content").length,
      0,
    );
    complete();
    assert.deepStrictEqual(await Promise.all([first, second]), [
      "original source",
      "original source",
    ]);
    assert.strictEqual(
      calls.filter(({ method }) => method === "content").length,
      2,
    );
  });

  it("preserves activation failure without requesting source from an unavailable client", async () => {
    const { calls, content, state } = setup();
    const failure = new Error("Startup failed");
    state.activation = async () => {
      throw failure;
    };
    await assert.rejects(
      async () =>
        content
          .get("gvy-source")!
          .provideTextDocumentContent(
            uri("gvy-source://context/archive/A.java") as vscode.Uri,
            token as vscode.CancellationToken,
          ),
      (error) => error === failure,
    );
    assert.ok(!calls.some(({ method }) => method === "content"));
  });

  it("cancels a restored tab while shared activation continues", async () => {
    const { calls, content, state } = setup();
    let complete!: () => void;
    const starting = new Promise<void>((resolve) => {
      complete = resolve;
    });
    state.activation = () => starting;
    let cancel = () => {};
    const cancelled = {
      isCancellationRequested: false,
      onCancellationRequested(listener: () => void) {
        cancel = () => {
          cancelled.isCancellationRequested = true;
          listener();
        };
        return { dispose() {} };
      },
    };
    const pending = Promise.resolve(
      content
        .get("gvy-source")!
        .provideTextDocumentContent(
          uri("gvy-source://context/archive/A.java") as vscode.Uri,
          cancelled as vscode.CancellationToken,
        ),
    );
    cancel();
    await assert.rejects(pending);
    assert.ok(!calls.some(({ method }) => method === "content"));
    complete();
  });
});
