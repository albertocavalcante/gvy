// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as crypto from "node:crypto";
import { containsControlChars } from "../../commands/navigateToLocation";
import {
  extractRawHoverContents,
  isStructuredHoverResponse,
  type LspRange,
  wrapDynamicCodeFence,
} from "./hoverTrust";

/** Maximum Markdown input length rendered per section (64 KiB). */
export const MAX_DOCS_MARKDOWN_LENGTH = 65_536;

/** Maximum length accepted for external HTTP(S) documentation URLs. */
export const MAX_EXTERNAL_URL_LENGTH = 2048;

/** Default empty-state prompt displayed when no symbol documentation is loaded. */
export const DOCS_PANEL_EMPTY_MESSAGE =
  "Place the cursor on a Groovy symbol to view its documentation.";

const MAX_BLOCKQUOTE_DEPTH = 4;
const MAX_INLINE_DEPTH = 4;
const MAX_LINK_TITLE_LENGTH = 256;
const MAX_URL_PAREN_DEPTH = 8;
const SAFE_FENCE_LANGUAGE_PATTERN = /^[a-zA-Z0-9_+-]+$/;
const SAFE_NONCE_PATTERN = /^[A-Za-z0-9+/=_-]{8,128}$/;

/**
 * Strict allowlist matching `VsCodeSpanStyle.VSCODE_STYLE_REGEX` from gls,
 * restricted exclusively to VS Code CSS theme variables (`var(--vscode-...)`)
 * with zero raw hex or named colors.
 */
const ALLOWLISTED_VSCODE_SPAN_STYLE_REGEX =
  /^(color:var\(--vscode(?:-[a-zA-Z0-9]+)+\);)?(background-color:var\(--vscode(?:-[a-zA-Z0-9]+)+\);)?(display:inline-block;)?(border-radius:[0-9]{1,2}px;)?$/;

export interface DocsLocation {
  readonly uri: string;
  readonly line: number;
  readonly character: number;
}

export interface ProvenanceSpan {
  readonly text: string;
  readonly className: string;
}

export interface DocsPanelContent {
  readonly provenanceSpans?: readonly ProvenanceSpan[];
  readonly headerMarkdown?: string;
  readonly docsMarkdown?: string;
  readonly footerMarkdown?: string;
  readonly plaintext?: string;
  /**
   * True when `docsMarkdown` comes from a single-part hover payload (which may
   * embed Band 1/2 `VSCODE_RICH` spans); false for trust-isolated Part 2 docs.
   */
  readonly allowVsCodeSpansInDocs?: boolean;
}

export interface DocsHistoryEntry {
  readonly uri: string;
  readonly line: number;
  readonly character: number;
  readonly selectionRange?: LspRange;
  readonly documentVersion?: number;
  readonly content: DocsPanelContent;
  readonly sourceLocation?: DocsLocation;
}

export type DocsPanelViewStatus = "empty" | "loading" | "ready" | "error";

export interface DocsPanelRenderState {
  readonly status: DocsPanelViewStatus;
  readonly pinned: boolean;
  readonly canGoBack: boolean;
  readonly canGoForward: boolean;
  readonly canJumpToSource?: boolean;
  readonly entry?: DocsHistoryEntry;
  readonly message?: string;
}

export interface RenderDocsMarkdownOptions {
  /**
   * When `true`, strictly allowlisted `VSCODE_RICH` theme-token `<span>`
   * wrappers (with zero nested `<`/`>`) are mapped to safe theme-native CSS
   * classes. All other HTML remains unconditionally escaped.
   */
  readonly allowVsCodeSpans?: boolean;
}

/**
 * Escapes all HTML special characters (`&`, `<`, `>`, `"`, `'`) unconditionally
 * so raw HTML/script/style/img markup can never be interpreted by the webview.
 */
export function escapeHtml(input: string): string {
  let out = "";
  for (let i = 0; i < input.length; i++) {
    const ch = input[i];
    switch (ch) {
      case "&":
        out += "&amp;";
        break;
      case "<":
        out += "&lt;";
        break;
      case ">":
        out += "&gt;";
        break;
      case '"':
        out += "&quot;";
        break;
      case "'":
        out += "&#39;";
        break;
      default:
        out += ch;
        break;
    }
  }
  return out;
}

/**
 * Decodes ONLY the fixed HTML entity set emitted by `VsCodeSpanStyle.span` /
 * `CodeFence.escapeHtml` on already-matched allowlisted span text, decoding
 * `&amp;` LAST so double-encoded entities like `&amp;lt;` decode once to `&lt;`.
 */
function decodeFixedHtmlEntities(input: string): string {
  return input
    .replace(/&nbsp;/g, " ")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&#39;|&apos;/g, "'")
    .replace(/&amp;/g, "&");
}

const FIXED_PROSE_ENTITIES: ReadonlyArray<{
  readonly entity: string;
  readonly safeHtml: string;
}> = [
  { entity: "&lt;", safeHtml: "&lt;" },
  { entity: "&gt;", safeHtml: "&gt;" },
  { entity: "&quot;", safeHtml: "&quot;" },
  { entity: "&#39;", safeHtml: "&#39;" },
  { entity: "&apos;", safeHtml: "&#39;" },
  { entity: "&nbsp;", safeHtml: " " },
  { entity: "&amp;", safeHtml: "&amp;" },
];

function matchFixedProseEntityAt(
  text: string,
  index: number,
): { readonly length: number; readonly safeHtml: string } | undefined {
  for (const item of FIXED_PROSE_ENTITIES) {
    if (text.startsWith(item.entity, index)) {
      return { length: item.entity.length, safeHtml: item.safeHtml };
    }
  }
  return undefined;
}

/**
 * Strictly validates external documentation URLs.
 * Allows ONLY `https://` and `http://` URLs within `MAX_EXTERNAL_URL_LENGTH`,
 * with a non-empty hostname, no control characters, and no embedded userinfo
 * (`username`/`password`). Rejects `javascript:`, `data:`, `command:`, `file:`,
 * `vscode:`, userinfo phishing URLs, protocol-relative URLs, and malformed strings.
 */
