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

const RANGE_HOVER_REQUIRED_MESSAGE =
  "Selection expression type requires language server range-hover support (groovy/hover).";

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

function boundSummary(summary: string): string {
  if (summary.length <= MAX_SUMMARY_LENGTH) {
    return summary;
  }
  return `${summary.slice(0, MAX_SUMMARY_LENGTH - 1)}…`;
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
 * Extracts a server-emitted Markdown inferred-type semantic note matching
 * strictly `**Inferred:** \`<type>\`` on a standalone line OUTSIDE fenced code
 * blocks so ordinary Groovydoc prose (e.g. `Inferred: from the request body`)
 * is never misread as an inferred type.
 */
function extractMarkdownInferredTypeNote(
  texts: readonly string[],
): string | undefined {
  for (const text of texts) {
    const lines = text.split(/\r\n|\r|\n/);
    let openFenceLength = 0;
    for (const line of lines) {
      if (openFenceLength === 0) {
        const openMatch = /^\s*(`{3,})[^\n`]*$/.exec(line);
        if (openMatch) {
          openFenceLength = openMatch[1].length;
          continue;
        }
        const match = /^\s*\*\*Inferred:\*\*\s+`([^`\r\n]+)`\s*$/.exec(line);
        if (match) {
          const inferred = match[1].trim();
          if (inferred.length > 0) {
            return inferred;
          }
        }
      } else {
        const closeMatch = /^\s*(`{3,})\s*$/.exec(line);
        if (closeMatch && closeMatch[1].length >= openFenceLength) {
          openFenceLength = 0;
        }
      }
    }
  }
  return undefined;
}

/**
 * Checks whether a single-line plaintext `Inferred:` value looks like a Groovy/Java
 * type expression rather than prose (e.g. rejects `from the request body`, accepts
 * `Map<String, List<Integer>>`, `List<? extends Number>`, `String[]`, `Dog`).
 */
function looksLikeTypeExpression(candidate: string): boolean {
  if (candidate.length === 0) {
    return false;
  }
  // Normalize whitespace around valid type punctuation and generic wildcards.
  const collapsed = candidate
    .replace(/\s*,\s*/g, ",")
    .replace(/\s*([<>|&])\s*/g, "$1")
    .replace(/\?\s+(extends|super)\s+/g, "?$1:");
  // A type expression has no remaining internal whitespace.
  return !/\s/.test(collapsed);
}

/**
 * Extracts raw plaintext signature and an optional immediately-following
 * `Inferred: <type>` note directly from a `MarkupKind.PlainText` LSP hover
 * without Markdown escaping or HTML tag stripping (preserving generics like
 * `Map<String, List<Integer>>`).
 */
function extractRawPlaintextSummary(
  contents: unknown,
): { signature: string; inferred?: string } | undefined {
  const candidate =
    Array.isArray(contents) && contents.length === 1 ? contents[0] : contents;
  if (!candidate || typeof candidate !== "object") {
    return undefined;
  }
  const obj = candidate as { kind?: unknown; value?: unknown };
  if (obj.kind !== "plaintext" || typeof obj.value !== "string") {
    return undefined;
  }
  const lines = obj.value.split(/\r\n|\r|\n/).map((line) => line.trim());

  const sigIndex = lines.findIndex((line) => line.length > 0);
  if (sigIndex < 0) {
    return undefined;
  }
  const signature = lines[sigIndex];

  // Inspect ONLY the next non-empty line immediately after the signature block
  // (skipping blank separator lines, never scanning later doc paragraphs).
  let nextIndex = sigIndex + 1;
  while (nextIndex < lines.length && lines[nextIndex].length === 0) {
    nextIndex++;
  }
  let inferred: string | undefined;
  if (nextIndex < lines.length) {
    const match = /^Inferred:\s+(\S.*)$/.exec(lines[nextIndex]);
    if (match) {
      const value = match[1].trim();
      if (looksLikeTypeExpression(value)) {
        inferred = value;
      }
    }
  }

  return { signature, inferred };
}

const GROOVY_MODIFIERS: ReadonlySet<string> = new Set([
  "public",
  "private",
  "protected",
  "static",
  "final",
  "abstract",
  "synchronized",
  "volatile",
  "transient",
  "native",
  "strictfp",
  "default",
]);

