// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

/** Local diagnostics only: pattern redaction cannot recognize every secret. */
export type DiagnosticContext =
  "start" | "stop" | "listener" | "activation" | "update";
export interface ClientDiagnosticSink {
  error(context: DiagnosticContext, error: unknown): void;
}

const labels: Record<DiagnosticContext, string> = {
  start: "Language server start failed",
  stop: "Language server stop failed",
  listener: "Language server start listener failed",
  activation: "Could not update language server context",
  update: "Background update check failed",
};
const MAX_SCAN = 16_384;
const MAX_BYTES = 8_192;
const MARKER = "[truncated]";
const URL_PATTERN = /[a-z][a-z0-9+.-]*:\/\/\S*/gi;
const QUOTED = `"(?:[^"\\\\\\r\\n]|\\\\.)*"?|'(?:[^'\\\\\\r\\n]|\\\\.)*'?`;
// Cookie lists use ";" between pairs, so the value runs to the end of the line.
const LINE_VALUE_PATTERN = new RegExp(
  `((?:cookie)[ \\t]*[:=])[ \\t]*(?:${QUOTED}|[^\\r\\n]*)`,
  "gi",
);
const AUTHORIZATION_PATTERN = new RegExp(
  `(authorization["']?[ \\t]*[:=])[ \\t]*(?:(?:digest|negotiate|ntlm)[ \\t]+[^\\r\\n]*|(?:(?:bearer|basic|token|bot|hawk|mac|oauth|apikey|jwt)[ \\t]+)?(?:${QUOTED}|[^\\s,;&]*))`,
  "gi",
);
// Substring match without a left boundary: authToken, -Dhttp.proxyPassword,
// client_secret and similar names are secrets wherever they appear.
const KEY_PATTERN = new RegExp(
  `((?:pass(?:word|wd)?|secret|token|api[-_]?key|credential|cookie|session)[\\w.-]{0,32}["']?[ \\t]*[:=])[ \\t]*(?:${QUOTED}|[^\\s,;&]*)`,
  "gi",
);
const BEARER_PATTERN = /\bbearer[ \t]+[\w.~+/=-]+/gi;
const TOKEN_SHAPES =
  /\b(?:gh[pousr]_[A-Za-z0-9_]{3,}|github_pat_[A-Za-z0-9_]{3,}|eyJ[\w-]*(?:\.[\w-]*){1,2})/g;

