// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
// Invoked inside the VS Code extension host via --extensionTestsPath.
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { createHash } from "node:crypto";
import * as vscode from "vscode";
import { setTimeout as sleep } from "node:timers/promises";
import {
  readPlan,
  type Capability,
  type Metadata,
  type Position,
  type Row,
} from "./schema.cjs";

const plan = readPlan(path.join(__dirname, "plan.json"));
const scenario = plan.project;
const rows: Row[] = [];
const position = (p: Position) => new vscode.Position(p.line, p.character);
const expectedRanges = scenario.occurrences.map((occurrence) => {
  const start = position(occurrence);
  return new vscode.Range(start, start.translate(0, scenario.symbol.length));
});
const formatOptions = { tabSize: 4, insertSpaces: true };
const execute = <T,>(command: string, ...args: unknown[]) =>
  vscode.commands.executeCommand<T>(command, ...args);
const hash = (file: string) =>
  createHash("sha256").update(fs.readFileSync(file)).digest("hex");

async function eventually<T>(probe: () => T | PromiseLike<T>, timeout = 15000) {
  const deadline = Date.now() + timeout;
  let last;
  do {
    try {
      return await probe();
    } catch (error) {
      last = error;
    }
    await sleep(150);
  } while (Date.now() < deadline);
  throw last;
}

async function check(
  capability: Capability,
  probe: () => unknown | PromiseLike<unknown>,
) {
  const started = Date.now();
  try {
    const detail = await probe();
    rows.push({
      project: scenario.id,
      capability,
      status: "pass",
      detail,
      elapsedMs: Date.now() - started,
    });
  } catch (error) {
    rows.push({
      project: scenario.id,
      capability,
      status: "fail",
      detail: String(error),
      elapsedMs: Date.now() - started,
    });
  }
}

function location(
  value: vscode.Location | vscode.LocationLink,
): vscode.Location {
  return "targetUri" in value
    ? new vscode.Location(
        value.targetUri,
        value.targetSelectionRange ?? value.targetRange,
      )
    : value;
}

function sameDocument(uri: vscode.Uri, document: vscode.TextDocument) {
  return uri.toString() === document.uri.toString();
}

function locationDetail(loc: vscode.Location, document: vscode.TextDocument) {
  return {
    file: path.basename(loc.uri.fsPath),
    range: loc.range,
    text: sameDocument(loc.uri, document) ? document.getText(loc.range) : null,
  };
}

async function replace(editor: vscode.TextEditor, source: string) {
  const document = editor.document;
  const entire = new vscode.Range(
    document.positionAt(0),
    document.positionAt(document.getText().length),
  );
  assert.ok(
    await editor.edit((builder) => builder.replace(entire, source)),
    "editor rejected replacement",
  );
  assert.equal(document.getText(), source);
}

async function applyTextEdits(
  document: vscode.TextDocument,
  edits: vscode.TextEdit[],
) {
  const edit = new vscode.WorkspaceEdit();
  edit.set(document.uri, edits);
  assert.ok(
    await vscode.workspace.applyEdit(edit),
    "editor rejected text edits",
  );
}