/**
 * Extracts the leading declared type token from a declaration signature such as
 * `final Map<String, Integer> myMap` -> `Map<String, Integer>` or
 * `Object myString` -> `Object`, handling balanced `<...>` generics and `[]`.
 */
function extractDeclaredType(signature: string): string | undefined {
  let rest = signature.trim();
  while (rest.length > 0) {
    const wordMatch = /^([a-zA-Z_$][a-zA-Z0-9_$]*)\s+/.exec(rest);
    if (wordMatch && GROOVY_MODIFIERS.has(wordMatch[1])) {
      rest = rest.slice(wordMatch[0].length).trimStart();
      continue;
    }
    break;
  }
  if (rest.length === 0) {
    return undefined;
  }

  let depth = 0;
  let i = 0;
  while (i < rest.length) {
    const ch = rest[i];
    if (ch === "<") {
      depth++;
    } else if (ch === ">") {
      if (depth > 0) depth--;
    } else if (depth === 0 && /\s/.test(ch)) {
      break;
    }
    i++;
  }
  const token = rest.slice(0, i).trim();
  return token.length > 0 ? token : undefined;
}

/**
 * Determines whether `inferredType` adds new information beyond `baseSummary`
 * by comparing against the declared type token rather than checking whether
 * the variable name contains `inferredType` as a substring.
 */
function shouldAppendInferredType(
  baseSummary: string,
  inferredType: string,
): boolean {
  if (baseSummary === inferredType) {
    return false;
  }
  const declaredType = extractDeclaredType(baseSummary);
  if (!declaredType) {
    return true;
  }
  return declaredType !== inferredType;
}

/**
 * Extracts a concise single-line expression type / signature summary from a
 * structured `groovy/hover` response or standard LSP `Hover` payload.
 */