export function sanitizeExternalHttpUrl(rawUrl: string): string | undefined {
  if (typeof rawUrl !== "string") {
    return undefined;
  }
  const trimmed = rawUrl.trim();
  if (
    trimmed.length === 0 ||
    trimmed.length > MAX_EXTERNAL_URL_LENGTH ||
    containsControlChars(trimmed)
  ) {
    return undefined;
  }
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    return undefined;
  }
  if (parsed.protocol !== "https:" && parsed.protocol !== "http:") {
    return undefined;
  }
  if (
    parsed.hostname.length === 0 ||
    parsed.username.length > 0 ||
    parsed.password.length > 0
  ) {
    return undefined;
  }
  return parsed.toString();
}

function classifyAllowlistedVsCodeSpan(style: string): {
  className: string;
  isPill: boolean;
} {
  const isPill =
    style.includes("display:inline-block;") && style.includes("border-radius:");
  if (isPill) {
    if (style.includes("background-color:var(--vscode-badge-background);")) {
      return { className: "docs-badge docs-badge-origin", isPill: true };
    }
    if (style.includes("color:var(--vscode-editorWarning-foreground);")) {
      return { className: "docs-badge docs-badge-warning", isPill: true };
    }
    if (style.includes("color:var(--vscode-symbolIcon-interfaceForeground);")) {
      return { className: "docs-badge docs-badge-accent", isPill: true };
    }
    return { className: "docs-badge", isPill: true };
  }

  if (style.includes("color:var(--vscode-editorWarning-foreground);")) {
    return { className: "docs-tone-warning", isPill: false };
  }
  if (style.includes("color:var(--vscode-symbolIcon-interfaceForeground);")) {
    return { className: "docs-tone-accent", isPill: false };
  }
  return { className: "docs-tone-muted", isPill: false };
}

interface ParsedVsCodeSpan {
  readonly endIndex: number;
  readonly text: string;
  readonly className: string;
}

/**
 * Parses a single strictly allowlisted `VSCODE_RICH` `<span>` starting at
 * `startIndex` in strictly linear time. Rejects any non-allowlisted CSS
 * property, raw hex/named color, extra attribute, or nested `<`/`>` character.
 */
function parseAllowlistedVsCodeSpanAt(
  text: string,
  startIndex: number,
  state: { noMoreCloseSpan: boolean },
): ParsedVsCodeSpan | undefined {
  const openPrefix = '<span style="';
  const closeTag = "</span>";
  if (state.noMoreCloseSpan || !text.startsWith(openPrefix, startIndex)) {
    return undefined;
  }

  const styleStart = startIndex + openPrefix.length;
  const openEnd = text.indexOf('">', styleStart);
  if (openEnd <= styleStart) {
    return undefined;
  }

  const style = text.slice(styleStart, openEnd);
  if (
    style.length === 0 ||
    style.includes("<") ||
    style.includes(">") ||
    style.includes('"') ||
    !ALLOWLISTED_VSCODE_SPAN_STYLE_REGEX.test(style)
  ) {
    return undefined;
  }

  const innerStart = openEnd + 2;
  const closeIndex = text.indexOf(closeTag, innerStart);
  if (closeIndex < 0) {
    state.noMoreCloseSpan = true;
    return undefined;
  }

  const rawInner = text.slice(innerStart, closeIndex);
  if (
    rawInner.length === 0 ||
    rawInner.includes("<") ||
    rawInner.includes(">")
  ) {
    return undefined;
  }

  const { className, isPill } = classifyAllowlistedVsCodeSpan(style);
  const decoded = decodeFixedHtmlEntities(rawInner);
  const displayText = isPill ? decoded.trim() : decoded;
  if (displayText.length === 0) {
    return undefined;
  }

  return {
    endIndex: closeIndex + closeTag.length,
    text: displayText,
    className,
  };
}

/**
 * Parses a Band 1 provenance line consisting exclusively of 1+ allowlisted
 * `VSCODE_RICH` `<span>` elements separated by horizontal whitespace.
 */
function parseBand1ProvenanceLine(line: string): ProvenanceSpan[] | undefined {
  const trimmed = line.trim();
  if (!trimmed.startsWith('<span style="')) {
    return undefined;
  }
  const spans: ProvenanceSpan[] = [];
  const state = { noMoreCloseSpan: false };
  let i = 0;

  while (i < trimmed.length) {
    while (i < trimmed.length && (trimmed[i] === " " || trimmed[i] === "\t")) {
      i++;
    }
    if (i >= trimmed.length) {
      break;
    }
    const parsed = parseAllowlistedVsCodeSpanAt(trimmed, i, state);
    if (!parsed) {
      return undefined;
    }
    spans.push({ text: parsed.text, className: parsed.className });
    i = parsed.endIndex;
  }

  return spans.length > 0 ? spans : undefined;
}

function isWordChar(ch: string | undefined): boolean {
  if (!ch) {
    return false;
  }
  const code = ch.charCodeAt(0);
  return (
    (code >= 48 && code <= 57) ||
    (code >= 65 && code <= 90) ||
    (code >= 97 && code <= 122) ||
    code === 95
  );
}

function isAsciiPunctuation(ch: string): boolean {
  return "\\`*_{}[]()#+-.!|<>~\"'".includes(ch);
}

function countLeadingSpaces(line: string): number {
  let count = 0;
  while (count < line.length && line[count] === " ") {
    count++;
  }
  return count;
}

function parseOpeningFence(
  line: string,
): { fenceLen: number; language: string } | undefined {
  const indent = countLeadingSpaces(line);
  if (indent > 3) {
    return undefined;
  }
  let pos = indent;
  while (pos < line.length && line[pos] === "`") {
    pos++;
  }
  const fenceLen = pos - indent;
  if (fenceLen < 3) {
    return undefined;
  }
  const info = line.slice(pos).trim();
  if (info.includes("`")) {
    return undefined;
  }
  const spaceIdx = info.search(/\s/);
  const rawLang = spaceIdx >= 0 ? info.slice(0, spaceIdx) : info;
  const language = SAFE_FENCE_LANGUAGE_PATTERN.test(rawLang) ? rawLang : "";
  return { fenceLen, language };
}

function isClosingFence(line: string, minFenceLen: number): boolean {
  const indent = countLeadingSpaces(line);
  if (indent > 3) {
    return false;
  }
  let pos = indent;
  while (pos < line.length && line[pos] === "`") {
    pos++;
  }
  if (pos - indent < minFenceLen) {
    return false;
  }
  while (pos < line.length) {
    if (line[pos] !== " " && line[pos] !== "\t") {
      return false;
    }
    pos++;
  }
  return true;
}