function urlOrigin(url: string): string {
  try {
    const origin = new URL(url).origin;
    if (origin !== "null") return origin;
  } catch {
    // Fall through to the structural reduction below.
  }
  const reduced = /^([a-z][a-z0-9+.-]*:\/\/)(?:[^@/?#]*@)?([^/?#]+)/i.exec(url);
  return reduced ? reduced[1] + reduced[2] : "<invalid-url>";
}

function reduceUrl(match: string, atEnd: boolean): string {
  // \S stops at whitespace; other control characters also end a URL.
  let end = 0;
  while (end < match.length && match.charCodeAt(end) > 31) end++;
  if (atEnd && end === match.length) return "<incomplete-url>";
  return urlOrigin(match.slice(0, end)) + match.slice(end);
}

function redact(input: string, truncated: boolean): string {
  let text = input.replace(URL_PATTERN, (url, offset: number) =>
    reduceUrl(url, truncated && offset + url.length >= input.length),
  );
  text = text.replace(LINE_VALUE_PATTERN, "$1[REDACTED]");
  text = text.replace(AUTHORIZATION_PATTERN, "$1[REDACTED]");
  text = text.replace(KEY_PATTERN, "$1[REDACTED]");
  text = text.replace(BEARER_PATTERN, "Bearer [REDACTED]");
  return text.replace(TOKEN_SHAPES, "[REDACTED]");
}

/** Scan and output are bounded; output is not a support-safe representation. */
export function localDiagnosticText(
  input: string,
  maxBytes = MAX_BYTES,
): string {
  const limit = Math.max(0, Math.min(MAX_BYTES, Math.floor(maxBytes)));
  let end = Math.min(input.length, MAX_SCAN);
  if (
    end < input.length &&
    end > 0 &&
    /[\uD800-\uDBFF]/.test(input[end - 1]) &&
    /[\uDC00-\uDFFF]/.test(input[end])
  )
    end--;
  let text = Buffer.from(input.slice(0, end), "utf8").toString("utf8");
  const cut = end < input.length;
  text = redact(text, cut);
  let escaped = "";
  for (const c of text) {
    const code = c.charCodeAt(0);
    if (c === "\n") escaped += "\\n";
    else if (c === "\r") escaped += "\\r";
    else if (c === "\t") escaped += "\\t";
    else if (
      code < 32 ||
      (code >= 127 && code <= 159) ||
      code === 0x2028 ||
      code === 0x2029
    ) {
      escaped += `\\u${code.toString(16).padStart(4, "0")}`;
    } else escaped += c;
  }
  text = escaped;
  const bytes = Buffer.byteLength(text, "utf8");
  if (!cut && bytes <= limit) return text;
  const marker = limit >= MARKER.length ? MARKER : limit > 0 ? "~" : "";
  let used = 0;
  let prefix = "";
  for (const c of text) {
    const size = Buffer.byteLength(c, "utf8");
    if (used + size > limit - marker.length) break;
    prefix += c;
    used += size;
  }
  return prefix + marker;
}

/** Reads only primitive message/code fields; never serializes the object. */
function describeValue(value: unknown): string {
  if (typeof value === "string") {
    return value.slice(0, MAX_SCAN) + (value.length > MAX_SCAN ? MARKER : "");
  }
  if (typeof value !== "object" || value === null) return "Unknown error";
  const fields: string[] = [];
  for (const key of ["code", "message"] as const) {
    try {
      const field = (value as Record<string, unknown>)[key];
      if (typeof field === "string") {
        fields.push(`${key}=${field.slice(0, MAX_SCAN)}`);
      } else if (typeof field === "number") {
        fields.push(`${key}=${field}`);
      }
    } catch {
      // Throwing accessors are ignored.
    }
  }
  return fields.length > 0 ? fields.join(" ") : "Unknown error";
}

function describeError(error: unknown): string {
  const seen = new Set<unknown>();
  const parts: string[] = [];
  let current = error;
  for (
    let depth = 0;
    depth < 4 && current != null && !seen.has(current);
    depth++
  ) {
    seen.add(current);
    let isError = false;
    try {
      isError = current instanceof Error;
    } catch {
      // Revoked proxies cannot be inspected safely.
    }
    if (isError) {
      try {
        const error = current as Error;
        const name =
          typeof error.name === "string" ? error.name.slice(0, 128) : "Error";
        const message =
          typeof error.message === "string"
            ? error.message
            : "<unavailable detail>";
        parts.push(
          `${name}: ${message.slice(0, MAX_SCAN)}${message.length > MAX_SCAN ? MARKER : ""}`,
        );
      } catch {
        parts.push("<unavailable error detail>");
      }
      try {
        current = (current as Error).cause;
      } catch {
        parts.push("<unavailable cause>");
        break;
      }
    } else {
      parts.push(describeValue(current));
      break;
    }
  }
  return parts.join("; caused by ");
}

/** Writes a single rendered string; never forwards raw Error objects to VS Code. */
export function createClientDiagnosticSink(channel: {
  error(message: string): void;
}): ClientDiagnosticSink {
  return {
    error(context, error) {
      try {
        try {
          if (error instanceof Error && error.name === "CancellationError")
            return;
        } catch {
          // Unreadable error names do not prevent a local diagnostic.
        }
        channel.error(
          localDiagnosticText(`${labels[context]}: ${describeError(error)}`),
        );
      } catch {
        // Diagnostics must not replace the original operation's result.
      }
    },
  };
}
