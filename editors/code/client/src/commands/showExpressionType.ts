// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import type * as vscode from "vscode";
import {
  ErrorCodes,
  LSPErrorCodes,
  ResponseError,
} from "vscode-languageserver-protocol";
import {
  extractRawHoverContents,
  GROOVY_HOVER_METHOD,
  type GroovyHoverParams,
  isStructuredHoverResponse,
  MAX_HOVER_SELECTION_CHARS,
  MAX_HOVER_SELECTION_LINES,
  readGroovyHoverServerCapabilities,
  validateHoverSelection,
} from "../features/hover/hoverTrust";
import { normalizeUriForComparison, toProtocolUri } from "../server/uri";

export { SHOW_EXPRESSION_TYPE_COMMAND } from "./constants";

const MAX_SUMMARY_LENGTH = 240;

function isGroovyLanguage(languageId: string | undefined): boolean {
  return languageId === "groovy" || languageId === "jenkinsfile";
}

function stripHtmlTags(input: string): string {
  let out = "";
  let depth = 0;
  for (let i = 0; i < input.length; i++) {
    const ch = input[i];
    if (ch === "<") {
      depth++;
      continue;
    }
    if (ch === ">") {
      if (depth > 0) {
        depth--;
      }
      continue;
    }
    if (depth === 0) {
      out += ch;
    }
  }
  return out;
}

function stripInlineTags(text: string): string {
  // Strip raw HTML tags via a depth-tracking scanner, then decode entities
  // with `&amp;` LAST so `&amp;quot;` decodes once to `&quot;`, not `"`.
  return stripHtmlTags(text)
    .replace(/&nbsp;/g, " ")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&#39;|&apos;/g, "'")
    .replace(/&amp;/g, "&");
}

/**
 * Extracts the body of the first Markdown fenced code block supporting dynamic
 * 3+ backtick fence lengths (so 4-backtick fences containing ` ``` ` do not truncate).
 */