function isHorizontalRule(line: string): boolean {
  const indent = countLeadingSpaces(line);
  if (indent > 3) {
    return false;
  }
  let marker = "";
  let count = 0;
  for (let i = indent; i < line.length; i++) {
    const ch = line[i];
    if (ch === " " || ch === "\t") {
      continue;
    }
    if (ch !== "-" && ch !== "*" && ch !== "_") {
      return false;
    }
    if (marker === "") {
      marker = ch;
    } else if (ch !== marker) {
      return false;
    }
    count++;
  }
  return count >= 3;
}

function parseHeading(
  line: string,
): { level: number; text: string } | undefined {
  const indent = countLeadingSpaces(line);
  if (indent > 3) {
    return undefined;
  }
  let pos = indent;
  while (pos < line.length && line[pos] === "#" && pos - indent < 6) {
    pos++;
  }
  const level = pos - indent;
  if (level === 0) {
    return undefined;
  }
  if (pos < line.length && line[pos] !== " " && line[pos] !== "\t") {
    return undefined;
  }
  let content = line.slice(pos).trim();
  let end = content.length;
  while (end > 0 && content[end - 1] === "#") {
    end--;
  }
  if (end < content.length && (end === 0 || content[end - 1] === " ")) {
    content = content.slice(0, end).trimEnd();
  }
  return { level, text: content };
}

function parseBlockquoteLine(line: string): string | undefined {
  const indent = countLeadingSpaces(line);
  if (indent > 3 || line[indent] !== ">") {
    return undefined;
  }
  const after = indent + 1;
  if (after < line.length && line[after] === " ") {
    return line.slice(after + 1);
  }
  return line.slice(after);
}

function parseUnorderedListItem(line: string): string | undefined {
  const indent = countLeadingSpaces(line);
  if (indent > 3) {
    return undefined;
  }
  const bullet = line[indent];
  if (bullet !== "-" && bullet !== "*" && bullet !== "+") {
    return undefined;
  }
  const next = line[indent + 1];
  if (next !== " " && next !== "\t") {
    return undefined;
  }
  return line.slice(indent + 2).trimStart();
}

function parseOrderedListItem(
  line: string,
): { startNumber: number; text: string } | undefined {
  const indent = countLeadingSpaces(line);
  if (indent > 3) {
    return undefined;
  }
  let pos = indent;
  while (
    pos < line.length &&
    pos - indent < 9 &&
    line.charCodeAt(pos) >= 48 &&
    line.charCodeAt(pos) <= 57
  ) {
    pos++;
  }
  if (pos === indent || pos >= line.length) {
    return undefined;
  }
  const delimiter = line[pos];
  if (delimiter !== "." && delimiter !== ")") {
    return undefined;
  }
  const next = line[pos + 1];
  if (next !== " " && next !== "\t") {
    return undefined;
  }
  const startNumber = Number.parseInt(line.slice(indent, pos), 10);
  return {
    startNumber,
    text: line.slice(pos + 2).trimStart(),
  };
}

interface ParsedInlineLink {
  readonly endIndex: number;
  readonly label: string;
  readonly url: string;
  readonly title?: string;
}

interface InlineLinkScanState {
  noMoreCloseBracket: boolean;
  noMoreCloseParen: boolean;
  lastCloseParenIndex?: number;
}

/**
 * Parses `[label](url ["title"])` starting at `startIndex` (`text[startIndex] === "["`)
 * in a single bounded, non-backtracking scan. Returns `undefined` if malformed.
 */
function parseInlineLinkAt(
  text: string,
  startIndex: number,
  state: InlineLinkScanState,
): ParsedInlineLink | undefined {
  if (state.noMoreCloseBracket || state.noMoreCloseParen) {
    return undefined;
  }
  const len = text.length;
  if (state.lastCloseParenIndex === undefined) {
    state.lastCloseParenIndex = text.lastIndexOf(")");
  }
  if (state.lastCloseParenIndex <= startIndex + 2) {
    state.noMoreCloseParen = true;
    return undefined;
  }

  let j = startIndex + 1;
  let labelEnd = -1;
  while (j < len) {
    const ch = text[j];
    if (ch === "\\" && j + 1 < len) {
      j += 2;
      continue;
    }
    if (ch === "]") {
      labelEnd = j;
      break;
    }
    if (ch === "[") {
      return undefined;
    }
    j++;
  }
  if (labelEnd < 0) {
    state.noMoreCloseBracket = true;
    return undefined;
  }

  const openParen = labelEnd + 1;
  if (openParen >= len || text[openParen] !== "(") {
    return undefined;
  }
  if (state.lastCloseParenIndex <= openParen) {
    state.noMoreCloseParen = true;
    return undefined;
  }

  const scanLimit = Math.min(
    len,
    openParen + 1 + MAX_EXTERNAL_URL_LENGTH + MAX_LINK_TITLE_LENGTH,
  );
  let p = openParen + 1;
  while (p < scanLimit && (text[p] === " " || text[p] === "\t")) {
    p++;
  }

  let url: string;
  if (p < scanLimit && text[p] === "<") {
    const urlStart = p + 1;
    const urlLimit = Math.min(scanLimit, urlStart + MAX_EXTERNAL_URL_LENGTH);
    p++;
    while (p < urlLimit && text[p] !== ">" && text[p] !== "<") {
      p++;
    }
    if (p >= urlLimit || text[p] !== ">") {
      return undefined;
    }
    url = text.slice(urlStart, p);
    p++;
  } else {
    const urlStart = p;
    const urlLimit = Math.min(scanLimit, urlStart + MAX_EXTERNAL_URL_LENGTH);
    let parenDepth = 0;
    while (p < urlLimit && text[p] !== " " && text[p] !== "\t") {
      if (text[p] === "(") {
        parenDepth++;
        if (parenDepth > MAX_URL_PAREN_DEPTH) {
          return undefined;
        }
      } else if (text[p] === ")") {
        if (parenDepth === 0) {
          break;
        }
        parenDepth--;
      }
      p++;
    }
    if (
      p === urlLimit &&
      p < len &&
      text[p] !== ")" &&
      text[p] !== " " &&
      text[p] !== "\t"
    ) {
      return undefined;
    }
    url = text.slice(urlStart, p);
  }

  while (p < scanLimit && (text[p] === " " || text[p] === "\t")) {
    p++;
  }

  let title: string | undefined;
  if (p < scanLimit && (text[p] === '"' || text[p] === "'")) {
    const quote = text[p];
    const titleStart = p + 1;
    const titleLimit = Math.min(scanLimit, titleStart + MAX_LINK_TITLE_LENGTH);
    p++;
    while (p < titleLimit && text[p] !== quote) {
      p++;
    }
    if (p >= titleLimit || text[p] !== quote) {
      return undefined;
    }
    title = text.slice(titleStart, p);
    p++;
    while (p < scanLimit && (text[p] === " " || text[p] === "\t")) {
      p++;
    }
  }

  if (p >= scanLimit || text[p] !== ")") {
    if (p >= len) {
      state.noMoreCloseParen = true;
    }
    return undefined;
  }

  return {
    endIndex: p + 1,
    label: text.slice(startIndex + 1, labelEnd),
    url,
    title,
  };
}

