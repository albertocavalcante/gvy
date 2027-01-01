// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import type * as vscode from "vscode";
import type { ProvideHoverSignature } from "vscode-languageclient";
import {
  ErrorCodes,
  LSPErrorCodes,
  ResponseError,
} from "vscode-languageserver-protocol";
import {
  FIND_IMPLEMENTATIONS_AT_LOCATION_COMMAND,
  FIND_REFERENCES_AT_LOCATION_COMMAND,
  NAVIGATE_TO_LOCATION_COMMAND,
  NAVIGATE_TO_SUPER_METHOD_COMMAND,
  NAVIGATE_TO_TYPE_DEFINITION_COMMAND,
  SHOW_DOCS_PANEL_COMMAND,
} from "../../commands/constants";
import { normalizeUriForComparison, toProtocolUri } from "../../server/uri";

/**
 * Strictly vetted commands permitted in hover Part 3 action bars by default
 * (subject to user `groovy.hover.actions.*` settings).
 */
export const BASE_HOVER_COMMAND_IDS = Object.freeze([
  NAVIGATE_TO_LOCATION_COMMAND,
  NAVIGATE_TO_TYPE_DEFINITION_COMMAND,
  NAVIGATE_TO_SUPER_METHOD_COMMAND,
  FIND_IMPLEMENTATIONS_AT_LOCATION_COMMAND,
  FIND_REFERENCES_AT_LOCATION_COMMAND,
  SHOW_DOCS_PANEL_COMMAND,
  "groovy.test.run",
  "groovy.test.runWithCoverage",
  "groovy.runFile",
] as const);

/**
 * Test debug command, permitted in hover Part 3 only when test debugging is
 * supported (`testDebugSupported`) and `groovy.hover.actions.run.enable` is true.
 */
export const DEBUG_TEST_HOVER_COMMAND_ID = "groovy.test.debug" as const;

/**
 * Opt-in AST Explorer command, permitted in hover Part 3 only when
 * `groovy.hover.actions.showAst.enable` is explicitly `true`.
 */
export const SHOW_AST_HOVER_COMMAND_ID = "groovy.ast.show" as const;

/**
 * Complete frozen allowlist of every command ID ever permitted in a hover
 * action bar. No other command ID may appear in `enabledCommands`.
 */
export const ALLOWED_HOVER_COMMAND_IDS = Object.freeze([
  ...BASE_HOVER_COMMAND_IDS,
  DEBUG_TEST_HOVER_COMMAND_ID,
  SHOW_AST_HOVER_COMMAND_ID,
] as const);

export type AllowedHoverCommandId = (typeof ALLOWED_HOVER_COMMAND_IDS)[number];

const RUN_HOVER_COMMAND_IDS: ReadonlySet<string> = new Set([
  "groovy.test.run",
  DEBUG_TEST_HOVER_COMMAND_ID,
  "groovy.test.runWithCoverage",
  "groovy.runFile",
]);

/** Custom LSP request for range-aware / structured Groovy hover responses. */
export const GROOVY_HOVER_METHOD = "groovy/hover";

/** Maximum line span permitted for selection-range expression hover. */
export const MAX_HOVER_SELECTION_LINES = 3;

/** Maximum character length permitted for selection-range expression hover. */
export const MAX_HOVER_SELECTION_CHARS = 200;

/** Maximum input characters scanned for a Part 3 action bar. */
export const MAX_HOVER_ACTION_INPUT_LENGTH = 8192;

/** Maximum number of validated links emitted in a Part 3 action bar. */
export const MAX_HOVER_ACTION_LINKS = 5;

/** Maximum character length for a sanitized Part 3 link tooltip. */
export const MAX_HOVER_ACTION_TOOLTIP_LENGTH = 160;

/**
 * Structural 3-part hover payload:
 * - `header` (Part 1): provenance breadcrumb + signature + deprecation.
 * - `docs` (Part 2): untrusted documentation + footer (always `isTrusted = false`).
 * - `actions` (Part 3): quick action links restricted to `ALLOWED_HOVER_COMMAND_IDS`.
 */
export interface HoverPayloadParts {
  header?: string | null;
  docs?: string | null;
  actions?: string | null;
}

/**
 * Minimal structural shape matching `vscode.MarkdownString` so pure unit tests
 * can exercise trust isolation without loading the VS Code extension host.
 */
export interface MarkdownStringLike {
  value: string;
  isTrusted?: boolean | { readonly enabledCommands: readonly string[] };
  supportHtml?: boolean;
  supportThemeIcons?: boolean;
}

