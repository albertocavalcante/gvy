// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as sinon from "sinon";
import type * as vscode from "vscode";
import {
  ErrorCodes,
  LSPErrorCodes,
  ResponseError,
} from "vscode-languageserver-protocol";
import { NAVIGATE_TO_LOCATION_COMMAND } from "../../../../src/commands/constants";
import {
  buildDocsPanelHtml,
  DOCS_PANEL_EMPTY_MESSAGE,
  extractDefinitionTarget,
  GROOVY_DOCS_PANEL_VIEW_ID,
  GroovyDocsPanelProvider,
  MAX_DOCS_MARKDOWN_LENGTH,
  MAX_EXTERNAL_URL_LENGTH,
  MAX_HISTORY_ENTRIES,
  normalizeHoverPayload,
  renderDocsMarkdownToSafeHtml,
  sanitizeExternalHttpUrl,
  type DocsCancellationTokenSource,
  type DocsPanelClient,
  type DocsPanelDeps,
} from "../../../../src/features/hover/docsPanel";
import { GROOVY_HOVER_METHOD } from "../../../../src/features/hover/hoverTrust";

class FakeEventEmitter<T> {
  private readonly listeners = new Set<(event: T) => void>();

  public readonly event = (listener: (event: T) => void): vscode.Disposable => {
    this.listeners.add(listener);
    return {
      dispose: () => {
        this.listeners.delete(listener);
      },
    };
  };

  public fire(value: T): void {
    for (const listener of [...this.listeners]) {
      listener(value);
    }
  }

  public get listenerCount(): number {
    return this.listeners.size;
  }
}

class FakeCancellationTokenSource implements DocsCancellationTokenSource {
  private cancelled = false;
  public disposed = false;
  public cancelCount = 0;

  public readonly token: vscode.CancellationToken = {
    get isCancellationRequested() {
      return false;
    },
    onCancellationRequested: () => ({ dispose: () => {} }),
  };

  constructor() {
    Object.defineProperty(this.token, "isCancellationRequested", {
      get: () => this.cancelled,
    });
  }

  public cancel(): void {
    this.cancelled = true;
    this.cancelCount++;
  }

  public dispose(): void {
    this.disposed = true;
  }
}

interface FakeEditorOptions {
  uri?: string;
  languageId?: string;
  version?: number;
  line?: number;
  character?: number;
  selection?: {
    startLine: number;
    startCharacter: number;
    endLine: number;
    endCharacter: number;
    text?: string;
  };
}

function createFakeEditor(options: FakeEditorOptions = {}): vscode.TextEditor {
  const uriStr = options.uri ?? "file:///ws/src/App.groovy";
  const sel = options.selection;
  const line = options.line ?? sel?.endLine ?? 1;
  const character = options.character ?? sel?.endCharacter ?? 4;
  const isEmpty = !sel;
  const start = sel
    ? { line: sel.startLine, character: sel.startCharacter }
    : { line, character };
  const end = sel
    ? { line: sel.endLine, character: sel.endCharacter }
    : { line, character };

  return {
    document: {
      uri: { toString: () => uriStr },
      languageId: options.languageId ?? "groovy",
      version: options.version ?? 1,
      getText: () => sel?.text ?? "",
    },
    selection: {
      isEmpty,
      start,
      end,
      active: { line, character },
    },
  } as unknown as vscode.TextEditor;
}

interface FakeWebviewViewHandle {
  view: vscode.WebviewView;
  webview: {
    options: vscode.WebviewOptions;
    html: string;
    emitMessage: (message: unknown) => void;
  };
  setVisible: (visible: boolean) => void;
  disposeView: () => void;
  emitters: {
    message: FakeEventEmitter<unknown>;
    visibility: FakeEventEmitter<void>;
    dispose: FakeEventEmitter<void>;
  };
}

function createFakeWebviewView(initialVisible = true): FakeWebviewViewHandle {
  const message = new FakeEventEmitter<unknown>();
  const visibility = new FakeEventEmitter<void>();
  const dispose = new FakeEventEmitter<void>();
  let visible = initialVisible;

  const webviewState = {
    options: {} as vscode.WebviewOptions,
    html: "",
    onDidReceiveMessage: message.event,
    emitMessage: (msg: unknown) => message.fire(msg),
  };

  const view = {
    get visible() {
      return visible;
    },
    webview: webviewState,
    onDidChangeVisibility: visibility.event,
    onDidDispose: dispose.event,
  } as unknown as vscode.WebviewView;

  return {
    view,
    webview: webviewState,
    setVisible: (next: boolean) => {
      visible = next;
      visibility.fire();
    },
    disposeView: () => {
      dispose.fire();
    },
    emitters: { message, visibility, dispose },
  };
}

interface PanelTestHarness {
  provider: GroovyDocsPanelProvider;
  webview: FakeWebviewViewHandle["webview"];
  view: vscode.WebviewView;
  viewEmitters: FakeWebviewViewHandle["emitters"];
  windowEmitters: {
    selection: FakeEventEmitter<vscode.TextEditorSelectionChangeEvent>;
    activeEditor: FakeEventEmitter<vscode.TextEditor | undefined>;
  };
  setVisible: (visible: boolean) => void;
  disposeView: () => void;
  setActiveEditor: (editor: vscode.TextEditor | undefined) => void;
  fireSelectionChange: (editor: vscode.TextEditor) => void;
  fireInactiveSelectionChange: (editor: vscode.TextEditor) => void;
  fireActiveEditorChange: (editor: vscode.TextEditor | undefined) => void;
  sendRequest: sinon.SinonStub;
  executeCommand: sinon.SinonStub;
  openExternal: sinon.SinonStub;
  showInformationMessage: sinon.SinonStub;
  requestInitialStart: sinon.SinonStub;
  tokenSources: FakeCancellationTokenSource[];
}

function createPanelHarness(
  options: {
    visible?: boolean;
    activeEditor?: vscode.TextEditor;
    initializeResult?: unknown;
    debounceMs?: number;
    clientRunning?: boolean;
    hasClient?: boolean;
    workspaceRoots?: string[];
    openDocumentUris?: string[];
  } = {},
): PanelTestHarness {
  const viewHandle = createFakeWebviewView(options.visible ?? true);
  const selectionEmitter =
    new FakeEventEmitter<vscode.TextEditorSelectionChangeEvent>();
  const activeEditorEmitter = new FakeEventEmitter<
    vscode.TextEditor | undefined
  >();

  let activeEditor = options.activeEditor;
  const tokenSources: FakeCancellationTokenSource[] = [];

  const sendRequest = sinon.stub();
  const executeCommand = sinon.stub().resolves();
  const openExternal = sinon.stub().resolves(true);
  const showInformationMessage = sinon.stub().resolves(undefined);
  const requestInitialStart = sinon.stub().resolves(true);

  const client: DocsPanelClient | undefined =
    options.hasClient === false
      ? undefined
      : {
          initializeResult: options.initializeResult ?? {
            capabilities: {
              experimental: {
                groovyHover: {
                  rangeHover: true,
                  trustIsolatedParts: true,
                },
              },
            },
          },
          isRunning: () => options.clientRunning ?? true,
          sendRequest,
        };

  const workspaceRoots = options.workspaceRoots ?? ["/ws"];
  const openDocumentUris = options.openDocumentUris ?? [];

  const deps: DocsPanelDeps = {
    window: {
      get activeTextEditor() {
        return activeEditor;
      },
      onDidChangeActiveTextEditor: activeEditorEmitter.event,
      onDidChangeTextEditorSelection: selectionEmitter.event,
      showInformationMessage,
    },
    workspace: {
      workspaceFolders: workspaceRoots.map(
        (fsPath) => ({ uri: { fsPath } }) as vscode.WorkspaceFolder,
      ),
      textDocuments: openDocumentUris.map(
        (u) => ({ uri: { toString: () => u } }) as vscode.TextDocument,
      ),
    },
    commands: {
      executeCommand,
    },
    env: {
      openExternal,
    },
    Uri: {
      parse: (value: string) =>
        ({ toString: () => value, scheme: value.split(":")[0] }) as vscode.Uri,
    },
    getClient: () => client,
    requestInitialStart,
    createCancellationTokenSource: () => {
      const cts = new FakeCancellationTokenSource();
      tokenSources.push(cts);
      return cts;
    },
    debounceMs: options.debounceMs ?? 200,
    realpathSync: (p: string) => p,
    platform: "darwin",
  };

  const provider = new GroovyDocsPanelProvider(deps);

  return {
    provider,
    webview: viewHandle.webview,
    view: viewHandle.view,
    viewEmitters: viewHandle.emitters,
    windowEmitters: {
      selection: selectionEmitter,
      activeEditor: activeEditorEmitter,
    },
    setVisible: viewHandle.setVisible,
    disposeView: viewHandle.disposeView,
    setActiveEditor: (editor: vscode.TextEditor | undefined) => {
      activeEditor = editor;
    },
    fireSelectionChange: (editor: vscode.TextEditor) => {
      activeEditor = editor;
      selectionEmitter.fire({
        textEditor: editor,
        selections: [editor.selection],
        kind: undefined,
      });
    },
    fireInactiveSelectionChange: (editor: vscode.TextEditor) => {
      selectionEmitter.fire({
        textEditor: editor,
        selections: [editor.selection],
        kind: undefined,
      });
    },
    fireActiveEditorChange: (editor: vscode.TextEditor | undefined) => {
      activeEditor = editor;
      activeEditorEmitter.fire(editor);
    },
    sendRequest,
    executeCommand,
    openExternal,
    showInformationMessage,
    requestInitialStart,
    tokenSources,
  };
}