function findMatchingCodeSpanEnd(
  text: string,
  fromIndex: number,
  tickCount: number,
): number {
  const len = text.length;
  let pos = fromIndex;
  while (pos < len) {
    if (text[pos] === "`") {
      const start = pos;
      while (pos < len && text[pos] === "`") {
        pos++;
      }
      if (pos - start === tickCount) {
        return start;
      }
      continue;
    }
    pos++;
  }
  return -1;
}

function findEmphasisClose(
  text: string,
  fromIndex: number,
  marker: "**" | "__" | "*" | "_",
): number {
  const len = text.length;
  const markerLen = marker.length;
  const ch = marker[0];
  let pos = fromIndex;
  while (pos + markerLen <= len) {
    if (text[pos] === "\\" && pos + 1 < len) {
      pos += 2;
      continue;
    }
    if (text[pos] === "`") {
      const tickStart = pos;
      while (pos < len && text[pos] === "`") {
        pos++;
      }
      const closeTicks = findMatchingCodeSpanEnd(text, pos, pos - tickStart);
      if (closeTicks >= 0) {
        pos = closeTicks + (pos - tickStart);
        continue;
      }
      continue;
    }
    if (text[pos] === ch) {
      const runStart = pos;
      while (pos < len && text[pos] === ch) {
        pos++;
      }
      const runLen = pos - runStart;
      if (runLen === markerLen && runStart > fromIndex) {
        const prevChar = text[runStart - 1];
        const nextChar = text[runStart + markerLen];
        const validBoundary = ch !== "_" || !isWordChar(nextChar);
        if (prevChar !== " " && prevChar !== "\t" && validBoundary) {
          return runStart;
        }
      }
      continue;
    }
    pos++;
  }
  return -1;
}

/**
 * Strictly O(N) inline Markdown renderer with unconditional HTML escaping.
 */
function renderInlineMarkdown(
  text: string,
  allowLinks = true,
  depth = 0,
  allowVsCodeSpans = false,
): string {
  const len = text.length;
  let out = "";
  let i = 0;

  const linkState: InlineLinkScanState = {
    noMoreCloseBracket: false,
    noMoreCloseParen: false,
  };
  const spanState = { noMoreCloseSpan: false };
  const unclosedCodeTicks = new Set<number>();
  const unclosedEmphasis = new Set<string>();

  while (i < len) {
    const ch = text[i];

    // Backslash escape for ASCII punctuation.
    if (ch === "\\" && i + 1 < len && isAsciiPunctuation(text[i + 1])) {
      out += escapeHtml(text[i + 1]);
      i += 2;
      continue;
    }

    // Allowlisted VSCODE_RICH theme-colored span (only when enabled).
    if (allowVsCodeSpans && ch === "<") {
      const parsedSpan = parseAllowlistedVsCodeSpanAt(text, i, spanState);
      if (parsedSpan) {
        out += `<span class="${parsedSpan.className}">${escapeHtml(parsedSpan.text)}</span>`;
        i = parsedSpan.endIndex;
        continue;
      }
    }

    // Inline code span (dynamic backtick run matching).
    if (ch === "`") {
      const tickStart = i;
      while (i < len && text[i] === "`") {
        i++;
      }
      const tickCount = i - tickStart;
      if (!unclosedCodeTicks.has(tickCount)) {
        const closeIndex = findMatchingCodeSpanEnd(text, i, tickCount);
        if (closeIndex >= 0) {
          let code = text.slice(i, closeIndex);
          if (
            code.length >= 2 &&
            code.startsWith(" ") &&
            code.endsWith(" ") &&
            code.trim().length > 0
          ) {
            code = code.slice(1, -1);
          }
          out += `<code>${escapeHtml(code)}</code>`;
          i = closeIndex + tickCount;
          continue;
        }
        unclosedCodeTicks.add(tickCount);
      }
      out += "`".repeat(tickCount);
      continue;
    }

    // Image syntax `![alt](url)`: never emit `<img>` (CSP img-src 'none'); render escaped alt text only.
    if (ch === "!" && i + 1 < len && text[i + 1] === "[") {
      const parsedImage = parseInlineLinkAt(text, i + 1, linkState);
      if (parsedImage) {
        out += escapeHtml(parsedImage.label);
        i = parsedImage.endIndex;
        continue;
      }
    }

    // Inline link `[label](url ["title"])`.
    if (allowLinks && ch === "[") {
      const parsedLink = parseInlineLinkAt(text, i, linkState);
      if (parsedLink) {
        const safeUrl = sanitizeExternalHttpUrl(parsedLink.url);
        const labelHtml =
          depth < MAX_INLINE_DEPTH
            ? renderInlineMarkdown(
                parsedLink.label,
                false,
                depth + 1,
                allowVsCodeSpans,
              )
            : escapeHtml(parsedLink.label);
        if (safeUrl) {
          const escapedUrl = escapeHtml(safeUrl);
          const tooltipText =
            parsedLink.title && parsedLink.title.trim().length > 0
              ? `${parsedLink.title.trim()} (${safeUrl})`
              : safeUrl;
          // Use `href="#"` so VS Code's window-level click interceptor does not
          // open the external URL a second time alongside our postMessage handler.
          out += `<a href="#" data-external-url="${escapedUrl}" title="${escapeHtml(tooltipText)}" rel="noopener noreferrer">${labelHtml}</a>`;
        } else {
          out += labelHtml;
        }
        i = parsedLink.endIndex;
        continue;
      }
    }

    // Strong (`**...**` or `__...__`) and Emphasis (`*...*` or `_..._`).
    if (depth < MAX_INLINE_DEPTH && (ch === "*" || ch === "_")) {
      const isDouble = i + 1 < len && text[i + 1] === ch;
      const marker: "**" | "__" | "*" | "_" = isDouble
        ? ch === "*"
          ? "**"
          : "__"
        : ch === "*"
          ? "*"
          : "_";
      const markerLen = marker.length;
      const prevChar = i > 0 ? text[i - 1] : undefined;
      const nextChar = text[i + markerLen];
      const validOpen =
        nextChar !== undefined &&
        nextChar !== " " &&
        nextChar !== "\t" &&
        nextChar !== ch &&
        (ch !== "_" || !isWordChar(prevChar));

      if (validOpen && !unclosedEmphasis.has(marker)) {
        const closeIndex = findEmphasisClose(text, i + markerLen, marker);
        if (closeIndex > i + markerLen) {
          const inner = text.slice(i + markerLen, closeIndex);
          const tag = isDouble ? "strong" : "em";
          out += `<${tag}>${renderInlineMarkdown(inner, allowLinks, depth + 1, allowVsCodeSpans)}</${tag}>`;
          i = closeIndex + markerLen;
          continue;
        }
        unclosedEmphasis.add(marker);
      }
    }

    // Decode fixed Markdown prose HTML entities (e.g. GLS MarkdownSanitizer's
    // `List&lt;String&gt;`) once and emit their safe escaped HTML form so prose
    // generics do not double-escape while code spans and raw `<tags>` stay verbatim.
    if (ch === "&") {
      const entity = matchFixedProseEntityAt(text, i);
      if (entity) {
        out += entity.safeHtml;
        i += entity.length;
        continue;
      }
    }

    out += escapeHtml(ch);
    i++;
  }

  return out;
}

