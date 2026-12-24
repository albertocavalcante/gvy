import * as assert from "assert";
import { createHash } from "crypto";
import { existsSync, readFileSync } from "fs";
import * as path from "path";
import * as vscode from "vscode";

suite("Dependency source browsing with the current server", () => {
  let document: vscode.TextDocument;

  suiteSetup(async function () {
    this.timeout(60000);
    const extension = vscode.extensions.getExtension("albertocavalcante.gvy");
    assert.ok(extension, "Groovy extension must be installed");
    const candidate =
      process.env.GVY_TEST_SERVER_JAR ??
      path.resolve(
        __dirname,
        "../../../../../../gls/build/editor-server/gls.jar",
      );
    assert.ok(
      existsSync(candidate),
      "Build and stage the candidate server before editor tests",
    );
    const hash = (file: string) =>
      createHash("sha256").update(readFileSync(file)).digest("hex");
    assert.strictEqual(
      hash(
        vscode.Uri.joinPath(extension.extensionUri, "server/gls.jar").fsPath,
      ),
      hash(candidate),
      "The editor must exercise the candidate server bytes",
    );
    await extension.activate();
    const workspace = vscode.workspace.workspaceFolders?.[0];
    assert.ok(workspace);
    document = await vscode.workspace.openTextDocument(
      vscode.Uri.joinPath(workspace.uri, "DependencySource.groovy"),
    );
    await vscode.window.showTextDocument(document);
  });

  async function definitions(source: vscode.TextDocument, offset: number) {
    const result = await vscode.commands.executeCommand<
      Array<vscode.Location | vscode.LocationLink>
    >(
      "vscode.executeDefinitionProvider",
      source.uri,
      source.positionAt(offset),
    );
    assert.ok(
      result && result.length > 0,
      "Expected a real editor definition result",
    );
    return result.map((location) =>
      "targetUri" in location
        ? { uri: location.targetUri, range: location.targetSelectionRange }
        : location,
    );
  }

  test("annotation and import open the same exact readonly Java declaration and its type", async () => {
    const text = document.getText();
    const fromImport = (
      await definitions(document, text.indexOf("CompileStatic"))
    )[0];
    const fromAnnotation = (
      await definitions(document, text.indexOf("@CompileStatic") + 1)
    )[0];
    assert.strictEqual(
      fromImport.uri.toString(),
      fromAnnotation.uri.toString(),
    );
    assert.strictEqual(
      fromAnnotation.uri.scheme,
      "gvy-source",
      "The negotiated source viewer must be readonly",
    );
    const source = await vscode.workspace.openTextDocument(fromAnnotation.uri);
    assert.strictEqual(source.getText(fromAnnotation.range), "CompileStatic");
    assert.strictEqual(source.languageId, "java");
    const editor = await vscode.window.showTextDocument(source);
    const original = source.getText();
    const applied = await editor.edit((edit) =>
      edit.insert(new vscode.Position(0, 0), "not a source edit"),
    );
    assert.strictEqual(
      applied,
      false,
      "The dependency source editor must refuse changes",
    );
    assert.strictEqual(source.getText(), original);
    const typeOffset = original.indexOf("TypeCheckingMode value");
    assert.ok(
      typeOffset >= 0,
      "Expected the original CompileStatic source declaration",
    );
    const target = (await definitions(source, typeOffset))[0];
    const typeSource = await vscode.workspace.openTextDocument(target.uri);
    assert.strictEqual(typeSource.getText(target.range), "TypeCheckingMode");
    assert.strictEqual(target.uri.scheme, "gvy-source");
    assert.strictEqual(
      target.uri.path.split("/")[1],
      fromAnnotation.uri.path.split("/")[1],
      "Both hops must use the same verified source archive",
    );
  });

  test("collector sources remain browsable through native source annotation heads", async () => {
    const text = document.getText();
    const target = (
      await definitions(document, text.indexOf("@Immutable") + 1)
    )[0];
    assert.strictEqual(target.uri.scheme, "gvy-source");
    const source = await vscode.workspace.openTextDocument(target.uri);
    assert.strictEqual(source.getText(target.range), "Immutable");
    const collector = source.getText().indexOf("@AnnotationCollector");
    assert.ok(
      collector >= 0,
      "Expected the original Immutable collector source",
    );
    const next = (await definitions(source, collector + 1))[0];
    const nextSource = await vscode.workspace.openTextDocument(next.uri);
    assert.strictEqual(nextSource.getText(next.range), "AnnotationCollector");
  });

  test("closing and reopening a source preserves its immutable content", async () => {
    const target = (
      await definitions(
        document,
        document.getText().indexOf("@CompileStatic") + 1,
      )
    )[0];
    const source = await vscode.workspace.openTextDocument(target.uri);
    const expected = source.getText();
    await vscode.window.showTextDocument(source);
    await vscode.commands.executeCommand("workbench.action.closeActiveEditor");
    const reopened = await vscode.workspace.openTextDocument(target.uri);
    assert.strictEqual(reopened.getText(), expected);
    assert.strictEqual(reopened.uri.toString(), target.uri.toString());
  });
});
