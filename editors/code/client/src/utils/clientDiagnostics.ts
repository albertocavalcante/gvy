// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

/** Local diagnostics only: pattern redaction cannot recognize every secret. */
export type DiagnosticContext = "start" | "stop" | "listener" | "activation";
export interface ClientDiagnosticSink {
  error(context: DiagnosticContext, error: unknown): void;
}

const labels: Record<DiagnosticContext, string> = {
  start: "Language server start failed",
  stop: "Language server stop failed",
  listener: "Language server start listener failed",
  activation: "Could not update language server context",
};
const MAX_SCAN = 16_384;
const MAX_BYTES = 8_192;
const MARKER = "[truncated]";
const SECRET_KEYS = [
  "authorization",
  "password",
  "passwd",
  "token",
  "api_key",
  "api-key",
];

function redact(input: string, truncated: boolean): string {
  let result = "";
  let i = 0;
  while (i < input.length) {
    const remaining = input.slice(i, i + 8).toLowerCase();
    if (remaining.startsWith("https://") || remaining.startsWith("http://")) {
      let end = i;
      while (
        end < input.length &&
        !/\s/.test(input[end]) &&
        input.charCodeAt(end) > 31
      )
        end++;
      let origin = "<incomplete-url>";
      if (!truncated || end < input.length) {
        try {
          origin = new URL(input.slice(i, end)).origin;
        } catch {
          origin = "<invalid-url>";
        }
      }
      result += origin;
      i = end;
      continue;
    }
    const key =
      i === 0 || !/[\p{L}\p{N}]/u.test(input[i - 1])
        ? SECRET_KEYS.find(
            (candidate) =>
              input.slice(i, i + candidate.length).toLowerCase() === candidate,
          )
        : undefined;
    if (key) {
      let separator = i + key.length;
      if (
        (input[i - 1] === '"' || input[i - 1] === "'") &&
        input[separator] === input[i - 1]
      )
        separator++;
      while (input[separator] === " " || input[separator] === "\t") separator++;
      if (input[separator] === ":" || input[separator] === "=") {
        let end = separator + 1;
        while (input[end] === " " || input[end] === "\t") end++;
        if (key === "authorization") {
          const scheme = /^(?:bearer|basic)[ \t]+/i.exec(
            input.slice(end, end + 16),
          );
          if (scheme) end += scheme[0].length;
        }
        const quote = input[end];
        if (quote === '"' || quote === "'") {
          end++;
          while (
            end < input.length &&
            input[end] !== quote &&
            input[end] !== "\n" &&
            input[end] !== "\r"
          ) {
            end += input[end] === "\\" && end + 1 < input.length ? 2 : 1;
          }
          if (input[end] === quote) end++;
        } else {
          while (end < input.length && !/[\s,;&]/.test(input[end])) end++;
        }
        result += input.slice(i, separator + 1) + "[REDACTED]";
        i = end;
        continue;
      }
    }
    result += input[i++];
  }
  return result;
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
      parts.push(
        typeof current === "string"
          ? current.slice(0, MAX_SCAN) +
              (current.length > MAX_SCAN ? MARKER : "")
          : "Unknown error",
      );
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