function renderMarkdownBlocks(
  lines: readonly string[],
  depth: number,
  allowVsCodeSpans: boolean,
): string {
  const htmlParts: string[] = [];
  let i = 0;

  while (i < lines.length) {
    const line = lines[i];

    // Blank line.
    if (line.trim().length === 0) {
      i++;
      continue;
    }

    // Fenced code block (dynamic 3+ backticks).
    const openFence = parseOpeningFence(line);
    if (openFence) {
      const codeLines: string[] = [];
      i++;
      while (
        i < lines.length &&
        !isClosingFence(lines[i], openFence.fenceLen)
      ) {
        codeLines.push(lines[i]);
        i++;
      }
      if (i < lines.length) {
        i++;
      }
      const langAttr = openFence.language
        ? ` class="language-${escapeHtml(openFence.language)}"`
        : "";
      htmlParts.push(
        `<pre class="code-block"><code${langAttr}>${escapeHtml(codeLines.join("\n"))}</code></pre>`,
      );
      continue;
    }

    // Horizontal rule.
    if (isHorizontalRule(line)) {
      htmlParts.push("<hr />");
      i++;
      continue;
    }

    // Heading (# .. ######).
    const heading = parseHeading(line);
    if (heading) {
      htmlParts.push(
        `<h${heading.level}>${renderInlineMarkdown(heading.text, true, 0, allowVsCodeSpans)}</h${heading.level}>`,
      );
      i++;
      continue;
    }

    // Blockquote (`> ...`), bounded nesting depth.
    if (parseBlockquoteLine(line) !== undefined) {
      const quoteLines: string[] = [];
      while (i < lines.length) {
        const quoted = parseBlockquoteLine(lines[i]);
        if (quoted === undefined) {
          break;
        }
        quoteLines.push(quoted);
        i++;
      }
      const inner =
        depth < MAX_BLOCKQUOTE_DEPTH
          ? renderMarkdownBlocks(quoteLines, depth + 1, allowVsCodeSpans)
          : `<p>${escapeHtml(quoteLines.join("\n"))}</p>`;
      htmlParts.push(`<blockquote>${inner}</blockquote>`);
      continue;
    }

    // Unordered list (`- `, `* `, `+ `).
    if (parseUnorderedListItem(line) !== undefined) {
      const items: string[] = [];
      while (i < lines.length) {
        const item = parseUnorderedListItem(lines[i]);
        if (item === undefined) {
          break;
        }
        items.push(
          `<li>${renderInlineMarkdown(item, true, 0, allowVsCodeSpans)}</li>`,
        );
        i++;
      }
      htmlParts.push(`<ul>${items.join("")}</ul>`);
      continue;
    }

    // Ordered list (`1. `, `2) `, ...).
    const firstOrdered = parseOrderedListItem(line);
    if (firstOrdered !== undefined) {
      const items: string[] = [];
      while (i < lines.length) {
        const item = parseOrderedListItem(lines[i]);
        if (item === undefined) {
          break;
        }
        items.push(
          `<li>${renderInlineMarkdown(item.text, true, 0, allowVsCodeSpans)}</li>`,
        );
        i++;
      }
      const startAttr =
        firstOrdered.startNumber !== 1
          ? ` start="${firstOrdered.startNumber}"`
          : "";
      htmlParts.push(`<ol${startAttr}>${items.join("")}</ol>`);
      continue;
    }

    // Paragraph: collect contiguous non-block lines.
    const paragraphLines: string[] = [];
    while (i < lines.length) {
      const current = lines[i];
      if (
        current.trim().length === 0 ||
        parseOpeningFence(current) !== undefined ||
        isHorizontalRule(current) ||
        parseHeading(current) !== undefined ||
        parseBlockquoteLine(current) !== undefined ||
        parseUnorderedListItem(current) !== undefined ||
        parseOrderedListItem(current) !== undefined
      ) {
        break;
      }
      paragraphLines.push(current);
      i++;
    }
    const renderedParagraph = paragraphLines
      .map((paraLine, idx) => {
        const hardBreak = paraLine.endsWith("  ");
        const rendered = renderInlineMarkdown(
          paraLine.trim(),
          true,
          0,
          allowVsCodeSpans,
        );
        if (idx === paragraphLines.length - 1) {
          return rendered;
        }
        return hardBreak ? `${rendered}<br />` : `${rendered}\n`;
      })
      .join("");
    htmlParts.push(`<p>${renderedParagraph}</p>`);
  }

  return htmlParts.join("\n");
}

