// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import assert from "node:assert/strict";
import { test } from "node:test";
import { pathToFileURL } from "node:url";
import { verifyRenameTrace } from "./run.cjs";
import type { Row } from "./schema.cjs";

const source = "/workspace/Greeter.groovy";
const uri = pathToFileURL(source).href;

function verify(result: unknown, documentVersion = 3): Row {
  const row: Row = {
    project: "fixture",
    capability: "rename",
    status: "pass",
    detail: { documentVersion, edits: [], applied: true },
  };
  const trace = [
    "2026-12-21 10:00:00.000 [trace] Received response 'textDocument/rename - (7)'",
    "Result: " + JSON.stringify(result),
  ];
  verifyRenameTrace(row, trace, source);
  return row;
}

test("accepts a rename for the captured document version", () => {
  const row = verify({
    documentChanges: [{ textDocument: { uri, version: 3 }, edits: [] }],
  });
  assert.equal(row.status, "pass");
});

test("rejects a rename for a stale document version", () => {
  const row = verify({
    documentChanges: [{ textDocument: { uri, version: 2 }, edits: [] }],
  });
  assert.equal(row.status, "fail");
  assert.match(JSON.stringify(row.detail), /version/);
});

test("accepts a rename with an unversioned text document", () => {
  const row = verify({
    documentChanges: [{ textDocument: { uri, version: null }, edits: [] }],
  });
  assert.equal(row.status, "pass");
});

test("accepts the unversioned changes representation", () => {
  const row = verify({ changes: { [uri]: [] } });
  assert.equal(row.status, "pass");
});

test("still rejects resource operations", () => {
  const row = verify({
    documentChanges: [
      { kind: "rename", oldUri: uri, newUri: "file:///Other.groovy" },
    ],
  });
  assert.equal(row.status, "fail");
  assert.match(JSON.stringify(row.detail), /resource operation/);
});