export interface HoverActionToggleOptions {
  /** Enable Part 3 action bar rendering (default: `true`). */
  actionsEnabled?: boolean;
  /** Allow test/file run commands in Part 3 (default: `true`). */
  runActionsEnabled?: boolean;
  /** Whether test debugging is currently supported by the client (default: `false`). */
  testDebugSupported?: boolean;
  /** Allow Go to Type Definition navigation links in Part 3 (default: `true`). */
  gotoTypeDefEnabled?: boolean;
  /** Allow Go to Super Method navigation links in Part 3 (default: `true`). */
  superMethodEnabled?: boolean;
  /** Allow Implementations links in Part 3 (default: `true`). */
  implementationsEnabled?: boolean;
  /** Allow References links in Part 3 (default: `true`). */
  referencesEnabled?: boolean;
  /** Allow `groovy.ast.show` in Part 3 (default: `false`). */
  showAstEnabled?: boolean;
}

export interface HoverTrustOptions<
  T extends MarkdownStringLike = MarkdownStringLike,
> extends HoverActionToggleOptions {
  /** Allow VS Code theme-colored `<span>` chrome in Part 1 (default: `true`). */
  themeColors?: boolean;
  /** Factory for constructing each `MarkdownString` instance. */
  createMarkdownString?: (value: string) => T;
}

export interface GroovyHoverClientCapabilities {
  /** Client renders Part 1 / Part 2 / Part 3 with independent trust boundaries. */
  trustIsolatedParts: true;
  /** Client supports VS Code allowlisted inline `<span style="...">` accents in Part 1. */
  themeColors: true;
  /** Client supports `groovy/hover` selection-range expression hover requests. */
  rangeHover: true;
  /** Client supports Part 3 action links restricted to `allowedActionCommands`. */
  actions: true;
  /** Exact command IDs the client can allow in Part 3 action bars. */
  allowedActionCommands: readonly AllowedHoverCommandId[];
}

export interface GroovyHoverServerCapabilities {
  /** Server implements the custom `groovy/hover` range-hover request. */
  rangeHover: boolean;
  /** Server emits trust-isolated multi-part hover contents. */
  trustIsolatedParts: boolean;
}

export interface LspPosition {
  line: number;
  character: number;
}

export interface LspRange {
  start: LspPosition;
  end: LspPosition;
}

export interface GroovyHoverParams {
  textDocument: { uri: string };
  position: LspPosition;
  range?: LspRange;
}

export interface StructuredHoverResponse {
  header?: string | null;
  docs?: string | null;
  actions?: string | null;
  expressionType?: string | null;
  range?: LspRange | null;
}

export interface HoverSelectionCheck {
  valid: boolean;
  reason?:
    | "empty"
    | "outside"
    | "invalid-range"
    | "blank"
    | "too-many-lines"
    | "too-long";
}

export interface HoverFeatureSettings {
  enabled: boolean;
  themeColors: boolean;
  selectionRange: boolean;
  actionsEnabled: boolean;
  runActionsEnabled: boolean;
  testDebugSupported: boolean;
  gotoTypeDefEnabled: boolean;
  superMethodEnabled: boolean;
  implementationsEnabled: boolean;
  referencesEnabled: boolean;
  showAstEnabled: boolean;
}

/**
 * Resolves the active subset of `ALLOWED_HOVER_COMMAND_IDS` permitted for Part 3
 * based on user settings and client feature gates. Never returns any command
 * outside `ALLOWED_HOVER_COMMAND_IDS`.
 */
export function resolveActiveHoverCommands(
  options: HoverActionToggleOptions = {},
): readonly AllowedHoverCommandId[] {
  if (options.actionsEnabled === false) {
    return Object.freeze([]);
  }
  const allowRun = options.runActionsEnabled !== false;
  const allowDebug = allowRun && options.testDebugSupported === true;
  const allowGotoTypeDef = options.gotoTypeDefEnabled !== false;
  const allowSuperMethod = options.superMethodEnabled !== false;
  const allowImplementations = options.implementationsEnabled !== false;
  const allowReferences = options.referencesEnabled !== false;
  const allowShowAst = options.showAstEnabled === true;

  return Object.freeze(
    ALLOWED_HOVER_COMMAND_IDS.filter((id) => {
      if (id === SHOW_AST_HOVER_COMMAND_ID) {
        return allowShowAst;
      }
      if (id === DEBUG_TEST_HOVER_COMMAND_ID) {
        return allowDebug;
      }
      if (RUN_HOVER_COMMAND_IDS.has(id)) {
        return allowRun;
      }
      if (id === NAVIGATE_TO_TYPE_DEFINITION_COMMAND) {
        return allowGotoTypeDef;
      }
      if (id === NAVIGATE_TO_SUPER_METHOD_COMMAND) {
        return allowSuperMethod;
      }
      if (id === NAVIGATE_TO_LOCATION_COMMAND) {
        // Generic navigation is only permitted when both specific navigation
        // toggles remain enabled; disabling either restricts Part 3 to the
        // specific command that is still enabled.
        return allowGotoTypeDef && allowSuperMethod;
      }
      if (id === FIND_IMPLEMENTATIONS_AT_LOCATION_COMMAND) {
        return allowImplementations;
      }
      if (id === FIND_REFERENCES_AT_LOCATION_COMMAND) {
        return allowReferences;
      }
      if (id === SHOW_DOCS_PANEL_COMMAND) {
        return true;
      }
      return false;
    }),
  );
}