/**
 * Converts untrusted Markdown documentation into strictly safe HTML in linear
 * O(N) time with bounded input length (`MAX_DOCS_MARKDOWN_LENGTH` = 64 KiB).
 *
 * All raw HTML characters (`&`, `<`, `>`, `"`, `'`) are escaped unconditionally —
 * zero raw HTML tags, inline event handlers, images, or non-HTTP(S) links can
 * ever survive rendering. When `options.allowVsCodeSpans` is `true`, only
 * exact `VSCODE_RICH` theme-token `<span>` wrappers (with zero nested `<`/`>`)
 * are mapped to safe CSS-classed `<span>` elements.
 */
export function renderDocsMarkdownToSafeHtml(
  rawMarkdown: string,
  options: RenderDocsMarkdownOptions = {},
): string {
  if (!rawMarkdown || rawMarkdown.trim().length === 0) {
    return "";
  }
  const truncated = rawMarkdown.length > MAX_DOCS_MARKDOWN_LENGTH;
  const bounded = truncated
    ? rawMarkdown.slice(0, MAX_DOCS_MARKDOWN_LENGTH)
    : rawMarkdown;
  const lines = bounded.split(/\r\n|\r|\n/);
  const rendered = renderMarkdownBlocks(
    lines,
    0,
    options.allowVsCodeSpans === true,
  );
  if (!truncated) {
    return rendered;
  }
  return `${rendered}\n<p class="truncated-note">Documentation truncated to 64 KB.</p>`;
}

/**
 * Splits an optional Band 1 provenance row (a line composed solely of
 * allowlisted `VSCODE_RICH` spans) from the remainder of a header or
 * single-part hover payload. A `contextHeaderLine` immediately preceding a
 * fenced code block (no separating blank line) stays in Markdown so it renders
 * directly above the signature block.
 */
function splitBand1Provenance(
  rawText: string,
  requireBlankSeparator: boolean,
): {
  provenanceSpans?: ProvenanceSpan[];
  remainingMarkdown?: string;
} {
  const lines = rawText.split(/\r\n|\r|\n/);
  let firstNonEmpty = -1;
  for (let i = 0; i < lines.length; i++) {
    if (lines[i].trim().length > 0) {
      firstNonEmpty = i;
      break;
    }
  }
  if (firstNonEmpty < 0) {
    return {};
  }

  const nextLine = lines[firstNonEmpty + 1];
  const hasBlankOrEndAfter =
    nextLine === undefined || nextLine.trim().length === 0;
  if (requireBlankSeparator && !hasBlankOrEndAfter) {
    return { remainingMarkdown: rawText };
  }

  const provenanceSpans = parseBand1ProvenanceLine(lines[firstNonEmpty]);
  if (!provenanceSpans) {
    return { remainingMarkdown: rawText };
  }

  const remaining = lines
    .slice(firstNonEmpty + 1)
    .join("\n")
    .trim();
  return {
    provenanceSpans,
    remainingMarkdown: remaining.length > 0 ? remaining : undefined,
  };
}

interface StructuredHoverLike {
  header?: unknown;
  signature?: unknown;
  docs?: unknown;
  documentation?: unknown;
  footer?: unknown;
}

function isExpandedHoverLike(value: unknown): value is StructuredHoverLike {
  if (!value || typeof value !== "object") {
    return false;
  }
  const record = value as StructuredHoverLike;
  return (
    isStructuredHoverResponse(value) ||
    typeof record.signature === "string" ||
    typeof record.documentation === "string" ||
    typeof record.footer === "string"
  );
}

/**
 * Normalizes a `groovy/hover`, `HoverExpansion`, or standard LSP `textDocument/hover`
 * response into structured panel sections. Part 3 `actions` raw `command:` links are
 * intentionally omitted so untrusted or action markup never becomes raw panel HTML links.
 */
export function normalizeHoverPayload(
  raw: unknown,
  options: { trustIsolatedParts?: boolean } = {},
): DocsPanelContent | undefined {
  if (!raw || typeof raw !== "object") {
    return undefined;
  }

  if (isExpandedHoverLike(raw)) {
    const rawHeader =
      typeof raw.header === "string" && raw.header.trim().length > 0
        ? raw.header
        : undefined;
    const rawSignature =
      typeof raw.signature === "string" && raw.signature.trim().length > 0
        ? raw.signature.trim()
        : undefined;
    const rawDocs =
      typeof raw.docs === "string" && raw.docs.trim().length > 0
        ? raw.docs
        : typeof raw.documentation === "string" &&
            raw.documentation.trim().length > 0
          ? raw.documentation
          : undefined;
    const rawFooter =
      typeof raw.footer === "string" && raw.footer.trim().length > 0
        ? raw.footer
        : undefined;

    const split = rawHeader ? splitBand1Provenance(rawHeader, false) : {};
    let headerMarkdown = split.remainingMarkdown;
    if (rawSignature) {
      const fencedSig = wrapDynamicCodeFence(rawSignature, "groovy");
      headerMarkdown = headerMarkdown
        ? `${headerMarkdown}\n\n${fencedSig}`
        : fencedSig;
    }

    if (!split.provenanceSpans && !headerMarkdown && !rawDocs && !rawFooter) {
      return undefined;
    }

    return {
      provenanceSpans: split.provenanceSpans,
      headerMarkdown,
      docsMarkdown: rawDocs,
      footerMarkdown: rawFooter,
      allowVsCodeSpansInDocs: false,
    };
  }

  const contents = (raw as { contents?: unknown }).contents;
  if (contents === null || contents === undefined) {
    return undefined;
  }

  // Preserve MarkupKind.PlainText verbatim (escaped via `<pre>`).
  const singleContent =
    Array.isArray(contents) && contents.length === 1 ? contents[0] : contents;
  if (
    singleContent &&
    typeof singleContent === "object" &&
    (singleContent as { kind?: unknown }).kind === "plaintext" &&
    typeof (singleContent as { value?: unknown }).value === "string"
  ) {
    const plain = (singleContent as { value: string }).value;
    if (plain.trim().length === 0) {
      return undefined;
    }
    return { plaintext: plain };
  }

  const slots = extractRawHoverContents(contents);
  if (slots.length === 0) {
    return undefined;
  }

  // When server advertises trustIsolatedParts, slot 0 = header, slot 1 = docs,
  // slot 2 = actions (intentionally excluded from panel HTML).
  if (options.trustIsolatedParts && Array.isArray(contents)) {
    const rawHeader = slots[0]?.trim().length ? slots[0] : undefined;
    const rawDocs =
      slots.length >= 2 && slots[1]?.trim().length ? slots[1] : undefined;
    const split = rawHeader ? splitBand1Provenance(rawHeader, false) : {};
    if (!split.provenanceSpans && !split.remainingMarkdown && !rawDocs) {
      return undefined;
    }
    return {
      provenanceSpans: split.provenanceSpans,
      headerMarkdown: split.remainingMarkdown,
      docsMarkdown: rawDocs,
      allowVsCodeSpansInDocs: false,
    };
  }

  const joined = slots
    .filter((part) => part.trim().length > 0)
    .join("\n\n---\n\n");
  if (joined.trim().length === 0) {
    return undefined;
  }

  // Single-MarkupContent hovers from VSCODE_RICH combine Band 1 + Band 2 + Band 3/4.
  const split = splitBand1Provenance(joined, true);
  return {
    provenanceSpans: split.provenanceSpans,
    docsMarkdown: split.remainingMarkdown,
    allowVsCodeSpansInDocs: true,
  };
}

