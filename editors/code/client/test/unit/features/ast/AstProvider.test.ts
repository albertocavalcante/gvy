// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as sinon from "sinon";
import proxyquire from "proxyquire";
import { toProtocolUri } from "../../../../src/server/uri";

describe("AstProvider", () => {
  async function keepsTargetingEditor(languageId: string) {
    const doc = {
      uri: { toString: () => "file:///w/A.groovy" },
      languageId,
    };
    const editor = {
      document: doc,
      viewColumn: 1,
      selection: undefined as unknown,
      revealRange: sinon.stub(),
    };
    const sendRequest = sinon.stub().resolves({ ast: "{}", parser: "native" });
    let onMessage: ((m: unknown) => void) | undefined;
    const posted: Array<{ type: string }> = [];
    const webview = {
      html: "",
      cspSource: "csp",
      asWebviewUri: (u: unknown) => u,
      postMessage: (m: { type: string }) => posted.push(m),
      onDidReceiveMessage: (cb: (m: unknown) => void) => {
        onMessage = cb;
        return { dispose: () => {} };
      },
    };
    const window = {
      activeTextEditor: editor as unknown,
      visibleTextEditors: [editor],
      createWebviewPanel: () => ({
        webview,
        visible: true,
        reveal: () => {},
        onDidDispose: () => ({ dispose: () => {} }),
        onDidChangeViewState: () => ({ dispose: () => {} }),
        dispose: () => {},
      }),
      onDidChangeActiveTextEditor: () => ({ dispose: () => {} }),
    };
    let command: (() => void) | undefined;
    const vscodeMock = {
      window,
      workspace: { onDidSaveTextDocument: () => ({ dispose: () => {} }) },
      commands: {
        registerCommand: (_id: string, cb: () => void) => {
          command = cb;
          return { dispose: () => {} };
        },
      },
      Uri: { joinPath: (...parts: unknown[]) => parts.join("/") },
      ViewColumn: { One: 1 },
      Disposable: { from: () => ({ dispose: () => {} }) },
      Position: class {
        constructor(
          public line: number,
          public character: number,
        ) {}
      },
      Selection: class {
        constructor(
          public anchor: unknown,
          public active: unknown,
        ) {}
      },
      TextEditorRevealType: { InCenterIfOutsideViewport: 2 },
    };
    const { registerAstFeatures } = proxyquire.noCallThru()(
      "../../../../src/features/ast/AstProvider",
      {
        vscode: vscodeMock,
        "../../server/client": { getClient: () => ({ sendRequest }) },
      },
    );
    registerAstFeatures({ subscriptions: [], extensionUri: "ext" });
    command!();

    // Webview resources must come from the packaged resources/ folder
    // (node_modules is not in the VSIX nor in localResourceRoots).
    assert.ok(!webview.html.includes("node_modules"));
    assert.ok(
      webview.html.includes("ext/resources/ast-view/codicons/codicon.css"),
    );

    // The webview panel is now the active editor.
    window.activeTextEditor = undefined;
    onMessage!({ type: "ready" });
    await new Promise((r) => setImmediate(r));

    assert.ok(sendRequest.calledOnce, "AST should be requested");
    assert.strictEqual(sendRequest.firstCall.args[1].uri, "file:///w/A.groovy");
    assert.strictEqual(sendRequest.firstCall.args[1].parser, "native");
    assert.ok(!posted.some((m) => m.type === "error"));

    onMessage!({
      type: "highlight",
      range: { startLine: 1, startColumn: 1, endLine: 1, endColumn: 4 },
    });
    assert.ok(
      editor.revealRange.calledOnce,
      "node click should reveal in the editor",
    );

    // Malformed ranges from the webview are ignored instead of throwing.
    onMessage!({ type: "highlight", range: { startLine: "x" } });
    assert.ok(editor.revealRange.calledOnce);
  }

  it("keeps targeting the Groovy editor after the AST panel takes focus", () =>
    keepsTargetingEditor("groovy"));

  it("accepts Jenkinsfile documents", () =>
    keepsTargetingEditor("jenkinsfile"));

  function createAstHarness(
    options: {
      uri?: string;
      languageId?: string;
      platform?: NodeJS.Platform;
      sendRequest?: sinon.SinonStub;
    } = {},
  ) {
    const doc = {
      uri: { toString: () => options.uri ?? "file:///w/A.groovy" },
      languageId: options.languageId ?? "groovy",
    };
    const editor = {
      document: doc,
      viewColumn: 1,
      selection: undefined as unknown,
      revealRange: sinon.stub(),
    };
    const sendRequest =
      options.sendRequest ??
      sinon.stub().resolves({ ast: "{}", parser: "native" });
    let onMessage: ((m: unknown) => void) | undefined;
    let onDispose: (() => void) | undefined;
    let panelDisposed = false;
    const posted: Array<Record<string, unknown>> = [];
    const webview = {
      html: "",
      cspSource: "csp",
      asWebviewUri: (u: unknown) => u,
      postMessage: (m: Record<string, unknown>) => {
        if (panelDisposed) {
          throw new Error("Webview is disposed");
        }
        posted.push(m);
        return Promise.resolve(true);
      },
      onDidReceiveMessage: (cb: (m: unknown) => void) => {
        onMessage = cb;
        return { dispose: () => {} };
      },
    };
    const panel = {
      webview,
      visible: true,
      reveal: () => {},
      onDidDispose: (cb: () => void) => {
        onDispose = cb;
        return { dispose: () => {} };
      },
      onDidChangeViewState: () => ({ dispose: () => {} }),
      dispose: () => {
        if (panelDisposed) return;
        panelDisposed = true;
        onDispose?.();
      },
    };
    const window = {
      activeTextEditor: editor as unknown,
      visibleTextEditors: [editor],
      createWebviewPanel: () => panel,
      onDidChangeActiveTextEditor: () => ({ dispose: () => {} }),
    };
    let command: (() => void) | undefined;
    const vscodeMock = {
      window,
      workspace: { onDidSaveTextDocument: () => ({ dispose: () => {} }) },
      commands: {
        registerCommand: (_id: string, cb: () => void) => {
          command = cb;
          return { dispose: () => {} };
        },
      },
      Uri: { joinPath: (...parts: unknown[]) => parts.join("/") },
      ViewColumn: { One: 1 },
      Disposable: { from: () => ({ dispose: () => {} }) },
      Position: class {
        constructor(
          public line: number,
          public character: number,
        ) {}
      },
      Selection: class {
        constructor(
          public anchor: unknown,
          public active: unknown,
        ) {}
      },
      TextEditorRevealType: { InCenterIfOutsideViewport: 2 },
    };
    const platform = options.platform ?? process.platform;
    const { registerAstFeatures } = proxyquire.noCallThru()(
      "../../../../src/features/ast/AstProvider",
      {
        vscode: vscodeMock,
        "../../server/client": { getClient: () => ({ sendRequest }) },
        "../../server/uri": {
          toProtocolUri: (u: string) => toProtocolUri(u, platform),
        },
      },
    );
    registerAstFeatures({ subscriptions: [], extensionUri: "ext" });
    return {
      open: () => command!(),
      sendMessage: (m: unknown) => onMessage!(m),
      disposePanel: () => panel.dispose(),
      sendRequest,
      posted,
      webview,
      doc,
    };
  }

  it("sends decoded Windows drive URIs in groovy/ast requests", async () => {
    const h = createAstHarness({
      uri: "file:///c%3A/work/A.groovy",
      platform: "win32",
    });
    h.open();
    h.sendMessage({ type: "ready" });
    await new Promise((r) => setImmediate(r));

    assert.strictEqual(h.sendRequest.callCount, 1);
    assert.strictEqual(h.sendRequest.firstCall.args[0], "groovy/ast");
    assert.strictEqual(
      h.sendRequest.firstCall.args[1].uri,
      "file:///c:/work/A.groovy",
    );
  });

  it("uses a cryptographic base64 nonce in the webview CSP", () => {
    const first = createAstHarness();
    first.open();
    const second = createAstHarness();
    second.open();

    const extractNonce = (html: string) => {
      const cspMatch = /script-src 'nonce-([^']+)'/.exec(html);
      const scriptMatch = /<script nonce="([^"]+)"/.exec(html);
      assert.ok(cspMatch, "CSP should declare a script nonce");
      assert.ok(scriptMatch, "script tag should declare a nonce");
      assert.strictEqual(cspMatch[1], scriptMatch[1]);
      return cspMatch[1];
    };

    const nonce1 = extractNonce(first.webview.html);
    const nonce2 = extractNonce(second.webview.html);
    assert.match(nonce1, /^[A-Za-z0-9+/]{22}==$/);
    assert.match(nonce2, /^[A-Za-z0-9+/]{22}==$/);
    assert.notStrictEqual(nonce1, nonce2);
  });

  it("ignores stale AST responses that arrive after a newer request", async () => {
    const first = sinon.promise<{ ast: string; parser: string }>();
    const second = sinon.promise<{ ast: string; parser: string }>();
    const sendRequest = sinon.stub();
    sendRequest.onFirstCall().returns(first);
    sendRequest.onSecondCall().returns(second);

    const h = createAstHarness({ sendRequest });
    h.open();
    h.sendMessage({ type: "ready" });
    h.sendMessage({ type: "refresh", parser: "native" });

    second.resolve({ ast: JSON.stringify({ version: 2 }), parser: "native" });
    await new Promise((r) => setImmediate(r));

    first.resolve({ ast: JSON.stringify({ version: 1 }), parser: "native" });
    await new Promise((r) => setImmediate(r));

    assert.deepStrictEqual(h.posted, [
      { type: "updateAst", ast: { version: 2 }, parser: "native" },
    ]);
  });

  it("does not throw or log when disposed while a request is in flight", async () => {
    for (const outcome of ["resolve", "reject"] as const) {
      const pending = sinon.promise<{ ast: string; parser: string }>();
      const sendRequest = sinon.stub().returns(pending);
      const errorStub = sinon.stub(console, "error");
      try {
        const h = createAstHarness({ sendRequest });
        h.open();
        h.sendMessage({ type: "ready" });
        h.disposePanel();

        if (outcome === "resolve") {
          pending.resolve({ ast: "{}", parser: "native" });
        } else {
          pending.reject(new Error("server shut down"));
        }
        await new Promise((r) => setImmediate(r));

        assert.strictEqual(h.posted.length, 0);
        assert.strictEqual(errorStub.callCount, 0);
      } finally {
        errorStub.restore();
      }
    }
  });
});