async function test(): Promise<Metadata> {
  const extension = vscode.extensions.getExtension("albertocavalcante.gvy");
  assert.ok(extension, "packaged gvy extension missing");
  assert.equal(
    fs.realpathSync(extension.extensionPath),
    fs.realpathSync(plan.extensionRoot),
  );
  assert.equal(
    hash(path.join(extension.extensionPath, "server/gls.jar")),
    plan.jarSha256,
  );
  const folders = vscode.workspace.workspaceFolders;
  assert.ok(folders && folders.length === 1);
  const root = folders[0].uri;
  assert.equal(fs.realpathSync(root.fsPath), fs.realpathSync(plan.workspace));
  const document = await vscode.workspace.openTextDocument(
    vscode.Uri.joinPath(root, scenario.file),
  );
  const source = document.getText();
  assert.equal(document.languageId, "groovy");
  const editor = await vscode.window.showTextDocument(document, {
    preview: false,
  });
  const query = position(scenario.position);
  assert.equal(
    document.getText(document.getWordRangeAtPosition(query)),
    scenario.symbol,
  );
  for (const range of expectedRanges) {
    assert.ok(document.validateRange(range).isEqual(range));
    assert.equal(document.getText(range), scenario.symbol);
  }
  const offsets = expectedRanges
    .map((range) => document.offsetAt(range.start))
    .sort((a, b) => b - a);
  assert.ok(
    offsets.every(
      (offset, index) =>
        index === 0 || offset + scenario.symbol.length <= offsets[index - 1],
    ),
    "overlapping scenario occurrences",
  );
  let expectedRenamed = source;
  for (const offset of offsets) {
    expectedRenamed =
      expectedRenamed.slice(0, offset) +
      scenario.newName +
      expectedRenamed.slice(offset + scenario.symbol.length);
  }
  const extensionVersion: unknown = extension.packageJSON.version;
  assert.ok(typeof extensionVersion === "string");
  const metadata: Metadata = {
    vscode: vscode.version,
    extension: extensionVersion,
    jarSha256: plan.jarSha256,
    sourceSha256: hash(document.uri.fsPath),
  };
  // Observe normal activation on opening a Groovy document. A nonempty
  // hover also demonstrates that the real registered provider responded.
  await check("hover", () =>
    eventually(async () => {
      assert.ok(extension.isActive, "automatic activation has not completed");
      const hovers = await execute<vscode.Hover[]>(
        "vscode.executeHoverProvider",
        document.uri,
        query,
      );
      const rendered = (hovers || [])
        .flatMap((h) =>
          h.contents.map((c) => (typeof c === "string" ? c : c.value)),
        )
        .join("\n");
      assert.ok(
        rendered.includes(scenario.symbol),
        `hover missing ${scenario.symbol}: ${rendered}`,
      );
      return rendered;
    }, 30000),
  );
  await check("definition", () =>
    eventually(async () => {
      const locations = (
        (await execute<(vscode.Location | vscode.LocationLink)[]>(
          "vscode.executeDefinitionProvider",
          document.uri,
          query,
        )) || []
      ).map(location);
      const detail = locations.map((loc) => locationDetail(loc, document));
      assert.ok(
        locations.some(
          (loc) =>
            sameDocument(loc.uri, document) &&
            loc.range.start.isBeforeOrEqual(position(scenario.declaration)) &&
            loc.range.end.isAfter(position(scenario.declaration)),
        ),
        `wrong definition: ${JSON.stringify(detail)}`,
      );
      return detail;
    }),
  );
  await check("references", async () => {
    const locations = (
      (await execute<vscode.Location[]>(
        "vscode.executeReferenceProvider",
        document.uri,
        query,
      )) || []
    ).map(location);
    const detail = locations.map((loc) => locationDetail(loc, document));
    assert.ok(
      expectedRanges.every((range) =>
        locations.some(
          (loc) =>
            sameDocument(loc.uri, document) &&
            loc.range.isEqual(range) &&
            document.getText(loc.range) === scenario.symbol,
        ),
      ),
      `missing references: ${JSON.stringify(detail)}`,
    );
    return detail;
  });
  await check("rename", async () => {
    const documentVersion = document.version;
    const edit = await execute<vscode.WorkspaceEdit>(
      "vscode.executeDocumentRenameProvider",
      document.uri,
      query,
      scenario.newName,
    );
    assert.equal(
      document.version,
      documentVersion,
      "document changed during rename request",
    );
    assert.ok(edit, "no WorkspaceEdit returned");
    const entries = edit.entries();
    assert.equal(
      entries.length,
      1,
      "rename affected other files or contained no text edits",
    );
    assert.ok(
      sameDocument(entries[0][0], document),
      "rename affected other document",
    );
    const edits = entries[0][1];
    const detail = edits.map((e) => ({
      range: e.range,
      original: document.getText(e.range),
      newText: e.newText,
    }));
    assert.equal(
      edits.length,
      expectedRanges.length,
      `unexpected rename edit count: ${JSON.stringify(detail)}`,
    );
    assert.ok(
      expectedRanges.every(
        (range) =>
          edits.filter(
            (edit) =>
              edit.range.isEqual(range) && edit.newText === scenario.newName,
          ).length === 1,
      ),
      `missing, duplicate or unsafe rename edits: ${JSON.stringify(detail)}`,
    );
    // Do not apply the returned WorkspaceEdit itself. Its public entries()
    // expose text edits but may omit resource operations. Construct the exact
    // validated text-only edit for this single document instead.
    try {
      await applyTextEdits(document, edits);
      assert.equal(
        document.getText(),
        expectedRenamed,
        "applied rename differs from scenario oracle",
      );
      return { edits: detail, applied: true, documentVersion };
    } finally {
      if (document.getText() !== source) await replace(editor, source);
    }
  });
  await check("formatting", async () => {
    try {
      const edits = await execute<vscode.TextEdit[] | undefined>(
        "vscode.executeFormatDocumentProvider",
        document.uri,
        formatOptions,
      );
      assert.ok(
        edits === undefined || Array.isArray(edits),
        "invalid formatting provider result",
      );
      if (edits?.length) await applyTextEdits(document, edits);
      const formatted = document.getText();
      if (scenario.formatMustChange)
        assert.notEqual(formatted, source, "format must change fixture");
      assert.equal(
        formatted.replace(/\s/gu, ""),
        source.replace(/\s/gu, ""),
        "formatting changed non-whitespace characters",
      );
      // A second request must be idempotent when applied, even if it returns a
      // redundant full-document edit rather than an empty edit list.
      const second = await execute<vscode.TextEdit[] | undefined>(
        "vscode.executeFormatDocumentProvider",
        document.uri,
        formatOptions,
      );
      assert.ok(
        second === undefined || Array.isArray(second),
        "invalid second formatting result",
      );
      if (second?.length) await applyTextEdits(document, second);
      assert.equal(document.getText(), formatted, "second format changed text");
      return {
        changed: formatted !== source,
        edits: edits?.length ?? null,
        secondEdits: second?.length ?? null,
        preservesNonWhitespace: true,
        idempotent: true,
      };
    } finally {
      if (document.getText() !== source) await replace(editor, source);
    }
  });
  await check("diagnostics", async () => {
    const prefix = source.endsWith("\n") ? source : source + "\n";
    const errorLine = prefix.split("\n").length - 1;
    const before = vscode.languages.getDiagnostics(document.uri);
    const isInjectedError = (diagnostic: vscode.Diagnostic) =>
      diagnostic.severity === vscode.DiagnosticSeverity.Error &&
      diagnostic.range.start.line >= errorLine &&
      diagnostic.message.includes("Unclosed '('");
    let observed: vscode.Diagnostic[];
    try {
      await replace(editor, prefix + "def matrixBroken = (\n");
      observed = await eventually(() => {
        const current = vscode.languages.getDiagnostics(document.uri);
        const errors = current.filter(
          (d) =>
            isInjectedError(d) &&
            !before.some(
              (b) => b.message === d.message && b.range.isEqual(d.range),
            ),
        );
        assert.ok(
          errors.length > 0,
          `no new Unclosed '(' error at line ${errorLine}: ${JSON.stringify(current)}`,
        );
        return errors;
      });
    } finally {
      if (document.getText() !== source) await replace(editor, source);
    }
    await eventually(() => {
      assert.ok(
        !vscode.languages.getDiagnostics(document.uri).some(isInjectedError),
        "injected Unclosed '(' error did not clear after restoring source",
      );
    });
    return {
      errors: observed.map((d) => ({
        range: d.range,
        message: d.message,
        source: d.source,
      })),
      cleared: true,
    };
  });
  assert.equal(document.getText(), source, "fixture buffer changed");
  assert.equal(
    fs.readFileSync(document.uri.fsPath, "utf8"),
    source,
    "fixture file changed",
  );
  return metadata;
}

export async function run(): Promise<void> {
  let metadata: Metadata | undefined, error: string | undefined;
  try {
    metadata = await test();
  } catch (e) {
    error = String(e);
  }
  try {
    await execute("groovy.stopServer");
  } catch (e) {
    error ||= String(e);
  }
  const target = path.join(__dirname, "result.json");
  fs.writeFileSync(
    target + ".tmp",
    JSON.stringify({ metadata, error, rows }, null, 2),
    { flag: "wx" },
  );
  fs.renameSync(target + ".tmp", target);
  if (error || rows.some((row) => row.status !== "pass"))
    throw Error(error || "capability checks failed");
}