export function defaultGenerateNonce(): string {
  return crypto.randomBytes(16).toString("base64");
}

function ensureSafeNonce(rawNonce: string): string {
  if (SAFE_NONCE_PATTERN.test(rawNonce)) {
    return rawNonce;
  }
  return defaultGenerateNonce();
}

function renderProvenanceBar(spans: readonly ProvenanceSpan[]): string {
  const items = spans
    .map(
      (span) =>
        `<span class="${span.className}">${escapeHtml(span.text)}</span>`,
    )
    .join(" ");
  return `<div class="docs-provenance">${items}</div>`;
}

/**
 * Builds the complete self-contained HTML document for the Groovy Docs
 * `WebviewView` using ONLY VS Code CSS theme tokens and a strict per-render CSP.
 */
export function buildDocsPanelHtml(
  state: DocsPanelRenderState,
  rawNonce: string = defaultGenerateNonce(),
): string {
  const nonce = ensureSafeNonce(rawNonce);
  const csp = `default-src 'none'; base-uri 'none'; form-action 'none'; style-src 'nonce-${nonce}'; script-src 'nonce-${nonce}'; img-src 'none';`;

  const pinLabel = state.pinned ? "Pinned" : "Auto-follow";
  const pinTitle = state.pinned
    ? "Pinned — click to resume following cursor"
    : "Auto-follow ON — click to pin current documentation";
  const backDisabled = state.canGoBack ? "" : " disabled";
  const forwardDisabled = state.canGoForward ? "" : " disabled";
  const showJumpButton =
    state.status === "ready" &&
    (state.canJumpToSource ?? Boolean(state.entry?.sourceLocation));
  const jumpButton = showJumpButton
    ? `<button id="btn-jump" type="button" class="toolbar-btn" title="Jump to symbol source">Jump to Source</button>`
    : "";

  let mainBody: string;
  if (state.status === "loading") {
    mainBody = `<div class="state-message" role="status">${escapeHtml(state.message ?? "Loading documentation…")}</div>`;
  } else if (state.status === "error") {
    mainBody = `<div class="state-message state-warning" role="alert">${escapeHtml(state.message ?? "Documentation is currently unavailable.")}</div>`;
  } else if (state.status === "ready" && state.entry) {
    const content = state.entry.content;
    const sections: string[] = [];

    if (
      (content.provenanceSpans && content.provenanceSpans.length > 0) ||
      content.headerMarkdown
    ) {
      const provenanceHtml =
        content.provenanceSpans && content.provenanceSpans.length > 0
          ? renderProvenanceBar(content.provenanceSpans)
          : "";
      const headerHtml = content.headerMarkdown
        ? renderDocsMarkdownToSafeHtml(content.headerMarkdown, {
            allowVsCodeSpans: true,
          })
        : "";
      sections.push(
        `<section class="docs-header">${provenanceHtml}${headerHtml}</section>`,
      );
    }

    if (content.plaintext) {
      sections.push(
        `<section class="docs-body"><pre class="plaintext-docs">${escapeHtml(content.plaintext)}</pre></section>`,
      );
    } else if (content.docsMarkdown) {
      sections.push(
        `<section class="docs-body">${renderDocsMarkdownToSafeHtml(
          content.docsMarkdown,
          { allowVsCodeSpans: content.allowVsCodeSpansInDocs === true },
        )}</section>`,
      );
    }

    if (content.footerMarkdown) {
      sections.push(
        `<footer class="docs-footer">${renderDocsMarkdownToSafeHtml(content.footerMarkdown)}</footer>`,
      );
    }

    mainBody =
      sections.length > 0
        ? `<article class="docs-article">${sections.join("\n")}</article>`
        : `<div class="state-message">${escapeHtml(DOCS_PANEL_EMPTY_MESSAGE)}</div>`;
  } else {
    mainBody = `<div class="state-message">${escapeHtml(state.message ?? DOCS_PANEL_EMPTY_MESSAGE)}</div>`;
  }

  return `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <meta http-equiv="Content-Security-Policy" content="${csp}" />
  <title>Groovy Docs</title>
  <style nonce="${nonce}">
    :root {
      color-scheme: light dark;
    }
    * {
      box-sizing: border-box;
    }
    body {
      margin: 0;
      padding: 0;
      background-color: var(--vscode-editor-background);
      color: var(--vscode-editor-foreground);
      font-family: var(--vscode-font-family);
      line-height: 1.5;
      overflow-wrap: anywhere;
    }
    .toolbar {
      position: sticky;
      top: 0;
      z-index: 1;
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 6px;
      padding: 6px 10px;
      background-color: var(--vscode-editor-background);
      border-bottom: 1px solid var(--vscode-panel-border);
    }
    .toolbar-group {
      display: inline-flex;
      align-items: center;
      gap: 4px;
    }
    .toolbar-spacer {
      flex: 1 1 auto;
    }
    .toolbar-btn {
      appearance: none;
      border: 1px solid var(--vscode-panel-border);
      border-radius: 3px;
      padding: 3px 8px;
      background-color: var(--vscode-button-secondaryBackground);
      color: var(--vscode-button-secondaryForeground);
      font-family: var(--vscode-font-family);
      font-size: 12px;
      cursor: pointer;
    }
    .toolbar-btn:disabled {
      opacity: 0.45;
      cursor: default;
    }
    .toolbar-btn.is-pinned {
      background-color: var(--vscode-badge-background);
      color: var(--vscode-badge-foreground);
      border-color: transparent;
    }
    main {
      padding: 10px 12px 16px;
    }
    .docs-header {
      padding-bottom: 8px;
      margin-bottom: 10px;
      border-bottom: 1px solid var(--vscode-panel-border);
    }
    .docs-provenance {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 6px;
      font-size: 12px;
      color: var(--vscode-descriptionForeground);
      margin-bottom: 6px;
    }
    .docs-badge {
      display: inline-block;
      border-radius: 3px;
      padding: 1px 6px;
      font-size: 11px;
      line-height: 1.4;
      border: 1px solid var(--vscode-panel-border);
      color: var(--vscode-descriptionForeground);
    }
    .docs-badge-origin {
      border-color: transparent;
      background-color: var(--vscode-badge-background);
      color: var(--vscode-badge-foreground);
    }
    .docs-badge-accent {
      color: var(--vscode-symbolIcon-interfaceForeground, var(--vscode-textLink-foreground));
    }
    .docs-badge-warning {
      color: var(--vscode-editorWarning-foreground);
    }
    .docs-tone-muted {
      color: var(--vscode-descriptionForeground);
    }
    .docs-tone-accent {
      color: var(--vscode-symbolIcon-interfaceForeground, var(--vscode-textLink-foreground));
    }
    .docs-tone-warning {
      color: var(--vscode-editorWarning-foreground);
    }
    .docs-footer {
      margin-top: 12px;
      padding-top: 8px;
      border-top: 1px solid var(--vscode-panel-border);
      font-size: 12px;
      color: var(--vscode-descriptionForeground);
    }
    .docs-article h1,
    .docs-article h2,
    .docs-article h3,
    .docs-article h4,
    .docs-article h5,
    .docs-article h6 {
      margin: 12px 0 6px;
      line-height: 1.3;
    }
    .docs-article h1 { font-size: 1.25em; }
    .docs-article h2 { font-size: 1.15em; }
    .docs-article h3 { font-size: 1.05em; }
    .docs-article p {
      margin: 0 0 8px;
    }
    .docs-article ul,
    .docs-article ol {
      margin: 4px 0 10px;
      padding-left: 20px;
    }
    .docs-article li {
      margin: 2px 0;
    }
    .docs-article blockquote {
      margin: 8px 0;
      padding: 4px 10px;
      border-left: 3px solid var(--vscode-panel-border);
      color: var(--vscode-descriptionForeground);
    }
    .docs-article hr {
      border: 0;
      border-top: 1px solid var(--vscode-panel-border);
      margin: 10px 0;
    }
    .docs-article code {
      font-family: var(--vscode-editor-font-family);
      font-size: var(--vscode-editor-font-size);
      background-color: var(--vscode-textCodeBlock-background);
      padding: 1px 4px;
      border-radius: 3px;
    }
    .docs-article pre.code-block,
    .docs-article pre.plaintext-docs {
      margin: 6px 0 10px;
      padding: 8px 10px;
      border-radius: 4px;
      border: 1px solid var(--vscode-panel-border);
      background-color: var(--vscode-textCodeBlock-background);
      font-family: var(--vscode-editor-font-family);
      font-size: var(--vscode-editor-font-size);
      overflow-x: auto;
      white-space: pre-wrap;
      word-break: break-word;
    }
    .docs-article pre.code-block code {
      background-color: transparent;
      padding: 0;
    }
    .docs-article a {
      color: var(--vscode-textLink-foreground);
      text-decoration: underline;
    }
    .state-message {
      padding: 14px 4px;
      color: var(--vscode-descriptionForeground);
    }
    .state-warning {
      color: var(--vscode-editorWarning-foreground);
    }
    .truncated-note {
      font-size: 12px;
      color: var(--vscode-descriptionForeground);
      font-style: italic;
    }
  </style>
</head>
<body>
  <header class="toolbar" role="toolbar" aria-label="Groovy Documentation Controls">
    <div class="toolbar-group">
      <button id="btn-back" type="button" class="toolbar-btn" title="Back"${backDisabled}>Back</button>
      <button id="btn-forward" type="button" class="toolbar-btn" title="Forward"${forwardDisabled}>Forward</button>
    </div>
    <button id="btn-pin" type="button" class="toolbar-btn${state.pinned ? " is-pinned" : ""}" aria-pressed="${state.pinned ? "true" : "false"}" title="${escapeHtml(pinTitle)}">${escapeHtml(pinLabel)}</button>
    <div class="toolbar-spacer"></div>
    ${jumpButton}
  </header>
  <main id="docs-content">${mainBody}</main>
  <script nonce="${nonce}">
    (function () {
      const vscode = acquireVsCodeApi();
      function post(msg) {
        vscode.postMessage(msg);
      }
      const backBtn = document.getElementById("btn-back");
      if (backBtn) {
        backBtn.addEventListener("click", function () {
          if (!backBtn.disabled) {
            post({ type: "back" });
          }
        });
      }
      const forwardBtn = document.getElementById("btn-forward");
      if (forwardBtn) {
        forwardBtn.addEventListener("click", function () {
          if (!forwardBtn.disabled) {
            post({ type: "forward" });
          }
        });
      }
      const pinBtn = document.getElementById("btn-pin");
      if (pinBtn) {
        pinBtn.addEventListener("click", function () {
          post({ type: "togglePin" });
        });
      }
      const jumpBtn = document.getElementById("btn-jump");
      if (jumpBtn) {
        jumpBtn.addEventListener("click", function () {
          post({ type: "jumpToSource" });
        });
      }
      document.addEventListener("keydown", function (event) {
        if (event.key === "Escape") {
          event.preventDefault();
          post({ type: "focusEditor" });
        }
      });
      document.addEventListener("click", function (event) {
        const target = event.target;
        if (!(target instanceof Element)) {
          return;
        }
        const link = target.closest("a[data-external-url]");
        if (!link) {
          return;
        }
        event.preventDefault();
        event.stopPropagation();
        const url = link.getAttribute("data-external-url");
        if (url) {
          post({ type: "openExternal", url: url });
        }
      });
    })();
  </script>
</body>
</html>`;
}