/**
 * Builds the static `capabilities.experimental.groovyHover` capability payload
 * sent during LSP `initialize`. Runtime user setting toggles are enforced
 * dynamically by the client middleware and pushed via `workspace/didChangeConfiguration`.
 */
export function buildGroovyHoverClientCapabilities(): GroovyHoverClientCapabilities {
  return {
    trustIsolatedParts: true,
    themeColors: true,
    rangeHover: true,
    actions: true,
    allowedActionCommands: ALLOWED_HOVER_COMMAND_IDS,
  };
}

/**
 * Reads `capabilities.experimental.groovyHover` from an LSP `InitializeResult`.
 */
export function readGroovyHoverServerCapabilities(
  initializeResult: unknown,
): GroovyHoverServerCapabilities {
  if (!initializeResult || typeof initializeResult !== "object") {
    return { rangeHover: false, trustIsolatedParts: false };
  }
  const caps = (initializeResult as { capabilities?: unknown }).capabilities;
  if (!caps || typeof caps !== "object") {
    return { rangeHover: false, trustIsolatedParts: false };
  }
  const experimental = (caps as { experimental?: unknown }).experimental;
  if (!experimental || typeof experimental !== "object") {
    return { rangeHover: false, trustIsolatedParts: false };
  }
  const groovyHover = (experimental as { groovyHover?: unknown }).groovyHover;
  if (!groovyHover || typeof groovyHover !== "object") {
    return { rangeHover: false, trustIsolatedParts: false };
  }
  const record = groovyHover as {
    rangeHover?: unknown;
    trustIsolatedParts?: unknown;
  };
  return {
    rangeHover: record.rangeHover === true,
    trustIsolatedParts: record.trustIsolatedParts === true,
  };
}

/**
 * Validates whether a selection satisfies the selection-range hover guardrail:
 * valid non-negative range, non-empty, non-blank, cursor within selection,
 * ≤ 3 lines, and ≤ 200 chars.
 */
export function validateHoverSelection(
  selectedText: string,
  startLine: number,
  endLine: number,
  containsCursor = true,
): HoverSelectionCheck {
  if (
    !Number.isInteger(startLine) ||
    !Number.isInteger(endLine) ||
    startLine < 0 ||
    endLine < startLine
  ) {
    return { valid: false, reason: "invalid-range" };
  }
  if (!containsCursor) {
    return { valid: false, reason: "outside" };
  }
  if (selectedText.length === 0) {
    return { valid: false, reason: "empty" };
  }
  if (selectedText.trim().length === 0) {
    return { valid: false, reason: "blank" };
  }
  const lineSpan = endLine - startLine + 1;
  const textLines = selectedText.split(/\r\n|\r|\n/).length;
  if (
    lineSpan > MAX_HOVER_SELECTION_LINES ||
    textLines > MAX_HOVER_SELECTION_LINES
  ) {
    return { valid: false, reason: "too-many-lines" };
  }
  if (selectedText.length > MAX_HOVER_SELECTION_CHARS) {
    return { valid: false, reason: "too-long" };
  }
  return { valid: true };
}

const SAFE_COMMAND_ID_PATTERN = /^[a-zA-Z0-9._-]+$/;
// Strict RFC3986 percent-encoded query allowlist: rejects `(`, `)`, `<`, `>`,
// `"`, `'`, `[`, `]`, `|`, `·`, whitespace, control chars, `\`, `&`, `#`, and malformed `%`.
const SAFE_COMMAND_QUERY_PATTERN =
  /^(?:[A-Za-z0-9\-._~:@!+,;=/]|%[0-9A-Fa-f]{2})*$/;

/**
 * Validates that a link target in Part 3 is strictly `command:<allowedId>` (with
 * optional `?query` matching the strict character allowlist) where `<allowedId>`
 * is verbatim in `allowedCommands`.
 */
