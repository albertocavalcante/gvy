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
  executeShowExpressionType,
  extractExpressionTypeSummary,
} from "../../../src/commands/showExpressionType";
import { GROOVY_HOVER_METHOD } from "../../../src/features/hover/hoverTrust";

describe("commands/showExpressionType", () => {
  describe("extractExpressionTypeSummary", () => {
    it("extracts concise signature from structured hover header code block", () => {
      const summary = extractExpressionTypeSummary({
        header:
          '<span style="color:var(--vscode-descriptionForeground);">java.util</span>\n```groovy\nList<String>\n```',
        docs: "Collection of strings",
      });
      assert.strictEqual(summary, "List<String>");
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
    }) {
      const showInformationMessage = sinon.stub();
      const showWarningMessage = sinon.stub();
      const sendRequest = options.sendRequest ?? sinon.stub().resolves(null);
      const getText =
        options.getText ??
        sinon.stub().returns(options.selectedText ?? "items.size()");
      const disposeToken = sinon.stub();
      const token = { isCancellationRequested: false };
      const editor = options.noEditor
        ? undefined
        : {
            document: {
              languageId: options.languageId ?? "groovy",
              isClosed: options.isClosed ?? false,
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

      return {
        deps: {
          window: {
            activeTextEditor: editor as never,
            showInformationMessage,
            showWarningMessage,
          },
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
          createCancellationTokenSource: () => ({
            token: token as never,
            cancel: sinon.stub(),
            dispose: disposeToken,
          }),
        },
        showInformationMessage,
        showWarningMessage,
        sendRequest,
        getText,
        disposeToken,
        token,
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
      assert.strictEqual(sendRequest.firstCall.args[2], harness.token);
      assert.ok(harness.disposeToken.calledOnce);
      assert.ok(harness.showInformationMessage.calledOnceWithExactly("int"));
    });

    it("falls back to textDocument/hover at selection.start (not selection.active) on MethodNotFound or missing capability", async () => {
      const sendRequest = sinon.stub();
      sendRequest
        .onFirstCall()
        .rejects(new ResponseError(ErrorCodes.MethodNotFound, "not found"));
      sendRequest.onSecondCall().resolves({
        contents: { kind: "markdown", value: "```groovy\nString\n```" },
      });

      const harness = makeDeps({
        selectedText: "user.name",
        startLine: 2,
        startCharacter: 4,
        endLine: 2,
        endCharacter: 13,
        rangeHoverCap: true,
        sendRequest,
      });

      const result = await executeShowExpressionType(harness.deps);
      assert.strictEqual(result, "String");
      assert.strictEqual(sendRequest.callCount, 2);
      assert.strictEqual(sendRequest.firstCall.args[0], GROOVY_HOVER_METHOD);
      assert.strictEqual(sendRequest.secondCall.args[0], "textDocument/hover");
      assert.deepStrictEqual(sendRequest.secondCall.args[1].position, {
        line: 2,
        character: 4,
      });

      const fallbackSend = sinon.stub().resolves({
        contents: { kind: "markdown", value: "```groovy\nboolean\n```" },
      });
      const noCap = makeDeps({
        selectedText: "flag",
        startLine: 5,
        startCharacter: 2,
        endLine: 5,
        endCharacter: 6,
        rangeHoverCap: false,
        sendRequest: fallbackSend,
      });
      assert.strictEqual(
        await executeShowExpressionType(noCap.deps),
        "boolean",
      );
      assert.strictEqual(fallbackSend.firstCall.args[0], "textDocument/hover");
      assert.deepStrictEqual(fallbackSend.firstCall.args[1].position, {
        line: 5,
        character: 2,
      });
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
      assert.ok(failing.disposeToken.calledOnce);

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
      assert.ok(cancelled.disposeToken.calledOnce);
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