function extractFirstFencedCodeBlock(markdown: string): string | undefined {
  const lines = markdown.split(/\r\n|\r|\n/);
  let openFenceLength = 0;
  const collected: string[] = [];

  for (const line of lines) {
    if (openFenceLength === 0) {
      const openMatch = /^\s*(`{3,})[^\n`]*$/.exec(line);
      if (openMatch) {
        openFenceLength = openMatch[1].length;
      }
      continue;
    }

    const closeMatch = /^\s*(`{3,})\s*$/.exec(line);
    if (closeMatch && closeMatch[1].length >= openFenceLength) {
      return collected.join("\n");
    }
    collected.push(line);
  }

  return undefined;
}

/**
 * Extracts a concise single-line expression type / signature summary from a
 * structured `groovy/hover` response or standard LSP `Hover` payload.
 */
export function extractExpressionTypeSummary(
  rawHover: unknown,
): string | undefined {
  let primary: string | undefined;

  if (isStructuredHoverResponse(rawHover)) {
    const trimmedHeader =
      typeof rawHover.header === "string" && rawHover.header.trim().length > 0
        ? rawHover.header
        : undefined;
    const trimmedDocs =
      typeof rawHover.docs === "string" && rawHover.docs.trim().length > 0
        ? rawHover.docs
        : undefined;
    primary = trimmedHeader ?? trimmedDocs;
  } else if (rawHover && typeof rawHover === "object") {
    const contents = (rawHover as { contents?: unknown }).contents;
    const extracted = extractRawHoverContents(contents);
    primary = extracted.find((part) => part.trim().length > 0);
  }

  if (!primary || primary.trim().length === 0) {
    return undefined;
  }

  const fencedCode = extractFirstFencedCodeBlock(primary);
  const candidate = fencedCode ?? primary;

  const lines = candidate
    .split(/\r\n|\r|\n/)
    .map((line) =>
      (fencedCode !== undefined ? line : stripInlineTags(line)).trim(),
    )
    .filter((line) => line.length > 0 && line !== "---");

  if (lines.length === 0) {
    return undefined;
  }

  const summary = fencedCode !== undefined ? lines.join(" ") : lines[0];
  if (summary.length <= MAX_SUMMARY_LENGTH) {
    return summary;
  }
  return `${summary.slice(0, MAX_SUMMARY_LENGTH - 1)}…`;
}

function isCancellationOrContentModified(error: unknown): boolean {
  if (error instanceof ResponseError) {
    return (
      error.code === LSPErrorCodes.RequestCancelled ||
      error.code === LSPErrorCodes.ContentModified ||
      error.code === LSPErrorCodes.ServerCancelled
    );
  }
  return error instanceof Error && error.name === "CancellationError";
}

export interface ShowExpressionTypeClient {
  initializeResult?: unknown;
  isRunning?: () => boolean;
  sendRequest: (
    method: string,
    params: unknown,
    token?: vscode.CancellationToken,
  ) => Promise<unknown>;
}

export interface CancellationTokenSourceLike {
  readonly token: vscode.CancellationToken;
  cancel(): void;
  dispose(): void;
}

export interface ShowExpressionTypeDeps {
  window: Pick<
    typeof vscode.window,
    "activeTextEditor" | "showInformationMessage" | "showWarningMessage"
  >;
  getClient: () => ShowExpressionTypeClient | undefined;
  requestInitialStart: () => Promise<boolean>;
  createCancellationTokenSource?: () => CancellationTokenSourceLike;
}

/**
 * Executes the `groovy.showExpressionType` command for the active Groovy editor.
 */
export async function executeShowExpressionType(
  deps: ShowExpressionTypeDeps,
): Promise<string | undefined> {
  const initialEditor = deps.window.activeTextEditor;
  if (!initialEditor) {
    deps.window.showInformationMessage("No active editor.");
    return undefined;
  }

  if (!isGroovyLanguage(initialEditor.document.languageId)) {
    deps.window.showInformationMessage("Active editor is not a Groovy file.");
    return undefined;
  }

  const initialUri = normalizeUriForComparison(
    initialEditor.document.uri.toString(),
  );

  if (!(await deps.requestInitialStart())) {
    return undefined;
  }

  // Re-verify the editor and document are still active and open after startup.
  const editor = deps.window.activeTextEditor;
  if (
    !editor ||
    editor.document.isClosed ||
    !isGroovyLanguage(editor.document.languageId) ||
    normalizeUriForComparison(editor.document.uri.toString()) !== initialUri
  ) {
    return undefined;
  }

  const client = deps.getClient();
  if (!client || (client.isRunning && !client.isRunning())) {
    deps.window.showWarningMessage("Groovy Language Server is not running.");
    return undefined;
  }

  const selection = editor.selection;
  const protocolUri = toProtocolUri(editor.document.uri.toString());
  const activePosition = {
    line: selection.active.line,
    character: selection.active.character,
  };
  const startPosition = {
    line: selection.start.line,
    character: selection.start.character,
  };

  if (!selection.isEmpty) {
    // Check line span BEFORE calling document.getText(selection) so Cmd+A on a
    // large file never allocates multi-MB selection strings.
    const lineSpan = selection.end.line - selection.start.line + 1;
    if (
      selection.start.line < 0 ||
      selection.end.line < selection.start.line ||
      lineSpan > MAX_HOVER_SELECTION_LINES
    ) {
      deps.window.showInformationMessage(
        `Selection exceeds the expression type limit (maximum ${MAX_HOVER_SELECTION_LINES} lines and ${MAX_HOVER_SELECTION_CHARS} characters).`,
      );
      return undefined;
    }

    const selectedText = editor.document.getText(selection);
    const check = validateHoverSelection(
      selectedText,
      selection.start.line,
      selection.end.line,
      true,
    );
    if (!check.valid) {
      if (check.reason === "blank") {
        deps.window.showInformationMessage(
          "Select a Groovy expression to inspect its type.",
        );
      } else {
        deps.window.showInformationMessage(
          `Selection exceeds the expression type limit (maximum ${MAX_HOVER_SELECTION_LINES} lines and ${MAX_HOVER_SELECTION_CHARS} characters).`,
        );
      }
      return undefined;
    }
  }

  const tokenSource = deps.createCancellationTokenSource?.();
  const token = tokenSource?.token;

  let rawHover: unknown;
  try {
    if (!selection.isEmpty) {
      const serverCaps = readGroovyHoverServerCapabilities(
        client.initializeResult,
      );
      if (serverCaps.rangeHover) {
        const rangeParams: GroovyHoverParams = {
          textDocument: { uri: protocolUri },
          position: activePosition,
          range: {
            start: startPosition,
            end: {
              line: selection.end.line,
              character: selection.end.character,
            },
          },
        };
        try {
          rawHover = await client.sendRequest(
            GROOVY_HOVER_METHOD,
            rangeParams,
            token,
          );
        } catch (error) {
          if (
            !(error instanceof ResponseError) ||
            error.code !== ErrorCodes.MethodNotFound
          ) {
            throw error;
          }
          // Fall back to standard hover at selection.start (not selection.active,
          // which typically sits past the closing token).
          rawHover = await client.sendRequest(
            "textDocument/hover",
            {
              textDocument: { uri: protocolUri },
              position: startPosition,
            },
            token,
          );
        }
      } else {
        rawHover = await client.sendRequest(
          "textDocument/hover",
          {
            textDocument: { uri: protocolUri },
            position: startPosition,
          },
          token,
        );
      }
    } else {
      rawHover = await client.sendRequest(
        "textDocument/hover",
        {
          textDocument: { uri: protocolUri },
          position: activePosition,
        },
        token,
      );
    }
  } catch (error) {
    if (isCancellationOrContentModified(error)) {
      return undefined;
    }
    const message = error instanceof Error ? error.message : "Unknown error";
    deps.window.showWarningMessage(
      `Failed to resolve expression type: ${message}`,
    );
    return undefined;
  } finally {
    tokenSource?.dispose();
  }

  const summary = extractExpressionTypeSummary(rawHover);
  if (!summary) {
    deps.window.showInformationMessage(
      "No expression type available at the current position.",
    );
    return undefined;
  }

  deps.window.showInformationMessage(summary);
  return summary;
}