export function isAllowedCommandUri(
  rawUrl: string,
  allowedCommands: ReadonlySet<string>,
): boolean {
  if (rawUrl.length === 0 || !rawUrl.startsWith("command:")) {
    return false;
  }
  const afterScheme = rawUrl.slice("command:".length);
  if (afterScheme.length === 0) {
    return false;
  }
  const queryIndex = afterScheme.indexOf("?");
  const commandId =
    queryIndex >= 0 ? afterScheme.slice(0, queryIndex) : afterScheme;
  if (
    !SAFE_COMMAND_ID_PATTERN.test(commandId) ||
    !allowedCommands.has(commandId)
  ) {
    return false;
  }
  if (queryIndex >= 0) {
    const query = afterScheme.slice(queryIndex + 1);
    if (!SAFE_COMMAND_QUERY_PATTERN.test(query)) {
      return false;
    }
  }
  return true;
}

function stripControlChars(value: string): string {
  let out = "";
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    if (code >= 0x20 && code !== 0x7f) {
      out += value[i];
    }
  }
  return out;
}

/**
 * Strips HTML-like `<...>` spans using a depth-tracking O(N) character scanner
 * so nested/malformed tags such as `<<script>script>` leave zero `<`, `>`, or
 * residual tag tokens behind.
 */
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