export function extractExpressionTypeSummary(
  rawHover: unknown,
): string | undefined {
  if (!rawHover || typeof rawHover !== "object") {
    return undefined;
  }

  // Prefer an explicit `expressionType` field when provided by `groovy/hover`.
  const explicit = (rawHover as { expressionType?: unknown }).expressionType;
  if (typeof explicit === "string" && explicit.trim().length > 0) {
    return boundSummary(explicit.trim().replace(/\s+/g, " "));
  }

  let primary: string | undefined;
  const noteSources: string[] = [];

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
    if (trimmedHeader) noteSources.push(trimmedHeader);
    if (trimmedDocs) noteSources.push(trimmedDocs);
  } else {
    const contents = (rawHover as { contents?: unknown }).contents;
    // Preserve raw generic arguments for MarkupKind.PlainText without escaping or tag stripping.
    const plaintext = extractRawPlaintextSummary(contents);
    if (plaintext !== undefined) {
      const summary =
        plaintext.inferred &&
        shouldAppendInferredType(plaintext.signature, plaintext.inferred)
          ? `${plaintext.signature} (inferred: ${plaintext.inferred})`
          : plaintext.signature;
      return boundSummary(summary);
    }

    const extracted = extractRawHoverContents(contents);
    primary = extracted.find((part) => part.trim().length > 0);
    for (const part of extracted) {
      if (part.trim().length > 0) {
        noteSources.push(part);
      }
    }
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

  const baseSummary = fencedCode !== undefined ? lines.join(" ") : lines[0];
  const inferred = extractMarkdownInferredTypeNote(noteSources);
  const summary =
    inferred && shouldAppendInferredType(baseSummary, inferred)
      ? `${baseSummary} (inferred: ${inferred})`
      : baseSummary;

  return boundSummary(summary);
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

/**
 * Tracks monotonic request generation and active cancellation token across
 * invocations so newer requests cancel older in-flight requests and stale
 * responses never surface after editor/selection/document changes.
 */
export interface ShowExpressionTypeController {
  generation: number;
  activeTokenSource?: CancellationTokenSourceLike;
}

export function createShowExpressionTypeController(): ShowExpressionTypeController {
  return { generation: 0 };
}

const defaultController = createShowExpressionTypeController();

export interface ShowExpressionTypeDeps {
  window: Pick<
    typeof vscode.window,
    "activeTextEditor" | "showInformationMessage" | "showWarningMessage"
  >;
  getClient: () => ShowExpressionTypeClient | undefined;
  requestInitialStart: () => Promise<boolean>;
  createCancellationTokenSource?: () => CancellationTokenSourceLike;
  controller?: ShowExpressionTypeController;
}

interface SelectionSnapshot {
  startLine: number;
  startCharacter: number;
  endLine: number;
  endCharacter: number;
  activeLine: number;
  activeCharacter: number;
}

function snapshotSelection(selection: vscode.Selection): SelectionSnapshot {
  return {
    startLine: selection.start.line,
    startCharacter: selection.start.character,
    endLine: selection.end.line,
    endCharacter: selection.end.character,
    activeLine: selection.active.line,
    activeCharacter: selection.active.character,
  };
}

function selectionsMatch(
  selection: vscode.Selection,
  snapshot: SelectionSnapshot,
): boolean {
  return (
    selection.start.line === snapshot.startLine &&
    selection.start.character === snapshot.startCharacter &&
    selection.end.line === snapshot.endLine &&
    selection.end.character === snapshot.endCharacter &&
    selection.active.line === snapshot.activeLine &&
    selection.active.character === snapshot.activeCharacter
  );
}

/**
 * Executes the `groovy.showExpressionType` command for the active Groovy editor.
 */
export async function executeShowExpressionType(
  deps: ShowExpressionTypeDeps,
): Promise<string | undefined> {
  const controller = deps.controller ?? defaultController;
  controller.generation += 1;
  const generation = controller.generation;
  if (controller.activeTokenSource) {
    controller.activeTokenSource.cancel();
    controller.activeTokenSource = undefined;
  }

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
  const initialVersion = initialEditor.document.version;
  const initialSelection = snapshotSelection(initialEditor.selection);

  const isStillCurrent = (): boolean => {
    if (generation !== controller.generation) {
      return false;
    }
    const active = deps.window.activeTextEditor;
    if (!active || active.document.isClosed) {
      return false;
    }
    if (!isGroovyLanguage(active.document.languageId)) {
      return false;
    }
    if (
      normalizeUriForComparison(active.document.uri.toString()) !== initialUri
    ) {
      return false;
    }
    if (active.document.version !== initialVersion) {
      return false;
    }
    return selectionsMatch(active.selection, initialSelection);
  };

  if (!(await deps.requestInitialStart())) {
    return undefined;
  }

  if (!isStillCurrent()) {
    return undefined;
  }

  const editor = deps.window.activeTextEditor!;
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

    const serverCaps = readGroovyHoverServerCapabilities(
      client.initializeResult,
    );
    if (!serverCaps.rangeHover) {
      // Do NOT fall back to textDocument/hover at selection.start for a multi-token
      // selection (e.g. `items.size()` would falsely report `items`'s receiver type).
      deps.window.showInformationMessage(RANGE_HOVER_REQUIRED_MESSAGE);
      return undefined;
    }
  }

  const tokenSource = deps.createCancellationTokenSource?.();
  if (tokenSource) {
    controller.activeTokenSource = tokenSource;
  }
  const token = tokenSource?.token;

  let rawHover: unknown;
  try {
    if (!selection.isEmpty) {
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
          error instanceof ResponseError &&
          error.code === ErrorCodes.MethodNotFound
        ) {
          if (isStillCurrent()) {
            deps.window.showInformationMessage(RANGE_HOVER_REQUIRED_MESSAGE);
          }
          return undefined;
        }
        throw error;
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
    if (!isStillCurrent() || isCancellationOrContentModified(error)) {
      return undefined;
    }
    const message = error instanceof Error ? error.message : "Unknown error";
    deps.window.showWarningMessage(
      `Failed to resolve expression type: ${message}`,
    );
    return undefined;
  } finally {
    if (tokenSource && controller.activeTokenSource === tokenSource) {
      controller.activeTokenSource = undefined;
    }
    tokenSource?.dispose();
  }

  if (!isStillCurrent()) {
    return undefined;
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