describe("features/hover/docsPanel", () => {
  describe("renderDocsMarkdownToSafeHtml", () => {
    it("renders headings, dynamic 3+/4+ backtick fences, inline code, ul/ol lists, blockquotes, emphasis, hr, and safe https links", () => {
      const md = [
        "# GreetingService",
        "",
        "Returns a **formatted** *greeting* for `user_name` with ``inline `tick` code``.",
        "",
        "````groovy",
        'String block = """```nested```"""',
        "Map<String, Integer> counts = [:]",
        "````",
        "",
        "- First item",
        '* Second item with [Groovy Docs](https://docs.groovy-lang.org/latest/html/api/ "API Reference")',
        "",
        "1. Validate input",
        "2. Build greeting",
        "",
        "5) Continue from five",
        "6) Sixth step",
        "",
        "> Quoted note",
        "> Second line",
        "",
        "---",
        "",
        "Snake case stays intact: my_var_name and __bold__ and _italic_.",
      ].join("\n");

      const html = renderDocsMarkdownToSafeHtml(md);

      assert.ok(html.includes("<h1>GreetingService</h1>"));
      assert.ok(html.includes("<strong>formatted</strong>"));
      assert.ok(html.includes("<em>greeting</em>"));
      assert.ok(html.includes("<code>user_name</code>"));
      assert.ok(html.includes("<code>inline `tick` code</code>"));
      assert.ok(
        html.includes(
          '<pre class="code-block"><code class="language-groovy">String block = &quot;&quot;&quot;```nested```&quot;&quot;&quot;\nMap&lt;String, Integer&gt; counts = [:]</code></pre>',
        ),
      );
      assert.ok(html.includes("<ul><li>First item</li><li>Second item with "));
      assert.ok(
        html.includes(
          "<ol><li>Validate input</li><li>Build greeting</li></ol>",
        ),
      );
      assert.ok(
        html.includes(
          '<ol start="5"><li>Continue from five</li><li>Sixth step</li></ol>',
        ),
      );
      assert.ok(
        html.includes(
          '<a href="#" data-external-url="https://docs.groovy-lang.org/latest/html/api/" title="API Reference (https://docs.groovy-lang.org/latest/html/api/)" rel="noopener noreferrer">Groovy Docs</a>',
        ),
      );
      assert.strictEqual(
        html.includes('href="https://docs.groovy-lang.org/'),
        false,
        "external links must use href='#' so VS Code does not double-open them",
      );
      assert.ok(
        html.includes(
          "<blockquote><p>Quoted note\nSecond line</p></blockquote>",
        ),
      );
      assert.ok(html.includes("<hr />"));
      assert.ok(html.includes("my_var_name"));
      assert.ok(!html.includes("<em>var</em>"));
      assert.ok(html.includes("<strong>bold</strong>"));
      assert.ok(html.includes("<em>italic</em>"));
    });

    it("decodes fixed HTML entities in prose without double-escaping while keeping code spans, fenced blocks, and raw tags verbatim", () => {
      const md = [
        "Returns List&lt;String&gt; &amp; Map&lt;K, V&gt; (literal &amp;lt;script&amp;gt;).",
        "",
        "Inline code stays verbatim: `List&lt;String&gt;` and `<script>alert(1)</script>`.",
        "",
        "```groovy",
        "List&lt;String&gt; fenced",
        "```",
        "",
        "Raw tag stays escaped: <script>alert(1)</script>.",
      ].join("\n");

      const html = renderDocsMarkdownToSafeHtml(md);

      // Prose entities decoded once and re-escaped cleanly (no `&amp;lt;` for `List&lt;String&gt;`).
      assert.ok(
        html.includes(
          "<p>Returns List&lt;String&gt; &amp; Map&lt;K, V&gt; (literal &amp;lt;script&amp;gt;).</p>",
        ),
      );
      // Inline code & fenced code keep entities verbatim (escaped once to `&amp;lt;`).
      assert.ok(html.includes("<code>List&amp;lt;String&amp;gt;</code>"));
      assert.ok(
        html.includes(
          '<pre class="code-block"><code class="language-groovy">List&amp;lt;String&amp;gt; fenced</code></pre>',
        ),
      );
      // Raw HTML tags stay 100% escaped.
      assert.strictEqual(/<script\b/i.test(html), false);
      assert.ok(html.includes("&lt;script&gt;alert(1)&lt;/script&gt;"));
    });

    it("neutralizes adversarial XSS, nested tags, event handlers, images, userinfo phishing, and dangerous link schemes", () => {
      const longUrl = `https://example.com/${"a".repeat(MAX_EXTERNAL_URL_LENGTH)}`;
      const hostile = [
        "<script>alert(1)</script>",
        "<<script>script>alert(1)<</script>/script>",
        "<img src=x onerror=alert(1)>",
        '<iframe src="https://evil.example"></iframe>',
        "![tracker](https://evil.example/pixel.png)",
        "[pwn](javascript:alert(1))",
        "[pwn-upper](JAVASCRIPT:alert(1))",
        "[pwn-cmd](command:workbench.action.terminal.sendSequence?%5B%22ls%22%5D)",
        "[pwn-data](data:text/html,<script>alert(1)</script>)",
        "[pwn-file](file:///etc/passwd)",
        "[pwn-vscode](vscode://file/etc/passwd)",
        "[pwn-proto-rel](//evil.example/phish)",
        "[phish-userinfo](https://docs.groovy-lang.org@evil.example/phish)",
        "[phish-creds](https://user:pass@evil.example/login)",
        `[too-long](${longUrl})`,
      ].join("\n\n");

      const html = renderDocsMarkdownToSafeHtml(hostile);

      // Zero executable tags or event handler attributes may exist anywhere.
      assert.strictEqual(/<script\b/i.test(html), false, html);
      assert.strictEqual(/<img\b/i.test(html), false, html);
      assert.strictEqual(/<iframe\b/i.test(html), false, html);
      assert.strictEqual(/<a\b/i.test(html), false, html);
      assert.strictEqual(/href=/i.test(html), false, html);
      assert.strictEqual(/javascript:/i.test(html), false, html);
      assert.strictEqual(/command:/i.test(html), false, html);
      assert.strictEqual(/data:text\/html/i.test(html), false, html);
      assert.strictEqual(/file:\/\/\//i.test(html), false, html);
      assert.strictEqual(/vscode:\/\//i.test(html), false, html);

      // Raw HTML tags are escaped verbatim rather than passed through.
      assert.ok(html.includes("&lt;script&gt;alert(1)&lt;/script&gt;"));
      assert.ok(html.includes("&lt;img src=x onerror=alert(1)&gt;"));
      // Safe label text from rejected links survives without any href.
      assert.ok(html.includes("<p>pwn</p>"));
      assert.ok(html.includes("<p>pwn-cmd</p>"));
      assert.ok(html.includes("<p>phish-userinfo</p>"));
      assert.ok(html.includes("<p>phish-creds</p>"));
      assert.ok(html.includes("too-long"));
      assert.ok(html.includes("<p>tracker</p>"));
    });

    it("caps oversized input at 64 KB and handles hostile linear-time stress patterns quickly", () => {
      const oversized = "a".repeat(MAX_DOCS_MARKDOWN_LENGTH + 4096);
      const html = renderDocsMarkdownToSafeHtml(oversized);
      assert.ok(html.includes("Documentation truncated to 64 KB."));
      assert.ok(html.length < MAX_DOCS_MARKDOWN_LENGTH + 256);

      const hostileInputs = [
        "[".repeat(MAX_DOCS_MARKDOWN_LENGTH),
        "[a](b".repeat(12_000),
        "*a ".repeat(20_000),
        "`a ".repeat(20_000),
        '<span style="color:var(--vscode-descriptionForeground);">'.repeat(
          1000,
        ),
        "> ".repeat(500) + "deep quote",
      ];

      const start = Date.now();
      for (const payload of hostileInputs) {
        const out = renderDocsMarkdownToSafeHtml(payload, {
          allowVsCodeSpans: true,
        });
        assert.strictEqual(typeof out, "string");
      }
      const elapsedMs = Date.now() - start;
      assert.ok(
        elapsedMs < 1500,
        `Expected strictly linear O(N) rendering, took ${elapsedMs}ms`,
      );

      // Specifically verify repeated malformed link prefixes (`[a](` x 16k) stay bounded well under 100ms.
      const linkStart = Date.now();
      renderDocsMarkdownToSafeHtml("[a](".repeat(16_000) + " x");
      renderDocsMarkdownToSafeHtml("[a](".repeat(16_000) + " x)");
      const linkElapsedMs = Date.now() - linkStart;
      assert.ok(
        linkElapsedMs < 100,
        `Expected bounded link destination scan (<100ms), took ${linkElapsedMs}ms`,
      );
    });
  });

  describe("sanitizeExternalHttpUrl", () => {
    it("allows only https/http URLs without userinfo and within 2048 chars", () => {
      assert.strictEqual(
        sanitizeExternalHttpUrl("https://docs.groovy-lang.org/latest/"),
        "https://docs.groovy-lang.org/latest/",
      );
      assert.strictEqual(
        sanitizeExternalHttpUrl("http://example.com/docs?q=1#top"),
        "http://example.com/docs?q=1#top",
      );

      const oversizedUrl = `https://example.com/${"x".repeat(MAX_EXTERNAL_URL_LENGTH)}`;
      for (const bad of [
        "",
        "   ",
        oversizedUrl,
        "https://docs.groovy-lang.org@evil.example/phish",
        "https://user:pass@evil.example/",
        "http://admin@internal.local/",
        "javascript:alert(1)",
        "JAVASCRIPT:alert(1)",
        "command:workbench.action.terminal.sendSequence",
        "data:text/html,<h1>hi</h1>",
        "file:///etc/passwd",
        "vscode://file/ws/App.groovy",
        "//evil.example/path",
        "https://example.com/\nnewline",
      ]) {
        assert.strictEqual(
          sanitizeExternalHttpUrl(bad),
          undefined,
          `expected ${bad.slice(0, 80)} to be rejected`,
        );
      }
    });
  });

  describe("normalizeHoverPayload, VSCODE_RICH fixtures & extractDefinitionTarget", () => {
    it("renders real gls VSCODE_RICH multi-span Band 1, single pill, Band 2 contextHeaderLine, Band 2 deprecation, and HTML-escaped generics without double-escaping", () => {
      // 1. Multi-span Band 1 (container with escaped generics + GDK origin pill) + Band 2 contextHeaderLine + deprecation.
      const richStructured = normalizeHoverPayload({
        header: [
          '<span style="color:var(--vscode-descriptionForeground);">java.util.List&lt;String&gt;</span> <span style="color:var(--vscode-badge-foreground);background-color:var(--vscode-badge-background);display:inline-block;border-radius:3px;">&nbsp;GDK&nbsp;</span>',
          "",
          '<span style="color:var(--vscode-descriptionForeground);">List&lt;String&gt; context</span>',
          "```groovy",
          "String join(String separator)",
          "```",
          "",
          '> **<span style="color:var(--vscode-editorWarning-foreground);">Deprecated</span>** (since 2.0): Use `collect()` instead',
        ].join("\n"),
        docs: 'Joins elements with a separator. Literal `<span style="color:var(--vscode-editorWarning-foreground);">spoof</span>` stays escaped.',
        actions:
          "[$(references) References](command:gvy.findReferencesAtLocation?%7B%22uri%22%3A%22file%3A%2F%2F%2Fws%2FApp.groovy%22%7D)",
      });

      assert.ok(richStructured);
      assert.deepStrictEqual(richStructured.provenanceSpans, [
        { text: "java.util.List<String>", className: "docs-tone-muted" },
        { text: "GDK", className: "docs-badge docs-badge-origin" },
      ]);

      const html = buildDocsPanelHtml({
        status: "ready",
        pinned: false,
        canGoBack: false,
        canGoForward: false,
        entry: {
          uri: "file:///ws/App.groovy",
          line: 1,
          character: 2,
          content: richStructured,
        },
      });

      // Multi-span Band 1 rendered cleanly with zero raw <span style=...> or double-escaping (&amp;lt; / &amp;nbsp;).
      assert.ok(
        html.includes(
          '<div class="docs-provenance"><span class="docs-tone-muted">java.util.List&lt;String&gt;</span> <span class="docs-badge docs-badge-origin">GDK</span></div>',
        ),
      );
      // Band 2 contextHeaderLine rendered cleanly with single-escaped generics.
      assert.ok(
        html.includes(
          '<span class="docs-tone-muted">List&lt;String&gt; context</span>',
        ),
      );
      // Band 2 deprecation rendered cleanly with warning tone inside <blockquote><strong>.
      assert.ok(
        html.includes(
          '<blockquote><p><strong><span class="docs-tone-warning">Deprecated</span></strong> (since 2.0): Use <code>collect()</code> instead</p></blockquote>',
        ),
      );
      assert.strictEqual(html.includes("&amp;lt;"), false, html);
      assert.strictEqual(html.includes("&amp;nbsp;"), false, html);
      assert.strictEqual(html.includes('<span style="'), false, html);
      // Part 3 actions excluded.
      assert.strictEqual(html.includes("gvy.findReferencesAtLocation"), false);
      assert.strictEqual(html.includes("command:"), false);
      // Untrusted Part 2 docs keep even allowlisted-looking span text escaped (no badge spoofing!).
      assert.ok(html.includes("<code>&lt;span style="));

      // 2. Single pill Band 1 (`primitive`).
      const primitivePayload = normalizeHoverPayload({
        header: [
          '<span style="color:var(--vscode-symbolIcon-interfaceForeground);display:inline-block;border-radius:3px;">&nbsp;primitive&nbsp;</span>',
          "",
          "```groovy",
          "int",
          "```",
        ].join("\n"),
      });
      assert.ok(primitivePayload);
      assert.deepStrictEqual(primitivePayload.provenanceSpans, [
        { text: "primitive", className: "docs-badge docs-badge-accent" },
      ]);

      // 3. Single-MarkupContent hover (HoverRenderer.render combined output).
      const singleMarkup = normalizeHoverPayload({
        contents: {
          kind: "markdown",
          value: [
            '<span style="color:var(--vscode-descriptionForeground);">java.util.Map&lt;K, V&gt;</span> <span style="color:var(--vscode-badge-foreground);background-color:var(--vscode-badge-background);display:inline-block;border-radius:3px;">&nbsp;GDK&nbsp;</span>',
            "",
            '<span style="color:var(--vscode-descriptionForeground);">Map&lt;K, V&gt;</span>',
            "```groovy",
            "V get(Object key)",
            "```",
            "",
            '> **<span style="color:var(--vscode-editorWarning-foreground);">Deprecated</span>** (since 3.0): Deprecated',
            "",
            "---",
            "",
            'Hostile <span style="color:red">red</span> and <span style="color:#ff0000">hex</span> and <span onclick="alert(1)">click</span>.',
          ].join("\n"),
        },
      });
      assert.ok(singleMarkup);
      const singleHtml = buildDocsPanelHtml({
        status: "ready",
        pinned: false,
        canGoBack: false,
        canGoForward: false,
        entry: {
          uri: "file:///ws/App.groovy",
          line: 0,
          character: 0,
          content: singleMarkup,
        },
      });
      assert.ok(
        singleHtml.includes(
          '<div class="docs-provenance"><span class="docs-tone-muted">java.util.Map&lt;K, V&gt;</span> <span class="docs-badge docs-badge-origin">GDK</span></div>',
        ),
      );
      assert.ok(
        singleHtml.includes(
          '<span class="docs-tone-muted">Map&lt;K, V&gt;</span>',
        ),
      );
      assert.ok(
        singleHtml.includes(
          '<strong><span class="docs-tone-warning">Deprecated</span></strong>',
        ),
      );
      // Hostile non-allowlisted spans MUST be HTML-escaped verbatim!
      assert.ok(
        singleHtml.includes(
          "&lt;span style=&quot;color:red&quot;&gt;red&lt;/span&gt;",
        ),
      );
      assert.ok(
        singleHtml.includes(
          "&lt;span style=&quot;color:#ff0000&quot;&gt;hex&lt;/span&gt;",
        ),
      );
      assert.ok(
        singleHtml.includes(
          "&lt;span onclick=&quot;alert(1)&quot;&gt;click&lt;/span&gt;",
        ),
      );
      assert.strictEqual(/<span\s+style=/i.test(singleHtml), false);
      assert.strictEqual(/<span\s+onclick=/i.test(singleHtml), false);
    });

    it("never unwraps hostile nested tags inside a provenance span", () => {
      const normalized = normalizeHoverPayload({
        header:
          '<span style="color:var(--vscode-descriptionForeground);"><script>alert(1)</script></span>',
      });
      assert.ok(normalized);
      assert.strictEqual(normalized.provenanceSpans, undefined);
      const html = buildDocsPanelHtml({
        status: "ready",
        pinned: false,
        canGoBack: false,
        canGoForward: false,
        entry: {
          uri: "file:///ws/App.groovy",
          line: 0,
          character: 0,
          content: normalized,
        },
      });
      assert.strictEqual(/<script>alert\(1\)<\/script>/.test(html), false);
      assert.ok(html.includes("&lt;script&gt;alert(1)&lt;/script&gt;"));
    });

    it("omits Part 3 actions slot from trustIsolatedParts LSP array hover contents", () => {
      const normalized = normalizeHoverPayload(
        {
          contents: [
            { kind: "markdown", value: "```groovy\nint count\n```" },
            { kind: "markdown", value: "Item count." },
            {
              kind: "markdown",
              value:
                "[$(book) Full Docs](command:groovy.showDocsPanel?%7B%22uri%22%3A%22file%3A%2F%2F%2Fws%2FA.groovy%22%7D)",
            },
          ],
        },
        { trustIsolatedParts: true },
      );

      assert.ok(normalized);
      assert.strictEqual(
        normalized.headerMarkdown,
        "```groovy\nint count\n```",
      );
      assert.strictEqual(normalized.docsMarkdown, "Item count.");
      assert.strictEqual(normalized.allowVsCodeSpansInDocs, false);
    });

    it("preserves MarkupKind.PlainText generics verbatim and escapes them in HTML", () => {
      const normalized = normalizeHoverPayload({
        contents: {
          kind: "plaintext",
          value: "Map<String, List<Integer>> index",
        },
      });
      assert.ok(normalized);
      assert.strictEqual(
        normalized.plaintext,
        "Map<String, List<Integer>> index",
      );
      const html = buildDocsPanelHtml({
        status: "ready",
        pinned: false,
        canGoBack: false,
        canGoForward: false,
        entry: {
          uri: "file:///ws/App.groovy",
          line: 0,
          character: 0,
          content: normalized,
        },
      });
      assert.ok(
        html.includes(
          '<pre class="plaintext-docs">Map&lt;String, List&lt;Integer&gt;&gt; index</pre>',
        ),
      );
    });

    it("extracts definition target from Location, LocationLink, and falls back to targetRange when targetSelectionRange is invalid", () => {
      assert.deepStrictEqual(
        extractDefinitionTarget({
          uri: "file:///ws/Target.groovy",
          range: {
            start: { line: 12, character: 4 },
            end: { line: 12, character: 10 },
          },
        }),
        { uri: "file:///ws/Target.groovy", line: 12, character: 4 },
      );

      assert.deepStrictEqual(
        extractDefinitionTarget([
          {
            targetUri: "file:///ws/Link.groovy",
            targetSelectionRange: {
              start: { line: 5, character: 2 },
              end: { line: 5, character: 8 },
            },
            targetRange: {
              start: { line: 4, character: 0 },
              end: { line: 9, character: 1 },
            },
          },
        ]),
        { uri: "file:///ws/Link.groovy", line: 5, character: 2 },
      );

      // Malformed targetSelectionRange falls back to valid targetRange.
      assert.deepStrictEqual(
        extractDefinitionTarget([
          {
            targetUri: "file:///ws/Fallback.groovy",
            targetSelectionRange: { start: { line: -1, character: 0 } },
            targetRange: {
              start: { line: 7, character: 3 },
              end: { line: 10, character: 1 },
            },
          },
        ]),
        { uri: "file:///ws/Fallback.groovy", line: 7, character: 3 },
      );

      assert.strictEqual(extractDefinitionTarget([]), undefined);
      assert.strictEqual(extractDefinitionTarget(null), undefined);
    });
  });

  describe("buildDocsPanelHtml CSP & theme styling", () => {
    it("emits strict CSP with base-uri/form-action none, matching cryptographic nonce, and zero hardcoded colors", () => {
      const html = buildDocsPanelHtml({
        status: "empty",
        pinned: false,
        canGoBack: false,
        canGoForward: false,
      });

      const cspMatch =
        /<meta http-equiv="Content-Security-Policy" content="([^"]+)" \/>/.exec(
          html,
        );
      assert.ok(cspMatch, "CSP meta tag missing");
      const csp = cspMatch[1];
      const nonceMatch =
        /^default-src 'none'; base-uri 'none'; form-action 'none'; style-src 'nonce-([A-Za-z0-9+/=_-]+)'; script-src 'nonce-([A-Za-z0-9+/=_-]+)'; img-src 'none';$/.exec(
          csp,
        );
      assert.ok(nonceMatch, `Unexpected CSP header: ${csp}`);
      assert.strictEqual(nonceMatch[1], nonceMatch[2]);
      const nonce = nonceMatch[1];
      assert.ok(nonce.length >= 16);

      assert.ok(html.includes(`<style nonce="${nonce}">`));
      assert.ok(html.includes(`<script nonce="${nonce}">`));
      assert.ok(html.includes(DOCS_PANEL_EMPTY_MESSAGE));

      // Extract the <style> block and assert ZERO hardcoded #hex, rgb(), or hsl() colors.
      const styleMatch = /<style nonce="[^"]+">([\s\S]*?)<\/style>/.exec(html);
      assert.ok(styleMatch, "style block missing");
      const css = styleMatch[1];
      assert.strictEqual(
        /#[0-9a-fA-F]{3,8}\b/.test(css),
        false,
        "CSS must not contain hardcoded #hex colors",
      );
      assert.strictEqual(
        /\b(?:rgb|hsl)a?\(/i.test(css),
        false,
        "CSS must not contain hardcoded rgb/hsl colors",
      );
      assert.ok(css.includes("var(--vscode-editor-background)"));
      assert.ok(css.includes("var(--vscode-editor-foreground)"));
      assert.ok(css.includes("var(--vscode-textLink-foreground)"));
      assert.ok(css.includes("var(--vscode-editorWarning-foreground)"));

      // Verify webview script never uses innerHTML / outerHTML / eval.
      const scriptMatch = /<script nonce="[^"]+">([\s\S]*?)<\/script>/.exec(
        html,
      );
      assert.ok(scriptMatch, "script block missing");
      assert.strictEqual(
        /\b(?:innerHTML|outerHTML|document\.write|eval)\b/.test(scriptMatch[1]),
        false,
      );
      assert.ok(scriptMatch[1].includes("event.preventDefault()"));
      assert.ok(scriptMatch[1].includes("event.stopPropagation()"));
    });
  });

  describe("GroovyDocsPanelProvider", () => {
    let clock: sinon.SinonFakeTimers | undefined;

    afterEach(() => {
      clock?.restore();
      clock = undefined;
    });

    it("configures strict localResourceRoots: [] and enableScripts: true on resolveWebviewView", () => {
      const harness = createPanelHarness({ visible: false });
      harness.provider.resolveWebviewView(harness.view);

      assert.deepStrictEqual(harness.webview.options, {
        enableScripts: true,
        localResourceRoots: [],
      });
      assert.ok(harness.webview.html.includes(DOCS_PANEL_EMPTY_MESSAGE));
      assert.strictEqual(harness.sendRequest.callCount, 0);
      harness.provider.dispose();
    });

    it("manages Back/Forward history with deduplication, forward truncation, 50-entry cap, and Back recovery after empty/error explicit loads", async () => {
      const harness = createPanelHarness({ visible: true });
      harness.provider.resolveWebviewView(harness.view);

      let counter = 0;
      let failNext = false;
      let throwNext = false;
      harness.sendRequest.callsFake(async (method: string) => {
        if (method === "textDocument/hover") {
          if (throwNext) {
            throwNext = false;
            throw new Error("boom");
          }
          if (failNext) {
            return null;
          }
          counter++;
          return {
            header: `\`\`\`groovy\nvoid sym${counter}()\n\`\`\``,
            docs: `Doc #${counter}`,
          };
        }
        return null;
      });

      // Index 0: push first entry, then trigger an explicit empty lookup -> Back MUST restore index 0!
      await harness.provider.showForLocation({
        uri: "file:///ws/A.groovy",
        line: 1,
        character: 0,
      });
      failNext = true;
      await harness.provider.showForLocation({
        uri: "file:///ws/A.groovy",
        line: 500,
        character: 0,
      });
      assert.ok(
        harness.webview.html.includes(
          "No documentation available at this position.",
        ),
      );
      assert.strictEqual(harness.provider.getHistoryState().canGoBack, true);
      assert.strictEqual(harness.provider.goBack(), true);
      assert.ok(harness.webview.html.includes("Doc #1"));
      assert.strictEqual(harness.provider.getHistoryState().index, 0);
      assert.strictEqual(harness.provider.getHistoryState().canGoBack, false);
      failNext = false;

      // Push line 2, then duplicate line 2 (deduplicated in place), then line 3 (index 2).
      await harness.provider.showForLocation({
        uri: "file:///ws/A.groovy",
        line: 2,
        character: 0,
      });
      await harness.provider.showForLocation({
        uri: "file:///ws/A.groovy",
        line: 2,
        character: 0,
      });
      await harness.provider.showForLocation({
        uri: "file:///ws/A.groovy",
        line: 3,
        character: 0,
      });

      let state = harness.provider.getHistoryState();
      assert.strictEqual(state.entries.length, 3);
      assert.strictEqual(state.index, 2);
      assert.ok(harness.webview.html.includes("Doc #4"));

      // Explicit error at index 2 -> Back restores index 2 (NOT skipping to index 1!), then second Back goes to index 1.
      throwNext = true;
      await harness.provider.showForLocation({
        uri: "file:///ws/A.groovy",
        line: 999,
        character: 0,
      });
      assert.ok(harness.webview.html.includes("Failed to load documentation."));
      assert.strictEqual(harness.provider.getHistoryState().canGoBack, true);
      assert.strictEqual(harness.provider.goBack(), true);
      assert.strictEqual(harness.provider.getHistoryState().index, 2);
      assert.ok(harness.webview.html.includes("Doc #4"));
      assert.strictEqual(harness.provider.goBack(), true);
      assert.strictEqual(harness.provider.getHistoryState().index, 1);
      assert.ok(harness.webview.html.includes("Doc #3"));

      // Forward returns to index 2, boundary clamp returns false.
      assert.strictEqual(harness.provider.goForward(), true);
      assert.strictEqual(harness.provider.goForward(), false);

      // Go back and push a new symbol -> truncates old forward entry.
      harness.provider.goBack();
      await harness.provider.showForLocation({
        uri: "file:///ws/A.groovy",
        line: 99,
        character: 0,
      });
      state = harness.provider.getHistoryState();
      assert.strictEqual(state.entries.length, 3);
      assert.strictEqual(state.entries[2].line, 99);
      assert.strictEqual(state.canGoForward, false);

      // Fill past MAX_HISTORY_ENTRIES (50) and verify cap.
      for (let line = 100; line < 100 + MAX_HISTORY_ENTRIES + 10; line++) {
        await harness.provider.showForLocation({
          uri: "file:///ws/A.groovy",
          line,
          character: 0,
        });
      }
      state = harness.provider.getHistoryState();
      assert.strictEqual(state.entries.length, MAX_HISTORY_ENTRIES);
      assert.strictEqual(state.index, MAX_HISTORY_ENTRIES - 1);
      assert.strictEqual(state.entries[0].line, 110);

      harness.provider.dispose();
    });

    it("gates auto-follow on visibility, pin, Groovy language, skips redundant refreshes, and clears debounce timer on non-Groovy switch", async () => {
      clock = sinon.useFakeTimers();
      const groovyEditor = createFakeEditor({
        uri: "file:///ws/App.groovy",
        line: 3,
        character: 5,
      });
      const plaintextEditor = createFakeEditor({
        uri: "file:///ws/notes.txt",
        languageId: "plaintext",
      });
      const harness = createPanelHarness({ visible: false });
      harness.sendRequest.callsFake(async (method: string) =>
        method === "textDocument/hover"
          ? { header: "```groovy\nString name\n```", docs: "User name" }
          : null,
      );
      harness.provider.resolveWebviewView(harness.view);

      // Hidden view -> ZERO LSP requests.
      harness.fireSelectionChange(groovyEditor);
      await clock.tickAsync(500);
      assert.strictEqual(harness.sendRequest.callCount, 0);

      // Non-Groovy editor while visible -> ZERO LSP requests.
      harness.setActiveEditor(plaintextEditor);
      harness.setVisible(true);
      await clock.tickAsync(500);
      assert.strictEqual(harness.sendRequest.callCount, 0);

      // Switching to a non-Groovy editor mid-debounce MUST cancel the pending Groovy timer!
      harness.fireSelectionChange(groovyEditor);
      await clock.tickAsync(100);
      harness.fireActiveEditorChange(plaintextEditor);
      await clock.tickAsync(500);
      assert.strictEqual(
        harness.sendRequest.callCount,
        0,
        "switching to non-Groovy editor mid-debounce must clear debounce timer",
      );

      // Visible + unpinned + Groovy -> debounced (no request before 200ms).
      harness.fireSelectionChange(groovyEditor);
      await clock.tickAsync(150);
      assert.strictEqual(harness.sendRequest.callCount, 0);

      await clock.tickAsync(100);
      assert.strictEqual(
        harness.sendRequest.withArgs("textDocument/hover").callCount,
        1,
      );
      assert.ok(harness.webview.html.includes("User name"));

      // Redundant auto-follow at exact same (uri, line, character) -> ZERO extra LSP requests.
      harness.sendRequest.resetHistory();
      harness.fireSelectionChange(groovyEditor);
      await clock.tickAsync(500);
      assert.strictEqual(harness.sendRequest.callCount, 0);

      // Visibility false -> true refresh when unpinned on a NEW cursor position fires LSP; when pinned does NOT.
      const movedGroovy = createFakeEditor({
        uri: "file:///ws/App.groovy",
        line: 8,
        character: 1,
      });
      harness.setVisible(false);
      harness.setActiveEditor(movedGroovy);
      harness.setVisible(true);
      await clock.tickAsync(250);
      assert.strictEqual(
        harness.sendRequest.withArgs("textDocument/hover").callCount,
        1,
      );

      // Pin panel -> hide/show and cursor moves fire ZERO LSP requests!
      harness.provider.togglePin();
      assert.strictEqual(harness.provider.isPinned(), true);
      harness.sendRequest.resetHistory();

      harness.setVisible(false);
      harness.setActiveEditor(
        createFakeEditor({
          uri: "file:///ws/App.groovy",
          line: 10,
          character: 2,
        }),
      );
      harness.setVisible(true);
      await clock.tickAsync(500);
      assert.strictEqual(harness.sendRequest.callCount, 0);

      harness.provider.dispose();
    });

    it("handles unresolved view lifecycle when showCommand(args) runs before resolveWebviewView (both during focus and after completion)", async () => {
      clock = sinon.useFakeTimers();
      const caretEditor = createFakeEditor({
        uri: "file:///ws/src/Caret.groovy",
        line: 99,
        character: 1,
      });

      // Case 1: view resolves synchronously during groovy.docsPanel.focus.
      const h1 = createPanelHarness({
        visible: true,
        activeEditor: caretEditor,
        workspaceRoots: ["/ws"],
      });
      h1.executeCommand.callsFake(async (cmd: string) => {
        if (cmd === `${GROOVY_DOCS_PANEL_VIEW_ID}.focus`) {
          h1.provider.resolveWebviewView(h1.view);
        }
      });
      h1.sendRequest.callsFake(
        async (method: string, params: { textDocument?: { uri?: string } }) => {
          if (method === "textDocument/hover") {
            return { docs: `Loaded ${params.textDocument?.uri}` };
          }
          return null;
        },
      );

      const ok1 = await h1.provider.showCommand({
        uri: "file:///ws/src/Explicit.groovy",
        line: 4,
        character: 2,
      });
      await clock.tickAsync(500);
      assert.strictEqual(ok1, true);
      assert.ok(
        h1.webview.html.includes("Loaded file:///ws/src/Explicit.groovy"),
      );
      assert.strictEqual(h1.webview.html.includes("Caret.groovy"), false);
      h1.provider.dispose();

      // Case 2: view resolves asynchronously AFTER showCommand(args) has already finished.
      const h2 = createPanelHarness({
        visible: true,
        activeEditor: caretEditor,
        workspaceRoots: ["/ws"],
      });
      h2.sendRequest.callsFake(
        async (method: string, params: { textDocument?: { uri?: string } }) => {
          if (method === "textDocument/hover") {
            return { docs: `Loaded ${params.textDocument?.uri}` };
          }
          return null;
        },
      );

      const ok2 = await h2.provider.showCommand({
        uri: "file:///ws/src/ExplicitAsync.groovy",
        line: 7,
        character: 1,
      });
      assert.strictEqual(ok2, true);

      // Now VS Code resolves the view later with caretEditor still active -> must render ExplicitAsync, NOT clobber with Caret!
      h2.provider.resolveWebviewView(h2.view);
      await clock.tickAsync(500);
      assert.ok(
        h2.webview.html.includes("Loaded file:///ws/src/ExplicitAsync.groovy"),
      );
      assert.strictEqual(h2.webview.html.includes("Caret.groovy"), false);
      h2.provider.dispose();
    });

    it("prevents visibility race from clobbering showCommand(args) and restores ready/empty when hidden or pinned mid-load", async () => {
      clock = sinon.useFakeTimers();
      const caretEditor = createFakeEditor({
        uri: "file:///ws/src/Caret.groovy",
        line: 40,
        character: 2,
      });
      const harness = createPanelHarness({
        visible: false,
        activeEditor: caretEditor,
        workspaceRoots: ["/ws"],
      });
      harness.provider.resolveWebviewView(harness.view);

      harness.sendRequest.callsFake(
        async (method: string, params: { textDocument?: { uri?: string } }) => {
          if (method === "textDocument/hover") {
            return { docs: `Target ${params.textDocument?.uri}` };
          }
          return null;
        },
      );

      // Simulate focus flipping visibility asynchronously right after showCommand(args).
      const showPromise = harness.provider.showCommand({
        uri: "file:///ws/src/Explicit.groovy",
        line: 2,
        character: 3,
      });
      harness.setVisible(true);
      await showPromise;
      await clock.tickAsync(500);
      assert.ok(
        harness.webview.html.includes("Target file:///ws/src/Explicit.groovy"),
      );
      assert.strictEqual(harness.webview.html.includes("Caret.groovy"), false);

      // Now start a slow explicit load and click Pin mid-load -> must NOT stay stuck on "Loading documentation…"!
      let resolveSlow!: (v: unknown) => void;
      harness.sendRequest.callsFake((method: string) => {
        if (method === "textDocument/hover") {
          return new Promise((resolve) => {
            resolveSlow = resolve;
          });
        }
        return Promise.resolve(null);
      });

      const slowLoad = harness.provider.showForLocation({
        uri: "file:///ws/src/Slow.groovy",
        line: 1,
        character: 0,
      });
      await Promise.resolve();
      await Promise.resolve();
      assert.ok(harness.webview.html.includes("Loading documentation…"));

      harness.provider.togglePin();
      assert.strictEqual(
        harness.webview.html.includes("Loading documentation…"),
        false,
        "pinning mid-load must restore prior ready state",
      );
      assert.ok(
        harness.webview.html.includes("Target file:///ws/src/Explicit.groovy"),
      );
      resolveSlow({ docs: "Late slow docs" });
      await slowLoad;
      assert.strictEqual(
        harness.webview.html.includes("Late slow docs"),
        false,
      );

      // Test hiding mid-load when history is empty -> must restore empty state (NOT stuck on loading!).
      const emptyHarness = createPanelHarness({ visible: true });
      emptyHarness.provider.resolveWebviewView(emptyHarness.view);
      let resolveEmptySlow!: (v: unknown) => void;
      emptyHarness.sendRequest.callsFake(
        () =>
          new Promise((resolve) => {
            resolveEmptySlow = resolve;
          }),
      );
      const emptyLoad = emptyHarness.provider.showForLocation({
        uri: "file:///ws/src/Slow.groovy",
        line: 1,
        character: 0,
      });
      await Promise.resolve();
      await Promise.resolve();
      assert.ok(emptyHarness.webview.html.includes("Loading documentation…"));

      emptyHarness.setVisible(false);
      assert.strictEqual(
        emptyHarness.webview.html.includes("Loading documentation…"),
        false,
        "hiding mid-load must restore empty state",
      );
      assert.ok(emptyHarness.webview.html.includes(DOCS_PANEL_EMPTY_MESSAGE));
      resolveEmptySlow(null);
      await emptyLoad;

      harness.provider.dispose();
      emptyHarness.provider.dispose();
    });

    it("cleans up timers, tokens, and all event listeners on view dispose, re-resolution, and provider dispose", async () => {
      clock = sinon.useFakeTimers();
      const harness = createPanelHarness({ visible: true, debounceMs: 100 });
      harness.provider.resolveWebviewView(harness.view);

      assert.strictEqual(harness.viewEmitters.message.listenerCount, 1);
      assert.strictEqual(harness.viewEmitters.visibility.listenerCount, 1);
      assert.strictEqual(harness.viewEmitters.dispose.listenerCount, 1);
      assert.strictEqual(harness.windowEmitters.selection.listenerCount, 1);
      assert.strictEqual(harness.windowEmitters.activeEditor.listenerCount, 1);

      // Queue a debounced timer then dispose the view -> timer cancelled and all listeners detached!
      harness.fireSelectionChange(
        createFakeEditor({
          uri: "file:///ws/src/A.groovy",
          line: 1,
          character: 0,
        }),
      );
      harness.disposeView();
      assert.strictEqual(harness.viewEmitters.message.listenerCount, 0);
      assert.strictEqual(harness.viewEmitters.visibility.listenerCount, 0);
      assert.strictEqual(harness.viewEmitters.dispose.listenerCount, 0);
      assert.strictEqual(harness.windowEmitters.selection.listenerCount, 0);
      assert.strictEqual(harness.windowEmitters.activeEditor.listenerCount, 0);
      await clock.tickAsync(300);
      assert.strictEqual(harness.sendRequest.callCount, 0);

      // Re-resolve a fresh view -> exactly 1 listener per emitter (zero duplicates) and refreshes active Groovy editor.
      const secondView = createFakeWebviewView(true);
      harness.sendRequest.callsFake(async (method: string) =>
        method === "textDocument/hover" ? { docs: "Re-resolved docs" } : null,
      );
      harness.setActiveEditor(
        createFakeEditor({
          uri: "file:///ws/src/B.groovy",
          line: 2,
          character: 0,
        }),
      );
      harness.provider.resolveWebviewView(secondView.view);
      assert.strictEqual(secondView.emitters.message.listenerCount, 1);
      assert.strictEqual(harness.windowEmitters.selection.listenerCount, 1);
      assert.strictEqual(harness.windowEmitters.activeEditor.listenerCount, 1);

      await clock.tickAsync(150);
      assert.ok(secondView.webview.html.includes("Re-resolved docs"));

      // Start an in-flight request then dispose the provider -> token cancelled & all listeners removed!
      let resolveDangling!: (v: unknown) => void;
      harness.sendRequest.callsFake(
        () =>
          new Promise((resolve) => {
            resolveDangling = resolve;
          }),
      );
      const pending = harness.provider.showForLocation({
        uri: "file:///ws/src/C.groovy",
        line: 3,
        character: 0,
      });
      await Promise.resolve();
      await Promise.resolve();
      const latestToken = harness.tokenSources[harness.tokenSources.length - 1];
      harness.provider.dispose();
      assert.strictEqual(latestToken.cancelCount, 1);
      assert.strictEqual(secondView.emitters.message.listenerCount, 0);
      assert.strictEqual(harness.windowEmitters.selection.listenerCount, 0);
      assert.strictEqual(harness.windowEmitters.activeEditor.listenerCount, 0);
      resolveDangling(null);
      await pending;
    });

    it("cancels prior in-flight requests and discards stale responses when cursor moves rapidly", async () => {
      clock = sinon.useFakeTimers();
      const harness = createPanelHarness({ visible: true, debounceMs: 50 });
      harness.provider.resolveWebviewView(harness.view);

      let resolveFirstHover!: (value: unknown) => void;
      let resolveSecondHover!: (value: unknown) => void;

      harness.sendRequest.callsFake(
        (method: string, params: { position?: { line?: number } }) => {
          if (method === "textDocument/hover") {
            if (params.position?.line === 1) {
              return new Promise((resolve) => {
                resolveFirstHover = resolve;
              });
            }
            if (params.position?.line === 2) {
              return new Promise((resolve) => {
                resolveSecondHover = resolve;
              });
            }
          }
          return Promise.resolve(null);
        },
      );

      harness.fireSelectionChange(
        createFakeEditor({
          uri: "file:///ws/App.groovy",
          line: 1,
          character: 0,
        }),
      );
      await clock.tickAsync(60);
      assert.strictEqual(harness.tokenSources.length, 1);
      assert.strictEqual(harness.tokenSources[0].cancelCount, 0);

      harness.fireSelectionChange(
        createFakeEditor({
          uri: "file:///ws/App.groovy",
          line: 2,
          character: 0,
        }),
      );
      await clock.tickAsync(60);
      assert.strictEqual(harness.tokenSources.length, 2);
      assert.strictEqual(
        harness.tokenSources[0].cancelCount,
        1,
        "prior in-flight request must be cancelled",
      );

      resolveSecondHover({ docs: "Fresh line 2 docs" });
      await Promise.resolve();
      await Promise.resolve();
      assert.ok(harness.webview.html.includes("Fresh line 2 docs"));

      resolveFirstHover({ docs: "Stale line 1 docs" });
      await Promise.resolve();
      await Promise.resolve();
      assert.ok(harness.webview.html.includes("Fresh line 2 docs"));
      assert.strictEqual(
        harness.webview.html.includes("Stale line 1 docs"),
        false,
      );

      harness.provider.dispose();
    });

    it("silently ignores RequestCancelled and ContentModified LSP errors", async () => {
      const harness = createPanelHarness({ visible: true });
      harness.provider.resolveWebviewView(harness.view);

      harness.sendRequest.onFirstCall().resolves({ docs: "Initial docs" });
      harness.sendRequest.onSecondCall().resolves(null);
      await harness.provider.showForLocation({
        uri: "file:///ws/App.groovy",
        line: 1,
        character: 0,
      });
      assert.ok(harness.webview.html.includes("Initial docs"));

      harness.sendRequest.rejects(
        new ResponseError(LSPErrorCodes.ContentModified, "document changed"),
      );
      const ok = await harness.provider.showForLocation(
        { uri: "file:///ws/App.groovy", line: 2, character: 0 },
        { autoFollow: true },
      );
      assert.strictEqual(ok, false);
      assert.ok(harness.webview.html.includes("Initial docs"));
      assert.strictEqual(
        harness.webview.html.includes("Failed to load"),
        false,
      );

      harness.provider.dispose();
    });

    it("validates webview messages, blocks userinfo/oversized/dangerous openExternal URLs, and handles command rejections safely", async () => {
      const harness = createPanelHarness({ visible: true });
      harness.provider.resolveWebviewView(harness.view);

      harness.sendRequest.callsFake(async (method: string) => {
        if (method === "textDocument/hover") {
          return {
            header: "```groovy\nclass Greeter\n```",
            docs: "Says hello.",
          };
        }
        if (method === "textDocument/definition") {
          return {
            uri: "file:///ws/src/Greeter.groovy",
            range: {
              start: { line: 14, character: 6 },
              end: { line: 14, character: 13 },
            },
          };
        }
        return null;
      });

      await harness.provider.showForLocation({
        uri: "file:///ws/src/App.groovy",
        line: 3,
        character: 8,
      });
      assert.ok(harness.webview.html.includes('id="btn-jump"'));

      // jumpToSource delegates strictly to gvy.navigateToLocation (NEVER vscode.open)
      // and resolves textDocument/definition lazily on click (zero eager calls during hover).
      assert.strictEqual(
        harness.sendRequest.withArgs("textDocument/definition").callCount,
        0,
        "textDocument/definition must not be called eagerly during hover",
      );
      harness.webview.emitMessage({ type: "jumpToSource" });
      await Promise.resolve();
      await Promise.resolve();
      assert.strictEqual(
        harness.sendRequest.withArgs("textDocument/definition").callCount,
        1,
      );
      assert.ok(
        harness.executeCommand.calledOnceWithExactly(
          NAVIGATE_TO_LOCATION_COMMAND,
          {
            uri: "file:///ws/src/Greeter.groovy",
            line: 14,
            character: 6,
          },
        ),
      );
      assert.strictEqual(
        harness.executeCommand.calledWith("vscode.open"),
        false,
      );

      // Escape key -> focusEditor delegates to workbench.action.focusActiveEditorGroup.
      harness.webview.emitMessage({ type: "focusEditor" });
      await Promise.resolve();
      assert.ok(
        harness.executeCommand.calledWithExactly(
          "workbench.action.focusActiveEditorGroup",
        ),
      );

      // Command rejections in jumpToSource / focusEditor do not escape as unhandled rejections.
      harness.executeCommand.rejects(new Error("command unavailable"));
      harness.webview.emitMessage({ type: "jumpToSource" });
      harness.webview.emitMessage({ type: "focusEditor" });
      await Promise.resolve();
      await Promise.resolve();
      await Promise.resolve();

      // openExternal rejects dangerous schemes, userinfo phishing, and oversized URLs; accepts https:.
      for (const badUrl of [
        "javascript:alert(1)",
        "command:workbench.action.terminal.sendSequence",
        "file:///etc/passwd",
        "data:text/html,<script>alert(1)</script>",
        "vscode://file/etc/passwd",
        "https://docs.groovy-lang.org@evil.example/phish",
        "https://user:pass@evil.example/",
        `https://example.com/${"a".repeat(MAX_EXTERNAL_URL_LENGTH)}`,
        123,
      ]) {
        harness.webview.emitMessage({ type: "openExternal", url: badUrl });
      }
      await Promise.resolve();
      assert.strictEqual(harness.openExternal.callCount, 0);

      harness.webview.emitMessage({
        type: "openExternal",
        url: "https://docs.groovy-lang.org/latest/",
      });
      await Promise.resolve();
      assert.strictEqual(harness.openExternal.callCount, 1);
      assert.strictEqual(
        harness.openExternal.firstCall.args[0].toString(),
        "https://docs.groovy-lang.org/latest/",
      );

      // Unknown / malformed messages are ignored safely.
      harness.webview.emitMessage(null);
      harness.webview.emitMessage("bad");
      harness.webview.emitMessage({ type: "unknownCommand" });
      await Promise.resolve();

      harness.provider.dispose();
    });

    it("handles explicit showCommand({ uri, line, character }) even when pinned and rejects unsafe location args", async () => {
      const harness = createPanelHarness({
        visible: true,
        workspaceRoots: ["/ws"],
      });
      harness.provider.resolveWebviewView(harness.view);
      harness.provider.togglePin();
      assert.strictEqual(harness.provider.isPinned(), true);

      harness.sendRequest.callsFake(async (method: string) =>
        method === "textDocument/hover"
          ? { docs: "Explicit Full Docs while pinned" }
          : null,
      );

      // Unsafe / out-of-workspace / disallowed-scheme args are rejected fail-closed.
      for (const badArgs of [
        { uri: "file:///etc/passwd", line: 0, character: 0 },
        { uri: "file:///ws/../etc/passwd", line: 0, character: 0 },
        { uri: "javascript:alert(1)", line: 0, character: 0 },
        { uri: "https://evil.example/a.groovy", line: 0, character: 0 },
        { uri: "file:///ws/App.groovy", line: -1, character: 0 },
        "not-an-object",
      ]) {
        const rejected = await harness.provider.showCommand(badArgs);
        assert.strictEqual(rejected, false);
      }
      assert.strictEqual(harness.sendRequest.callCount, 0);
      assert.strictEqual(harness.executeCommand.callCount, 0);

      // Valid workspace location updates panel EVEN THOUGH pinned is true!
      const ok = await harness.provider.showCommand({
        uri: "file:///ws/src/App.groovy",
        line: 5,
        character: 2,
      });
      assert.strictEqual(ok, true);
      assert.ok(
        harness.executeCommand.calledOnceWithExactly(
          `${GROOVY_DOCS_PANEL_VIEW_ID}.focus`,
        ),
      );
      assert.ok(
        harness.webview.html.includes("Explicit Full Docs while pinned"),
      );
      assert.strictEqual(harness.provider.isPinned(), true);

      harness.provider.dispose();
    });

    it("falls back to textDocument/hover when groovy/hover returns MethodNotFound or a non-null empty payload", async () => {
      const editorWithSelection = createFakeEditor({
        uri: "file:///ws/src/App.groovy",
        selection: {
          startLine: 4,
          startCharacter: 2,
          endLine: 4,
          endCharacter: 14,
          text: "items.size()",
        },
      });
      const harness = createPanelHarness({
        visible: true,
        activeEditor: editorWithSelection,
      });
      harness.provider.resolveWebviewView(harness.view);

      // Simulate focusing the panel clearing activeTextEditor during executeCommand.
      harness.executeCommand.callsFake(async (cmd: string) => {
        if (cmd === `${GROOVY_DOCS_PANEL_VIEW_ID}.focus`) {
          harness.setActiveEditor(undefined);
        }
      });

      // 1. MethodNotFound fallback.
      harness.sendRequest.callsFake(async (method: string) => {
        if (method === GROOVY_HOVER_METHOD) {
          throw new ResponseError(ErrorCodes.MethodNotFound, "not implemented");
        }
        if (method === "textDocument/hover") {
          return { docs: "Fallback hover docs for items.size()" };
        }
        return null;
      });

      const ok1 = await harness.provider.showCommand();
      assert.strictEqual(ok1, true);
      assert.strictEqual(
        harness.sendRequest.withArgs(GROOVY_HOVER_METHOD).callCount,
        1,
      );
      assert.strictEqual(
        harness.sendRequest.withArgs("textDocument/hover").callCount,
        1,
      );
      assert.ok(
        harness.webview.html.includes("Fallback hover docs for items.size()"),
      );

      // 2. Non-null empty payload `{ contents: [] }` fallback.
      harness.sendRequest.resetHistory();
      harness.setActiveEditor(editorWithSelection);
      harness.sendRequest.callsFake(async (method: string) => {
        if (method === GROOVY_HOVER_METHOD) {
          return { contents: [] };
        }
        if (method === "textDocument/hover") {
          return { docs: "Recovered after empty groovy/hover" };
        }
        return null;
      });

      const ok2 = await harness.provider.showCommand();
      assert.strictEqual(ok2, true);
      assert.strictEqual(
        harness.sendRequest.withArgs(GROOVY_HOVER_METHOD).callCount,
        1,
      );
      assert.strictEqual(
        harness.sendRequest.withArgs("textDocument/hover").callCount,
        1,
      );
      assert.ok(
        harness.webview.html.includes("Recovered after empty groovy/hover"),
      );

      harness.provider.dispose();
    });

    it("renders clear error state when the language server is not running on explicit command", async () => {
      const harness = createPanelHarness({
        visible: true,
        hasClient: false,
        activeEditor: createFakeEditor(),
      });
      harness.provider.resolveWebviewView(harness.view);

      const ok = await harness.provider.showCommand();
      assert.strictEqual(ok, false);
      assert.ok(
        harness.webview.html.includes("Groovy Language Server is not running."),
      );
      assert.ok(harness.webview.html.includes("state-warning"));

      harness.provider.dispose();
    });

    it("invalidates in-flight auto-follow when cursor moves back to A so late B response does not overwrite A (while preserving explicit loads)", async () => {
      clock = sinon.useFakeTimers();
      const editorA = createFakeEditor({
        uri: "file:///ws/src/App.groovy",
        line: 1,
        character: 0,
      });
      const editorB = createFakeEditor({
        uri: "file:///ws/src/App.groovy",
        line: 2,
        character: 0,
      });
      const harness = createPanelHarness({ visible: true, debounceMs: 50 });
      harness.provider.resolveWebviewView(harness.view);

      let resolveB!: (v: unknown) => void;
      harness.sendRequest.callsFake(
        (method: string, params: { position?: { line?: number } }) => {
          if (method === "textDocument/hover") {
            if (params.position?.line === 1) {
              return Promise.resolve({ docs: "Docs for A" });
            }
            if (params.position?.line === 2) {
              return new Promise((resolve) => {
                resolveB = resolve;
              });
            }
          }
          return Promise.resolve(null);
        },
      );

      // Load A first.
      harness.fireSelectionChange(editorA);
      await clock.tickAsync(60);
      assert.ok(harness.webview.html.includes("Docs for A"));

      // Move cursor to B -> auto-follow request B is in-flight.
      harness.fireSelectionChange(editorB);
      await clock.tickAsync(60);
      const tokenB = harness.tokenSources[harness.tokenSources.length - 1];
      assert.strictEqual(tokenB.cancelCount, 0);

      // Move cursor BACK to A before B resolves -> B MUST be cancelled and its late response dropped!
      harness.fireSelectionChange(editorA);
      assert.strictEqual(
        tokenB.cancelCount,
        1,
        "returning to A must cancel in-flight auto-follow B",
      );
      resolveB({ docs: "Stale docs for B" });
      await Promise.resolve();
      await Promise.resolve();
      assert.ok(harness.webview.html.includes("Docs for A"));
      assert.strictEqual(
        harness.webview.html.includes("Stale docs for B"),
        false,
      );

      // Verify returning to A does NOT cancel an explicit showCommand load!
      let resolveExplicit!: (v: unknown) => void;
      harness.sendRequest.callsFake(
        (method: string, params: { position?: { line?: number } }) => {
          if (method === "textDocument/hover" && params.position?.line === 9) {
            return new Promise((resolve) => {
              resolveExplicit = resolve;
            });
          }
          return Promise.resolve(null);
        },
      );
      const tokensBeforeExplicit = harness.tokenSources.length;
      const explicitPromise = harness.provider.showCommand({
        uri: "file:///ws/src/App.groovy",
        line: 9,
        character: 0,
      });
      await clock.tickAsync(0);
      assert.strictEqual(
        harness.tokenSources.length,
        tokensBeforeExplicit + 1,
        "explicit showCommand should have created a new cancellation token",
      );
      const explicitToken =
        harness.tokenSources[harness.tokenSources.length - 1];
      harness.fireSelectionChange(editorA);
      await clock.tickAsync(100);
      assert.strictEqual(
        explicitToken.cancelCount,
        0,
        "auto-follow event on A must not cancel explicit showCommand load",
      );
      resolveExplicit({ docs: "Explicit target docs" });
      await explicitPromise;
      assert.ok(harness.webview.html.includes("Explicit target docs"));

      harness.provider.dispose();
    });

    it("always restores terminal state (never stuck on loading) when client is unavailable during auto-follow or ContentModified occurs on initial load", async () => {
      // 1. Unavailable client during initial auto-follow restores empty state.
      const noClientHarness = createPanelHarness({
        visible: true,
        hasClient: false,
      });
      noClientHarness.provider.resolveWebviewView(noClientHarness.view);
      const ok1 = await noClientHarness.provider.showForLocation(
        { uri: "file:///ws/src/App.groovy", line: 1, character: 0 },
        { autoFollow: true },
      );
      assert.strictEqual(ok1, false);
      assert.strictEqual(
        noClientHarness.webview.html.includes("Loading documentation…"),
        false,
      );
      assert.ok(
        noClientHarness.webview.html.includes(DOCS_PANEL_EMPTY_MESSAGE),
      );
      noClientHarness.provider.dispose();

      // 2. ContentModified during an initial load restores empty state (not stuck on loading).
      const modHarness = createPanelHarness({ visible: true });
      modHarness.provider.resolveWebviewView(modHarness.view);
      modHarness.sendRequest.rejects(
        new ResponseError(LSPErrorCodes.ContentModified, "buffer edited"),
      );
      const ok2 = await modHarness.provider.showForLocation({
        uri: "file:///ws/src/App.groovy",
        line: 1,
        character: 0,
      });
      assert.strictEqual(ok2, false);
      assert.strictEqual(
        modHarness.webview.html.includes("Loading documentation…"),
        false,
      );
      assert.ok(modHarness.webview.html.includes(DOCS_PANEL_EMPTY_MESSAGE));
      modHarness.provider.dispose();
    });

    it("invalidates auto-follow cache when documentVersion changes at the same (uri, line, character)", async () => {
      clock = sinon.useFakeTimers();
      const harness = createPanelHarness({ visible: true, debounceMs: 50 });
      harness.provider.resolveWebviewView(harness.view);

      let callNum = 0;
      harness.sendRequest.callsFake(async (method: string) => {
        if (method === "textDocument/hover") {
          callNum++;
          return { docs: `Version doc #${callNum}` };
        }
        return null;
      });

      const v1 = createFakeEditor({
        uri: "file:///ws/src/App.groovy",
        version: 1,
        line: 3,
        character: 2,
      });
      harness.fireSelectionChange(v1);
      await clock.tickAsync(60);
      assert.ok(harness.webview.html.includes("Version doc #1"));

      // Pin, edit document (version -> 2 at identical line/char), then unpin -> MUST refresh!
      harness.provider.togglePin();
      const v2 = createFakeEditor({
        uri: "file:///ws/src/App.groovy",
        version: 2,
        line: 3,
        character: 2,
      });
      harness.setActiveEditor(v2);
      harness.provider.togglePin();
      await clock.tickAsync(60);
      assert.strictEqual(
        harness.sendRequest.withArgs("textDocument/hover").callCount,
        2,
      );
      assert.ok(harness.webview.html.includes("Version doc #2"));

      harness.provider.dispose();
    });

    it("handles Jump to Source fallback on rejected definition targets and notifies user when nothing can be opened", async () => {
      const harness = createPanelHarness({
        visible: true,
        workspaceRoots: ["/ws"],
      });
      harness.provider.resolveWebviewView(harness.view);

      // Definition resolves to an out-of-workspace Gradle cache path -> rejected by validator -> falls back to entry location!
      harness.sendRequest.callsFake(async (method: string) => {
        if (method === "textDocument/hover") {
          return { docs: "External dependency method" };
        }
        if (method === "textDocument/definition") {
          return {
            uri: "file:///outside/gradle-cache/Foo.java",
            range: {
              start: { line: 10, character: 2 },
              end: { line: 10, character: 5 },
            },
          };
        }
        return null;
      });
      harness.executeCommand.resolves(true);

      await harness.provider.showForLocation({
        uri: "file:///ws/src/App.groovy",
        line: 5,
        character: 4,
      });
      harness.webview.emitMessage({ type: "jumpToSource" });
      await new Promise((resolve) => setImmediate(resolve));

      assert.ok(
        harness.executeCommand.calledOnceWithExactly(
          NAVIGATE_TO_LOCATION_COMMAND,
          {
            uri: "file:///ws/src/App.groovy",
            line: 5,
            character: 4,
          },
        ),
        "must fall back to navigable entry location when definition target is outside workspace",
      );
      assert.strictEqual(harness.showInformationMessage.callCount, 0);

      // When gvy.navigateToLocation returns false for ALL candidates -> surfaces clear message (no silent no-op).
      harness.executeCommand.resetHistory();
      harness.executeCommand.resolves(false);
      harness.webview.emitMessage({ type: "jumpToSource" });
      await new Promise((resolve) => setImmediate(resolve));
      assert.ok(
        harness.showInformationMessage.calledOnceWithExactly(
          "Unable to open source location for this symbol.",
        ),
      );

      harness.provider.dispose();
    });

    it("ignores onDidChangeTextEditorSelection from inactive split editors", async () => {
      clock = sinon.useFakeTimers();
      const activeEditor = createFakeEditor({
        uri: "file:///ws/src/Active.groovy",
        line: 1,
        character: 0,
      });
      const inactiveSplitEditor = createFakeEditor({
        uri: "file:///ws/src/Inactive.groovy",
        line: 20,
        character: 3,
      });
      const harness = createPanelHarness({
        visible: true,
        activeEditor,
        debounceMs: 50,
      });
      harness.sendRequest.callsFake(
        async (method: string, params: { textDocument?: { uri?: string } }) =>
          method === "textDocument/hover"
            ? { docs: `Hover ${params.textDocument?.uri}` }
            : null,
      );
      harness.provider.resolveWebviewView(harness.view);

      // Inactive split editor fires selection change mid-debounce -> ignored completely; Active.groovy still loads!
      await clock.tickAsync(20);
      harness.fireInactiveSelectionChange(inactiveSplitEditor);
      await clock.tickAsync(60);

      assert.strictEqual(
        harness.sendRequest.withArgs("textDocument/hover").callCount,
        1,
      );
      assert.ok(
        harness.webview.html.includes("Hover file:///ws/src/Active.groovy"),
      );
      assert.strictEqual(
        harness.webview.html.includes("Inactive.groovy"),
        false,
      );

      // Another inactive selection event after Active is loaded -> still ignored!
      harness.sendRequest.resetHistory();
      harness.fireInactiveSelectionChange(inactiveSplitEditor);
      await clock.tickAsync(100);
      assert.strictEqual(harness.sendRequest.callCount, 0);

      harness.provider.dispose();
    });

    it("resumes auto-follow when the panel reopens before a cancelled explicit load settles", async () => {
      clock = sinon.useFakeTimers();
      const resumedEditor = createFakeEditor({
        uri: "file:///ws/src/Resumed.groovy",
        line: 6,
        character: 2,
      });
      const harness = createPanelHarness({
        visible: true,
        debounceMs: 50,
        workspaceRoots: ["/ws"],
      });
      harness.provider.resolveWebviewView(harness.view);

      let resolveCancelledExplicit!: (v: unknown) => void;
      harness.sendRequest.callsFake(
        (method: string, params: { textDocument?: { uri?: string } }) => {
          if (method === "textDocument/hover") {
            if (params.textDocument?.uri?.includes("ExplicitSlow.groovy")) {
              return new Promise((resolve) => {
                resolveCancelledExplicit = resolve;
              });
            }
            return Promise.resolve({
              docs: `Auto-resumed ${params.textDocument?.uri}`,
            });
          }
          return Promise.resolve(null);
        },
      );

      // Start an explicit load, hide panel (cancels explicit load), then reopen BEFORE it settles.
      const explicitPromise = harness.provider.showCommand({
        uri: "file:///ws/src/ExplicitSlow.groovy",
        line: 1,
        character: 0,
      });
      await clock.tickAsync(0);

      harness.setVisible(false);
      harness.setActiveEditor(resumedEditor);
      harness.setVisible(true);

      // Now let the cancelled explicit load settle -> pending auto-follow MUST resume for resumedEditor!
      resolveCancelledExplicit({ docs: "Stale explicit docs" });
      await explicitPromise;
      await clock.tickAsync(60);

      assert.ok(
        harness.webview.html.includes(
          "Auto-resumed file:///ws/src/Resumed.groovy",
        ),
        "auto-follow must resume once cancelled explicit load settles",
      );
      assert.strictEqual(
        harness.webview.html.includes("Stale explicit docs"),
        false,
      );

      harness.provider.dispose();
    });
  });
});