function sanitizeActionLabel(rawLabel: string): string {
  return stripHtmlTags(stripControlChars(rawLabel))
    .replace(/[[\]"`\\|·]/g, "")
    .replace(/\s+/g, " ")
    .trim();
}

function sanitizeActionTooltip(rawTooltip: string): string {
  const cleaned = stripHtmlTags(stripControlChars(rawTooltip))
    .replace(/['"\\]/g, "")
    .replace(/\s+/g, " ")
    .trim();
  if (cleaned.length <= MAX_HOVER_ACTION_TOOLTIP_LENGTH) {
    return cleaned;
  }
  return cleaned.slice(0, MAX_HOVER_ACTION_TOOLTIP_LENGTH).trimEnd();
}

interface ParsedActionLink {
  label: string;
  url: string;
  tooltip?: string;
}

/**
 * Strictly O(N) bounded extractor for Part 3 action bar Markdown.
 *
 * Extracts ONLY validated inline `[label](command:<allowedId>[?query] ["tooltip"])`
 * links up to `MAX_HOVER_ACTION_LINKS` (5). All surrounding non-link text, raw HTML,
 * reference-style links, malformed fragments, and disallowed command URIs are
 * discarded completely so token-recombination link smuggling is impossible by construction.
 */
export function sanitizeActionBarMarkdown(
  raw: string,
  allowedCommands: ReadonlySet<string>,
): string {
  if (!raw || raw.trim().length === 0 || allowedCommands.size === 0) {
    return "";
  }

  const limit = Math.min(raw.length, MAX_HOVER_ACTION_INPUT_LENGTH);
  const links: ParsedActionLink[] = [];
  const groupBreakBefore: boolean[] = [];
  let sawGroupPipe = false;
  let i = 0;

  while (i < limit && links.length < MAX_HOVER_ACTION_LINKS) {
    const ch = raw[i];
    if (ch === "|") {
      if (links.length > 0) {
        sawGroupPipe = true;
      }
      i++;
      continue;
    }
    if (ch !== "[") {
      i++;
      continue;
    }

    // Parse `[label]` in a single non-backtracking pass (no nested `[` or newlines).
    let labelEnd = -1;
    let j = i + 1;
    while (j < limit) {
      const c = raw[j];
      if (c === "]") {
        labelEnd = j;
        break;
      }
      if (c === "[" || c === "\r" || c === "\n") {
        break;
      }
      j++;
    }
    if (labelEnd < 0) {
      // Advance directly to where the scan stopped (or `j` if it hit `[`) — strict O(N).
      i = j < limit && raw[j] === "[" ? j : j + 1;
      continue;
    }

    const openParen = labelEnd + 1;
    if (openParen >= limit || raw[openParen] !== "(") {
      i = openParen;
      continue;
    }

    // Parse `(destination [title])` in a single non-backtracking pass.
    let p = openParen + 1;
    while (p < limit && (raw[p] === " " || raw[p] === "\t")) {
      p++;
    }

    let url = "";
    let validDest = false;
    if (p < limit && raw[p] === "<") {
      const urlStart = p + 1;
      p++;
      while (
        p < limit &&
        raw[p] !== ">" &&
        raw[p] !== "<" &&
        raw[p] !== "\r" &&
        raw[p] !== "\n"
      ) {
        p++;
      }
      if (p < limit && raw[p] === ">") {
        url = raw.slice(urlStart, p);
        p++;
        validDest = true;
      }
    } else {
      const urlStart = p;
      while (
        p < limit &&
        raw[p] !== ")" &&
        raw[p] !== " " &&
        raw[p] !== "\t" &&
        raw[p] !== "\r" &&
        raw[p] !== "\n"
      ) {
        p++;
      }
      if (p > urlStart) {
        url = raw.slice(urlStart, p);
        validDest = true;
      }
    }

    if (!validDest) {
      i = p < limit && raw[p] === "[" ? p : p + 1;
      continue;
    }

    while (p < limit && (raw[p] === " " || raw[p] === "\t")) {
      p++;
    }

    let rawTooltip: string | undefined;
    if (p < limit && (raw[p] === '"' || raw[p] === "'")) {
      const quote = raw[p];
      const titleStart = p + 1;
      p++;
      while (
        p < limit &&
        raw[p] !== quote &&
        raw[p] !== "\r" &&
        raw[p] !== "\n"
      ) {
        p++;
      }
      if (p < limit && raw[p] === quote) {
        rawTooltip = raw.slice(titleStart, p);
        p++;
        while (p < limit && (raw[p] === " " || raw[p] === "\t")) {
          p++;
        }
      } else {
        i = p < limit && raw[p] === "[" ? p : p + 1;
        continue;
      }
    }

    if (p >= limit || raw[p] !== ")") {
      i = p < limit && raw[p] === "[" ? p : p + 1;
      continue;
    }

    const rawLabel = raw.slice(i + 1, labelEnd);
    i = p + 1;

    if (!isAllowedCommandUri(url, allowedCommands)) {
      continue;
    }
    const cleanLabel = sanitizeActionLabel(rawLabel);
    if (cleanLabel.length === 0) {
      continue;
    }
    const cleanTooltip =
      rawTooltip !== undefined ? sanitizeActionTooltip(rawTooltip) : undefined;
    links.push({
      label: cleanLabel,
      url,
      tooltip:
        cleanTooltip && cleanTooltip.length > 0 ? cleanTooltip : undefined,
    });
    groupBreakBefore.push(sawGroupPipe);
    sawGroupPipe = false;
  }

  if (links.length === 0) {
    return "";
  }

  let output = "";
  for (let idx = 0; idx < links.length; idx++) {
    if (idx > 0) {
      output += groupBreakBefore[idx] ? " | " : " · ";
    }
    const link = links[idx];
    output += link.tooltip
      ? `[${link.label}](${link.url} "${link.tooltip}")`
      : `[${link.label}](${link.url})`;
  }
  return output;
}

function createFallbackMarkdownString(value: string): MarkdownStringLike {
  return {
    value,
    isTrusted: false,
    supportHtml: false,
    supportThemeIcons: false,
  };
}

/**
 * Builds trust-isolated VS Code hover `MarkdownString[]` parts from a 3-part
 * payload:
 * - Part 1 (Header + Signature + Deprecation): `isTrusted = { enabledCommands: [] }`
 *   (or `false` when `themeColors === false`), `supportHtml = false`, `supportThemeIcons = false`.
 * - Part 2 (Untrusted Documentation + Footer): `isTrusted = false`, `supportHtml = false`,
 *   `supportThemeIcons = false`.
 * - Part 3 (Action Bar): `isTrusted = { enabledCommands: [...activeAllowed] }`,
 *   `supportHtml = false`, `supportThemeIcons = true`, sanitized against `activeAllowed`.
 *
 * Empty or blank parts are omitted so single-part hovers render without extra dividers.
 */
export function buildTrustIsolatedHoverParts<
  T extends MarkdownStringLike = MarkdownStringLike,
>(parts: HoverPayloadParts, options: HoverTrustOptions<T> = {}): T[] {
  const createMd =
    options.createMarkdownString ??
    (createFallbackMarkdownString as (value: string) => T);
  const result: T[] = [];

  if (typeof parts.header === "string" && parts.header.trim().length > 0) {
    const part1 = createMd(parts.header);
    part1.isTrusted =
      options.themeColors === false ? false : { enabledCommands: [] };
    part1.supportHtml = false;
    part1.supportThemeIcons = false;
    result.push(part1);
  }

  if (typeof parts.docs === "string" && parts.docs.trim().length > 0) {
    const part2 = createMd(parts.docs);
    part2.isTrusted = false;
    part2.supportHtml = false;
    part2.supportThemeIcons = false;
    result.push(part2);
  }

  if (
    options.actionsEnabled !== false &&
    typeof parts.actions === "string" &&
    parts.actions.trim().length > 0
  ) {
    const activeCommands = resolveActiveHoverCommands(options);
    const allowedSet = new Set<string>(activeCommands);
    const sanitizedActions = sanitizeActionBarMarkdown(
      parts.actions,
      allowedSet,
    );
    if (sanitizedActions.length > 0) {
      const part3 = createMd(sanitizedActions);
      part3.isTrusted = { enabledCommands: [...activeCommands] };
      part3.supportHtml = false;
      part3.supportThemeIcons = true;
      result.push(part3);
    }
  }

  return result;
}

/**
 * Builds strictly untrusted `MarkdownString[]` parts for legacy single-part
 * hover responses so untrusted documentation never receives `isTrusted`.
 */
export function buildUntrustedMarkdownParts<
  T extends MarkdownStringLike = MarkdownStringLike,
>(values: readonly string[], createMarkdownString?: (value: string) => T): T[] {
  const createMd =
    createMarkdownString ??
    (createFallbackMarkdownString as (value: string) => T);
  const result: T[] = [];
  for (const value of values) {
    if (value.trim().length === 0) {
      continue;
    }
    const md = createMd(value);
    md.isTrusted = false;
    md.supportHtml = false;
    md.supportThemeIcons = false;
    result.push(md);
  }
  return result;
}

/** Type guard for a structured 3-part `groovy/hover` response object. */
export function isStructuredHoverResponse(
  value: unknown,
): value is StructuredHoverResponse {
  if (!value || typeof value !== "object") {
    return false;
  }
  const record = value as Record<string, unknown>;
  return (
    typeof record.header === "string" ||
    typeof record.docs === "string" ||
    typeof record.actions === "string"
  );
}

const SAFE_FENCE_LANGUAGE_PATTERN = /^[a-zA-Z0-9_+-]+$/;

export function wrapDynamicCodeFence(
  code: string,
  rawLanguage: string,
): string {
  const language = SAFE_FENCE_LANGUAGE_PATTERN.test(rawLanguage)
    ? rawLanguage
    : "";
  let longestRun = 0;
  let currentRun = 0;
  for (let i = 0; i < code.length; i++) {
    if (code[i] === "`") {
      currentRun++;
      if (currentRun > longestRun) {
        longestRun = currentRun;
      }
    } else {
      currentRun = 0;
    }
  }
  const fence = "`".repeat(Math.max(3, longestRun + 1));
  return `${fence}${language}\n${code}\n${fence}`;
}

function escapePlaintextAsMarkdown(text: string): string {
  return text.replace(/[\\`*_{}[\]()#+\-.!|<>~]/g, "\\$&");
}

function extractSingleHoverContent(item: unknown): string {
  if (typeof item === "string") {
    return item;
  }
  if (item && typeof item === "object") {
    const obj = item as {
      value?: unknown;
      language?: unknown;
      kind?: unknown;
    };
    if (typeof obj.value === "string") {
      if (typeof obj.language === "string" && obj.language.length > 0) {
        return obj.value.trim().length > 0
          ? wrapDynamicCodeFence(obj.value, obj.language)
          : "";
      }
      if (obj.kind === "plaintext") {
        return obj.value.trim().length > 0
          ? escapePlaintextAsMarkdown(obj.value)
          : "";
      }
      return obj.value;
    }
  }
  return "";
}

/**
 * Extracts markdown strings from LSP or VS Code `Hover.contents`.
 * Preserves positional slots for arrays so `[header, "", actions]` never shifts
 * Part 3 actions into Part 2 docs.
 */
export function extractRawHoverContents(contents: unknown): string[] {
  if (contents === null || contents === undefined) {
    return [];
  }
  if (Array.isArray(contents)) {
    const slots = contents.map(extractSingleHoverContent);
    return slots.some((slot) => slot.trim().length > 0) ? slots : [];
  }
  const single = extractSingleHoverContent(contents);
  return single.trim().length > 0 ? [single] : [];
}

export interface HoverVscodeFactories<
  TMd extends MarkdownStringLike = vscode.MarkdownString,
  TRange = vscode.Range,
  THover = vscode.Hover,
> {
  createMarkdownString: (value: string) => TMd;
  createRange: (
    startLine: number,
    startCharacter: number,
    endLine: number,
    endCharacter: number,
  ) => TRange;
  createHover: (contents: TMd[], range?: TRange) => THover;
}

function toVscodeRange<TRange>(
  range: LspRange | null | undefined,
  createRange: HoverVscodeFactories<MarkdownStringLike, TRange>["createRange"],
): TRange | undefined {
  if (!range || !range.start || !range.end) {
    return undefined;
  }
  return createRange(
    range.start.line,
    range.start.character,
    range.end.line,
    range.end.character,
  );
}

/**
 * Maps positional slots from a `trustIsolatedParts`-capable server strictly:
 * index 0 -> Part 1 (header), index 1 -> Part 2 (docs), index 2 -> Part 3 (actions).
 * Any extra slots at index >= 3 are dropped (never promoted into trusted Part 3).
 */
function buildPartsFromSlots<TMd extends MarkdownStringLike>(
  slots: readonly string[],
  options: Omit<HoverTrustOptions<TMd>, "createMarkdownString">,
  createMarkdownString: (value: string) => TMd,
): TMd[] {
  return buildTrustIsolatedHoverParts(
    {
      header: slots[0],
      docs: slots.length >= 2 ? slots[1] : undefined,
      actions: slots.length >= 3 ? slots[2] : undefined,
    },
    {
      ...options,
      createMarkdownString,
    },
  );
}

/**
 * Converts a raw `groovy/hover` response (either structured `{ header, docs, actions }`
 * or standard LSP `Hover`) into a trust-isolated VS Code `Hover`.
 */
export function convertGroovyHoverResponse<
  TMd extends MarkdownStringLike,
  TRange,
  THover,
>(
  raw: unknown,
  options: Omit<HoverTrustOptions<TMd>, "createMarkdownString"> & {
    trustIsolatedParts?: boolean;
  },
  factories: HoverVscodeFactories<TMd, TRange, THover>,
): THover | null {
  if (!raw || typeof raw !== "object") {
    return null;
  }

  if (isStructuredHoverResponse(raw)) {
    const range = toVscodeRange(raw.range, factories.createRange);
    if (!options.trustIsolatedParts) {
      // Server advertised rangeHover without trustIsolatedParts: omit action
      // links and keep header/docs strictly untrusted (`isTrusted = false`).
      const untrusted = buildUntrustedMarkdownParts(
        [raw.header, raw.docs].filter(
          (part): part is string => typeof part === "string",
        ),
        factories.createMarkdownString,
      );
      return untrusted.length > 0
        ? factories.createHover(untrusted, range)
        : null;
    }
    const parts = buildTrustIsolatedHoverParts(
      {
        header: raw.header,
        docs: raw.docs,
        actions: raw.actions,
      },
      {
        ...options,
        createMarkdownString: factories.createMarkdownString,
      },
    );
    if (parts.length === 0) {
      return null;
    }
    return factories.createHover(parts, range);
  }

  const lspHover = raw as { contents?: unknown; range?: LspRange | null };
  const rawContents = extractRawHoverContents(lspHover.contents);
  if (rawContents.length === 0) {
    return null;
  }

  const range = toVscodeRange(lspHover.range, factories.createRange);
  if (options.trustIsolatedParts) {
    const parts = buildPartsFromSlots(
      rawContents,
      options,
      factories.createMarkdownString,
    );
    return parts.length > 0 ? factories.createHover(parts, range) : null;
  }

  const untrusted = buildUntrustedMarkdownParts(
    rawContents,
    factories.createMarkdownString,
  );
  return untrusted.length > 0 ? factories.createHover(untrusted, range) : null;
}

/**
 * Rebuilds a `vscode.Hover` returned by `textDocument/hover` so trust boundaries
 * are strictly enforced. Responses from servers advertising
 * `experimental.groovyHover.trustIsolatedParts` are mapped strictly to the 3-part
 * model (including 1-part header-only hovers for undocumented symbols); legacy
 * responses remain strictly untrusted (`isTrusted = false`).
 */
export function isolateHoverTrust<
  TMd extends MarkdownStringLike,
  TRange,
  THover extends { contents: unknown; range?: TRange },
>(
  hover: THover | null | undefined,
  options: Omit<HoverTrustOptions<TMd>, "createMarkdownString"> & {
    trustIsolatedParts?: boolean;
  },
  factories: HoverVscodeFactories<TMd, TRange, THover>,
): THover | null | undefined {
  if (!hover) {
    return hover;
  }

  const rawContents = extractRawHoverContents(hover.contents);
  if (rawContents.length === 0) {
    return null;
  }

  if (options.trustIsolatedParts) {
    const parts = buildPartsFromSlots(
      rawContents,
      options,
      factories.createMarkdownString,
    );
    return parts.length > 0 ? factories.createHover(parts, hover.range) : null;
  }

  const untrusted = buildUntrustedMarkdownParts(
    rawContents,
    factories.createMarkdownString,
  );
  return untrusted.length > 0
    ? factories.createHover(untrusted, hover.range)
    : null;
}

export function isCancellationOrContentModified(error: unknown): boolean {
  if (error instanceof ResponseError) {
    return (
      error.code === LSPErrorCodes.RequestCancelled ||
      error.code === LSPErrorCodes.ContentModified ||
      error.code === LSPErrorCodes.ServerCancelled
    );
  }
  return error instanceof Error && error.name === "CancellationError";
}

export interface HoverMiddlewareDependencies {
  getClient: () =>
    | {
        initializeResult?: unknown;
        sendRequest: (
          method: string,
          params: unknown,
          token?: vscode.CancellationToken,
        ) => Promise<unknown>;
      }
    | undefined;
  getHoverSettings: () => HoverFeatureSettings;
  getActiveTextEditor: () => vscode.TextEditor | undefined;
  factories: HoverVscodeFactories<
    vscode.MarkdownString,
    vscode.Range,
    vscode.Hover
  >;
}

/**
 * Creates the `provideHover` middleware hook for `LanguageClientOptions`.
 *
 * - Honors `groovy.hover.enabled` and cancellation tokens before/after awaits.
 * - Guards line span and cursor containment BEFORE allocating selection text.
 * - Routes short active selections (≤ 3 lines and ≤ 200 chars) through `groovy/hover`
 *   when `groovy.hover.selectionRange.enable` is `true` and the server advertises
 *   `experimental.groovyHover.rangeHover`, falling back cleanly to `textDocument/hover`
 *   when `MethodNotFound` or `null` is returned.
 * - Enforces 3-part trust isolation on every returned `vscode.Hover`.
 */
export function createHoverMiddleware(
  deps: HoverMiddlewareDependencies,
): (
  document: vscode.TextDocument,
  position: vscode.Position,
  token: vscode.CancellationToken,
  next: ProvideHoverSignature,
) => Promise<vscode.Hover | null | undefined> {
  return async (document, position, token, next) => {
    if (token.isCancellationRequested) {
      return null;
    }

    const settings = deps.getHoverSettings();
    if (!settings.enabled) {
      return null;
    }

    const client = deps.getClient();
    const serverCaps = readGroovyHoverServerCapabilities(
      client?.initializeResult,
    );
    const trustOptions = {
      themeColors: settings.themeColors,
      actionsEnabled: settings.actionsEnabled,
      runActionsEnabled: settings.runActionsEnabled,
      testDebugSupported: settings.testDebugSupported,
      gotoTypeDefEnabled: settings.gotoTypeDefEnabled,
      superMethodEnabled: settings.superMethodEnabled,
      implementationsEnabled: settings.implementationsEnabled,
      referencesEnabled: settings.referencesEnabled,
      showAstEnabled: settings.showAstEnabled,
      trustIsolatedParts: serverCaps.trustIsolatedParts,
    };

    if (settings.selectionRange && serverCaps.rangeHover && client) {
      const editor = deps.getActiveTextEditor();
      if (
        editor &&
        !editor.selection.isEmpty &&
        normalizeUriForComparison(editor.document.uri.toString()) ===
          normalizeUriForComparison(document.uri.toString())
      ) {
        const selection = editor.selection;
        const lineSpan = selection.end.line - selection.start.line + 1;
        // Guard containment and line count BEFORE calling document.getText(selection)
        // so Cmd+A on a large file never allocates multi-MB selection strings.
        if (
          selection.start.line >= 0 &&
          selection.end.line >= selection.start.line &&
          lineSpan <= MAX_HOVER_SELECTION_LINES &&
          selection.contains(position)
        ) {
          const selectedText = document.getText(selection);
          const check = validateHoverSelection(
            selectedText,
            selection.start.line,
            selection.end.line,
            true,
          );
          if (check.valid) {
            const params: GroovyHoverParams = {
              textDocument: { uri: toProtocolUri(document.uri.toString()) },
              position: { line: position.line, character: position.character },
              range: {
                start: {
                  line: selection.start.line,
                  character: selection.start.character,
                },
                end: {
                  line: selection.end.line,
                  character: selection.end.character,
                },
              },
            };
            try {
              const raw = await client.sendRequest(
                GROOVY_HOVER_METHOD,
                params,
                token,
              );
              if (token.isCancellationRequested) {
                return null;
              }
              const converted = convertGroovyHoverResponse(
                raw,
                trustOptions,
                deps.factories,
              );
              if (converted) {
                return converted;
              }
              // Fall back to standard hover when groovy/hover returns null for a non-expression selection.
            } catch (error) {
              if (
                token.isCancellationRequested ||
                isCancellationOrContentModified(error)
              ) {
                return null;
              }
              if (
                !(error instanceof ResponseError) ||
                error.code !== ErrorCodes.MethodNotFound
              ) {
                throw error;
              }
              // Fall back to standard textDocument/hover if server does not implement groovy/hover.
            }
          }
        }
      }
    }

    if (token.isCancellationRequested) {
      return null;
    }

    let hover: vscode.Hover | null | undefined;
    try {
      hover = await next(document, position, token);
    } catch (error) {
      if (
        token.isCancellationRequested ||
        isCancellationOrContentModified(error)
      ) {
        return null;
      }
      throw error;
    }

    if (token.isCancellationRequested) {
      return null;
    }
    return isolateHoverTrust(hover, trustOptions, deps.factories);
  };
}
