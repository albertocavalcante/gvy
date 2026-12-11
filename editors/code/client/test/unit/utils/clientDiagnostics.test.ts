// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as fs from "fs";
import * as path from "path";
import {
  createClientDiagnosticSink,
  localDiagnosticText,
} from "../../../src/utils/clientDiagnostics";

describe("client diagnostics", () => {
  it("matches the shared SafeLogging text vectors", () => {
    const fixture =
      process.env.GVY_LOGGING_VECTORS ??
      path.resolve(
        __dirname,
        "../../../../../../common/src/test/resources/logging/safe-rendering-vectors.tsv",
      );
    const lines = fs
      .readFileSync(fixture, "utf8")
      .split(/\r?\n/)
      .filter((line) => line && !line.startsWith("#"));
    assert.ok(lines.length > 0);
    for (const line of lines) {
      const [budget, encoded, expected] = line.split("\t");
      const input = encoded.replace(/\\uD800/g, "\ud800").replace(/\\n/g, "\n");
      assert.strictEqual(localDiagnosticText(input, Number(budget)), expected);
    }
  });
  it("bounds UTF-8 including the marker and normalizes malformed surrogates", () => {
    assert.strictEqual(localDiagnosticText("é🙂", 6), "é🙂");
    assert.strictEqual(localDiagnosticText("é🙂", 5), "é~");
    assert.strictEqual(localDiagnosticText("\ud800", 16), "�");
    const output = localDiagnosticText("🙂".repeat(100_000));
    assert.ok(Buffer.byteLength(output) <= 8192);
    assert.ok(output.endsWith("[truncated]"));
  });

  it("redacts known credential and URL patterns and escapes controls", () => {
    assert.strictEqual(localDiagnosticText("token=shh"), "token=[REDACTED]");
    assert.strictEqual(
      localDiagnosticText("Authorization: Basic dXNlcjpwYXNz next=visible"),
      "Authorization:[REDACTED] next=visible",
    );
    assert.strictEqual(
      localDiagnosticText('{"password":"json-secret","ok":"visible"}'),
      '{"password":[REDACTED],"ok":"visible"}',
    );
    assert.strictEqual(
      localDiagnosticText("https://user:pw@repo.example/x?token=a"),
      "https://repo.example",
    );
    assert.strictEqual(localDiagnosticText("one\ntwo"), "one\\ntwo");
    assert.ok(
      !localDiagnosticText(
        "x".repeat(16_370) + "https://user:secret@example.com",
      ).includes("user:secret"),
    );
  });

  it("redacts camelCase, -D, cookie, userinfo and token-shaped secrets", () => {
    const vectors: Array<[string, string]> = [
      ["authToken=abc123", "authToken=[REDACTED]"],
      [
        "-Dhttp.proxyPassword=hunter2 -Dok=1",
        "-Dhttp.proxyPassword=[REDACTED] -Dok=1",
      ],
      ["-Dpassword=hunter2", "-Dpassword=[REDACTED]"],
      ["client_secret=s3cr3t&x=1", "client_secret=[REDACTED]&x=1"],
      ["apikey=k-1 next=ok", "apikey=[REDACTED] next=ok"],
      ["Cookie: sid=abc; other=def", "Cookie:[REDACTED]"],
      ["ws://u:p@h/x?q=1#f", "ws://h"],
      ["ftp://u:p@files.example:21/x", "ftp://files.example"],
      ["see ghp_ABC123 now", "see [REDACTED] now"],
      ["github_pat_11AAA_bbb", "[REDACTED]"],
      ["Bearer eyJhbGciOi.eyJzdWIiOiIx.sig", "Bearer [REDACTED]"],
      ["jwt eyJhbGciOi.eyJzdWIiOiIx.sig end", "jwt [REDACTED] end"],
      ["Authorization: token ghp_ABC123", "Authorization:[REDACTED]"],
      [
        'Authorization: Digest username="a", response="b"',
        "Authorization:[REDACTED]",
      ],
      ["Authorization: Negotiate YII", "Authorization:[REDACTED]"],
      ["Authorization: Custom secretvalue", "Authorization:[REDACTED]"],
      [
        "Authorization: AWS4-HMAC-SHA256 Credential=AKIA/x, Signature=abcd",
        "Authorization:[REDACTED]",
      ],
      [
        "private_key=abc privatekey=def",
        "private_key=[REDACTED] privatekey=[REDACTED]",
      ],
      [
        "pwd=x passphrase: y pass=z",
        "pwd=[REDACTED] passphrase:[REDACTED] pass=[REDACTED]",
      ],
      [
        "session_id=1 JSESSIONID=2 accessToken=3",
        "session_id=[REDACTED] JSESSIONID=[REDACTED] accessToken=[REDACTED]",
      ],
      ["file:///home/u/a.groovy", "file:///home/u/a.groovy"],
      ["(see https://u:p@h.example/x?q=1).", "(see https://h.example)."],
      ["f(token=abc), next", "f(token=[REDACTED]), next"],
    ];
    for (const [input, expected] of vectors) {
      assert.strictEqual(localDiagnosticText(input), expected, input);
    }
  });

  it("does not mask ordinary phrases", () => {
    for (const phrase of [
      "Passed: 5",
      "bypass=true",
      "compass: north",
      "tokens: 5",
      "sessions: 3",
      "tokenizer: foo",
      "Retry session: attempt 2",
    ]) {
      assert.strictEqual(localDiagnosticText(phrase), phrase);
    }
  });

  it("keeps redaction fast on adversarial input", () => {
    const inputs = [
      "a".repeat(16_384),
      "a.".repeat(8_192),
      "a+b-".repeat(4_096),
      "token".repeat(3_000),
      "authorization: ".repeat(1_000),
      "x".repeat(16_000) + "://",
    ];
    for (const input of inputs) {
      const started = Date.now();
      localDiagnosticText(input);
      assert.ok(Date.now() - started < 500, input.slice(0, 12));
    }
  });

  it("describes non-Error objects through the redactor", () => {
    const records: string[] = [];
    const sink = createClientDiagnosticSink({
      error: (message) => records.push(message),
    });
    sink.error("start", { code: 7, message: "failed token=shh" });
    assert.match(records[0], /code=7 message=failed token=\[REDACTED\]/);
    sink.error("update", { message: {} });
    assert.match(records[1], /Background update check failed: Unknown error/);
  });

  it("sends one bounded string with cause context and ignores cancellation", () => {
    const records: string[] = [];
    const sink = createClientDiagnosticSink({
      error: (message) => records.push(message),
    });
    sink.error(
      "start",
      new Error("failed token=shh", { cause: new Error("ENOENT") }),
    );
    assert.strictEqual(records.length, 1);
    assert.match(records[0], /failed token=\[REDACTED\].*ENOENT/);
    const cancelled = new Error("cancelled");
    cancelled.name = "CancellationError";
    sink.error("listener", cancelled);
    assert.strictEqual(records.length, 1);
  });

  it("does not throw when the channel fails or causes form a cycle", () => {
    const failure = new Error("cycle");
    Object.defineProperty(failure, "cause", { value: failure });
    const sink = createClientDiagnosticSink({
      error: () => {
        throw new Error("closed");
      },
    });
    assert.doesNotThrow(() => sink.error("start", failure));
  });

  it("does not serialize unknown objects or traverse throwing causes", () => {
    const records: string[] = [];
    const sink = createClientDiagnosticSink({
      error: (message) => records.push(message),
    });
    const unknown = {
      toString: () => {
        throw new Error("must not call");
      },
    };
    sink.error("start", unknown);
    assert.match(records[0], /Unknown error/);
    const proxy = Proxy.revocable({}, {});
    proxy.revoke();
    sink.error("start", proxy.proxy);
    assert.match(records[1], /Unknown error/);
    const failure = new Error("outer failure");
    Object.defineProperty(failure, "cause", {
      get: () => {
        throw new Error("bad cause");
      },
    });
    sink.error("start", failure);
    assert.match(records[2], /outer failure/);
    assert.doesNotMatch(records[2], /bad cause/);
  });
});
