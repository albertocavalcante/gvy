// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as sinon from "sinon";
import {
  ErrorCodes,
  LSPErrorCodes,
  ResponseError,
} from "vscode-languageserver-protocol";
import {
  createShowExpressionTypeController,
  executeShowExpressionType,
  extractExpressionTypeSummary,
} from "../../../src/commands/showExpressionType";
import { GROOVY_HOVER_METHOD } from "../../../src/features/hover/hoverTrust";

describe("commands/showExpressionType", () => {
  describe("extractExpressionTypeSummary", () => {
    it("prefers explicit expressionType field when present on groovy/hover responses", () => {
      const summary = extractExpressionTypeSummary({
        expressionType: "Map<String, List<Integer>>",
        header: "```groovy\nObject\n```",
      });
      assert.strictEqual(summary, "Map<String, List<Integer>>");
    });

    it("extracts concise signature from structured hover header code block", () => {
      const summary = extractExpressionTypeSummary({
        header:
          '<span style="color:var(--vscode-descriptionForeground);">java.util</span>\n```groovy\nList<String>\n```',
        docs: "Collection of strings",
      });
      assert.strictEqual(summary, "List<String>");
    });

    it("preserves inferred type notes alongside the declared signature and compares against declared type (not variable name)", () => {
      const summary = extractExpressionTypeSummary({
        contents: {
          kind: "markdown",
          value: "```groovy\nAnimal a\n```\n\n**Inferred:** `Dog`",
        },
      });
      assert.strictEqual(summary, "Animal a (inferred: Dog)");

      // Declared type is `Object`, variable name `myString` contains `String` -> must NOT suppress `String`!
      const nameContainsType = extractExpressionTypeSummary({
        contents: {
          kind: "markdown",
          value: "```groovy\nObject myString\n```\n\n**Inferred:** `String`",
        },
      });
      assert.strictEqual(
        nameContainsType,
        "Object myString (inferred: String)",
      );

      // When declared type already equals inferred type, avoid redundant suffix.
      const redundant = extractExpressionTypeSummary({
        contents: {
          kind: "markdown",
          value:
            "```groovy\nfinal String myString\n```\n\n**Inferred:** `String`",
        },
      });
      assert.strictEqual(redundant, "final String myString");

      const structured = extractExpressionTypeSummary({
        header: "```groovy\ndef result\n```",
        docs: "**Inferred:** `List<String>`\n\nComputed items.",
      });
      assert.strictEqual(structured, "def result (inferred: List<String>)");
    });

    it("does not treat arbitrary Groovydoc prose as an inferred type", () => {
      const proseMarkdown = extractExpressionTypeSummary({
        contents: {
          kind: "markdown",
          value:
            "```groovy\nvoid handle(Request req)\n```\n\nInferred: from the request body",
        },
      });
      assert.strictEqual(proseMarkdown, "void handle(Request req)");

      const prosePlaintext = extractExpressionTypeSummary({
        contents: {
          kind: "plaintext",
          value: "void handle(Request req)\n\nInferred: from the request body",
        },
      });
      assert.strictEqual(prosePlaintext, "void handle(Request req)");
    });

    it("preserves generic arguments verbatim in MarkupKind.PlainText signatures and inferred-type notes", () => {
      const summary = extractExpressionTypeSummary({
        contents: {
          kind: "plaintext",
          value: "Map<String, Integer> x\n\nCounts by key.",
        },
      });
      assert.strictEqual(summary, "Map<String, Integer> x");

      const inferredGeneric = extractExpressionTypeSummary({
        contents: {
          kind: "plaintext",
          value: "Object items\n\nInferred: Map<String, List<Integer>>",
        },
      });
      assert.strictEqual(
        inferredGeneric,
        "Object items (inferred: Map<String, List<Integer>>)",
      );
    });

    it("supports dynamic 4+ backtick fences containing triple backticks without truncation", () => {
      const summary = extractExpressionTypeSummary({
        header:
          '````groovy\nString s = """```code```"""\n````\n\nIgnored trailing text',
      });
      assert.strictEqual(summary, 'String s = """```code```"""');
    });

    it("falls back to docs when structured header is whitespace-only", () => {
      const summary = extractExpressionTypeSummary({
        header: "   \n\t ",
        docs: "```groovy\nBigDecimal\n```",
      });
      assert.strictEqual(summary, "BigDecimal");
    });

    it("decodes HTML entities without double-unescaping &amp;quot; and strips nested <<script>script> tags", () => {
      const summary = extractExpressionTypeSummary({
        header:
          "<span>Value &amp;quot;ok&amp;quot; &amp; &#39;single&#39; &apos;alt&apos;</span>",
      });
      assert.strictEqual(summary, "Value &quot;ok&quot; & 'single' 'alt'");

      const nested = extractExpressionTypeSummary({
        header: "<<script>script>alert(1)<</script>/script>",
      });
      assert.strictEqual(nested, "alert(1)");
      assert.strictEqual(nested?.includes("<script"), false);
    });

    it("extracts concise signature from legacy LSP MarkupContent", () => {
      const summary = extractExpressionTypeSummary({
        contents: {
          kind: "markdown",
          value: "```groovy\nint count\n```\n\n---\n\nNumber of items.",
        },
      });
      assert.strictEqual(summary, "int count");
    });

    it("returns undefined for empty or null hover payloads", () => {
      assert.strictEqual(extractExpressionTypeSummary(null), undefined);
      assert.strictEqual(extractExpressionTypeSummary({}), undefined);
      assert.strictEqual(
        extractExpressionTypeSummary({
          contents: { kind: "markdown", value: "   " },
        }),
        undefined,
      );
    });
  });

  describe("executeShowExpressionType", () => {
    function makeDeps(options: {
      languageId?: string;
      selectedText?: string;
      isEmpty?: boolean;
      startLine?: number;
      endLine?: number;
      startCharacter?: number;
      endCharacter?: number;
      noEditor?: boolean;
      clientRunning?: boolean;
      rangeHoverCap?: boolean;
      sendRequest?: sinon.SinonStub;
      getText?: sinon.SinonStub;
      isClosed?: boolean;
      version?: number;
      controller?: ReturnType<typeof createShowExpressionTypeController>;
    }) {
      const showInformationMessage = sinon.stub();
      const showWarningMessage = sinon.stub();
      const sendRequest = options.sendRequest ?? sinon.stub().resolves(null);
      const getText =
        options.getText ??
        sinon.stub().returns(options.selectedText ?? "items.size()");
      const tokenSources: Array<{
        token: { isCancellationRequested: boolean };
        cancel: sinon.SinonStub;
        dispose: sinon.SinonStub;
      }> = [];
      const editor = options.noEditor
        ? undefined
        : {
            document: {
              languageId: options.languageId ?? "groovy",
              isClosed: options.isClosed ?? false,
              version: options.version ?? 1,
              uri: { toString: () => "file:///ws/Main.groovy" },
              getText,
            },
            selection: {
              isEmpty: options.isEmpty ?? false,
              start: {
                line: options.startLine ?? 2,
                character: options.startCharacter ?? 4,
              },
              end: {
                line: options.endLine ?? 2,
                character: options.endCharacter ?? 16,
              },
              active: {
                line: options.endLine ?? 2,
                character: options.endCharacter ?? 16,
              },
            },
          };

      const windowObj = {
        activeTextEditor: editor as never,
        showInformationMessage,
        showWarningMessage,
      };

      const controller =
        options.controller ?? createShowExpressionTypeController();

      return {
        deps: {
          window: windowObj,
          getClient: () =>
            options.clientRunning === false
              ? undefined
              : {
                  isRunning: () => true,
                  initializeResult: {
                    capabilities: {
                      experimental: {
                        groovyHover: {
                          rangeHover: options.rangeHoverCap === true,
                        },
                      },
                    },
                  },
                  sendRequest,
                },
          requestInitialStart: sinon.stub().resolves(true),
          createCancellationTokenSource: () => {
            const token = { isCancellationRequested: false };
            const src = {
              token,
              cancel: sinon.stub().callsFake(() => {
                token.isCancellationRequested = true;
              }),
              dispose: sinon.stub(),
            };
            tokenSources.push(src);
            return src as never;
          },
          controller,
        },
        windowObj,
        editor,
        showInformationMessage,
        showWarningMessage,
        sendRequest,
        getText,
        tokenSources,
        controller,
      };
    }

    it("reports when there is no active editor or editor is not Groovy", async () => {
      const noEd = makeDeps({ noEditor: true });
      await executeShowExpressionType(noEd.deps);
      assert.ok(noEd.showInformationMessage.calledWith("No active editor."));

      const nonGroovy = makeDeps({ languageId: "typescript" });
      await executeShowExpressionType(nonGroovy.deps);
      assert.ok(
        nonGroovy.showInformationMessage.calledWith(
          "Active editor is not a Groovy file.",
        ),
      );
    });

    it("rejects selections exceeding 3 lines without calling getText, and > 200 chars without querying server", async () => {
      const getText = sinon.stub().returns("a\nb\nc\nd");
      const tooManyLines = makeDeps({
        getText,
        startLine: 0,
        endLine: 3,
        rangeHoverCap: true,
      });
      await executeShowExpressionType(tooManyLines.deps);
      assert.ok(getText.notCalled, "must check line span before getText");
      assert.ok(tooManyLines.sendRequest.notCalled);
      assert.match(
        tooManyLines.showInformationMessage.firstCall.args[0],
        /maximum 3 lines and 200 characters/,
      );

      const tooLong = makeDeps({
        selectedText: "x".repeat(201),
        rangeHoverCap: true,
      });
      await executeShowExpressionType(tooLong.deps);
      assert.ok(tooLong.sendRequest.notCalled);
      assert.match(
        tooLong.showInformationMessage.firstCall.args[0],
        /maximum 3 lines and 200 characters/,
      );
    });

    it("uses groovy/hover with range and CancellationToken when server advertises rangeHover", async () => {
      const sendRequest = sinon.stub().resolves({
        header: "```groovy\nint\n```",
      });
      const harness = makeDeps({
        selectedText: "items.size()",
        rangeHoverCap: true,
        sendRequest,
      });

      const result = await executeShowExpressionType(harness.deps);
      assert.strictEqual(result, "int");
      assert.ok(sendRequest.calledOnce);
      assert.strictEqual(sendRequest.firstCall.args[0], GROOVY_HOVER_METHOD);
      assert.strictEqual(
        sendRequest.firstCall.args[2],
        harness.tokenSources[0].token,
      );
      assert.ok(harness.tokenSources[0].dispose.calledOnce);
      assert.ok(harness.showInformationMessage.calledOnceWithExactly("int"));
    });

    it("does NOT fall back to receiver textDocument/hover for non-empty selections when rangeHover is unavailable or returns MethodNotFound", async () => {
      // Case 1: server does not advertise rangeHover -> inform user, zero LSP calls
      const noCapSend = sinon.stub().resolves({
        contents: {
          kind: "markdown",
          value: "```groovy\nArrayList<Integer> items\n```",
        },
      });
      const noCap = makeDeps({
        selectedText: "items.size()",
        rangeHoverCap: false,
        sendRequest: noCapSend,
      });
      assert.strictEqual(
        await executeShowExpressionType(noCap.deps),
        undefined,
      );
      assert.ok(noCapSend.notCalled);
      assert.match(
        noCap.showInformationMessage.firstCall.args[0],
        /range-hover support \(groovy\/hover\)/,
      );

      // Case 2: server advertises rangeHover but replies MethodNotFound -> inform user, NO textDocument/hover fallback
      const methodNotFoundSend = sinon
        .stub()
        .rejects(new ResponseError(ErrorCodes.MethodNotFound, "not found"));
      const mnf = makeDeps({
        selectedText: "items.size()",
        rangeHoverCap: true,
        sendRequest: methodNotFoundSend,
      });
      assert.strictEqual(await executeShowExpressionType(mnf.deps), undefined);
      assert.strictEqual(methodNotFoundSend.callCount, 1);
      assert.strictEqual(
        methodNotFoundSend.firstCall.args[0],
        GROOVY_HOVER_METHOD,
      );
      assert.match(
        mnf.showInformationMessage.firstCall.args[0],
        /range-hover support \(groovy\/hover\)/,
      );
    });

    it("suppresses stale results when document version, selection, or newer invocation supersedes an in-flight request", async () => {
      let resolveFirst!: (value: unknown) => void;
      let resolveSecond!: (value: unknown) => void;
      const sendRequest = sinon.stub();
      sendRequest.onFirstCall().returns(
        new Promise((resolve) => {
          resolveFirst = resolve;
        }),
      );
      sendRequest.onSecondCall().returns(
        new Promise((resolve) => {
          resolveSecond = resolve;
        }),
      );

      const harness = makeDeps({
        isEmpty: true,
        sendRequest,
      });

      // Start first request, then edit document version before it resolves -> suppressed
      const p1 = executeShowExpressionType(harness.deps);
      await Promise.resolve();
      harness.editor!.document.version = 2;
      resolveFirst({
        contents: { kind: "markdown", value: "```groovy\nStale\n```" },
      });
      assert.strictEqual(await p1, undefined);
      assert.ok(harness.showInformationMessage.notCalled);

      // Concurrent invocation cancels the first token and suppresses superseded result
      const p2 = executeShowExpressionType(harness.deps);
      await Promise.resolve();
      sendRequest.onThirdCall().resolves({
        contents: { kind: "markdown", value: "```groovy\nFresh\n```" },
      });
      const p3 = executeShowExpressionType(harness.deps);
      assert.ok(harness.tokenSources[1].cancel.calledOnce);
      assert.strictEqual(await p3, "Fresh");

      resolveSecond({
        contents: { kind: "markdown", value: "```groovy\nSuperseded\n```" },
      });
      assert.strictEqual(await p2, undefined);
      assert.strictEqual(harness.showInformationMessage.callCount, 1);
      assert.ok(harness.showInformationMessage.calledOnceWithExactly("Fresh"));
    });

    it("shows warning on LSP failure and stays silent on RequestCancelled", async () => {
      const failing = makeDeps({
        isEmpty: true,
        sendRequest: sinon.stub().rejects(new Error("server crashed")),
      });
      assert.strictEqual(
        await executeShowExpressionType(failing.deps),
        undefined,
      );
      assert.ok(
        failing.showWarningMessage.calledOnceWithExactly(
          "Failed to resolve expression type: server crashed",
        ),
      );
      assert.ok(failing.tokenSources[0].dispose.calledOnce);

      const cancelled = makeDeps({
        isEmpty: true,
        sendRequest: sinon
          .stub()
          .rejects(
            new ResponseError(LSPErrorCodes.RequestCancelled, "cancelled"),
          ),
      });
      assert.strictEqual(
        await executeShowExpressionType(cancelled.deps),
        undefined,
      );
      assert.ok(cancelled.showWarningMessage.notCalled);
      assert.ok(cancelled.showInformationMessage.notCalled);
      assert.ok(cancelled.tokenSources[0].dispose.calledOnce);
    });

    it("queries textDocument/hover at cursor when selection is empty and handles null response", async () => {
      const harness = makeDeps({
        isEmpty: true,
        sendRequest: sinon.stub().resolves(null),
      });
      const result = await executeShowExpressionType(harness.deps);
      assert.strictEqual(result, undefined);
      assert.strictEqual(
        harness.sendRequest.firstCall.args[0],
        "textDocument/hover",
      );
      assert.ok(
        harness.showInformationMessage.calledWith(
          "No expression type available at the current position.",
        ),
      );
    });
  });
});
