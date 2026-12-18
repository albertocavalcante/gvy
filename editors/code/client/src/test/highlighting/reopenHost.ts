// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
/** Editor-driven visits to the one disposable Edit fixture. */
import * as vscode from "vscode";
import { readFileSync, renameSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { setTimeout as pause } from "node:timers/promises";

type Document = vscode.TextDocument;
const uri = () => vscode.Uri.file(join(__dirname, "Edit.groovy"));

async function waitUntil(ready: () => boolean, step: string) {
  const deadline = performance.now() + 6000;
  while (!ready()) {
    if (performance.now() > deadline)
      throw Error("Timed out waiting for Edit " + step);
    await pause(30);
  }
}

/** openTextDocument can keep the underlying model alive after closing the tab. */
export async function openEdit() {
  await vscode.commands.executeCommand("vscode.open", uri(), {
    preview: false,
    preserveFocus: false,
  });
  const active = () => vscode.window.activeTextEditor?.document;
  await waitUntil(
    () => active()?.uri.toString() === uri().toString(),
    "editor",
  );
  const doc = active();
  if (!doc || doc.isClosed || doc.uri.toString() !== uri().toString())
    throw Error("Missing Edit");
  return doc;
}

export class EditVisits {
  private readonly events: {
    action: "close" | "open";
    doc: Document;
    at: number;
  }[] = [];
  private readonly listeners: vscode.Disposable[];
  private current: Document;
  private version: number;
  private source: string;

  constructor(
    doc: Document,
    private readonly original: string,
    clock: number,
  ) {
    this.current = doc;
    this.version = doc.version;
    this.source = original;
    this.check(1);
    const record = (action: "open" | "close") => (document: Document) => {
      if (document.uri.toString() === uri().toString())
        this.events.push({
          action,
          doc: document,
          at: performance.now() - clock,
        });
    };
    this.listeners = [
      vscode.workspace.onDidCloseTextDocument(record("close")),
      vscode.workspace.onDidOpenTextDocument(record("open")),
    ];
  }

  check(generation: number) {
    const editor = vscode.window.activeTextEditor;
    if (
      this.events.length !== 2 * (generation - 1) ||
      editor?.document !== this.current ||
      this.current.isClosed ||
      this.current.isDirty ||
      this.current.version !== this.version ||
      this.current.uri.toString() !== uri().toString() ||
      this.current.getText() !== this.source ||
      readFileSync(uri().fsPath, "utf8") !== this.source
    )
      throw Error("Changed Edit generation " + generation);
    return this.current;
  }

  private replace(text: string) {
    // Replace a file in the private test profile, never a supplied workspace path.
    const staged = join(__dirname, "Edit.next");
    writeFileSync(staged, text, { flag: "wx", mode: 0o600 });
    renameSync(staged, uri().fsPath);
    this.source = text;
  }

  async next(generation: 2 | 3, beforeOpen: () => void) {
    const previous = this.check(generation - 1);
    const tabs = () =>
      vscode.window.tabGroups.all
        .flatMap((g) => g.tabs)
        .filter(
          (t) =>
            t.input instanceof vscode.TabInputText &&
            t.input.uri.toString() === uri().toString(),
        );
    const offset = this.events.length;
    const openTabs = tabs();
    if (openTabs.length !== 1 || !openTabs[0].isActive)
      throw Error("Expected a single active Edit tab");
    await vscode.commands.executeCommand("workbench.action.closeActiveEditor");
    await waitUntil(
      () => this.events.length > offset && previous.isClosed && !tabs().length,
      "close event",
    );
    const close = this.events[offset];
    if (
      this.events.length !== offset + 1 ||
      close.action !== "close" ||
      close.doc !== previous ||
      vscode.workspace.textDocuments.some(
        (d) => d.uri.toString() === uri().toString(),
      )
    )
      throw Error("Unexpected Edit close");
    this.replace(generation === 2 ? "\n" + this.original : this.original);
    beforeOpen();
    const doc = await openEdit();
    await waitUntil(() => this.events.length > offset + 1, "open event");
    const open = this.events[offset + 1];
    if (
      open.action !== "open" ||
      open.doc !== doc ||
      this.events.some(
        (e) => e.action === "close" && (!e.doc.isClosed || e.doc === doc),
      )
    )
      throw Error("Unexpected Edit reopen");
    this.current = doc;
    this.version = doc.version;
    this.check(generation);
    return { generation, closedAt: close.at, openedAt: open.at };
  }

  dispose() {
    for (const listener of this.listeners) listener.dispose();
    if (this.source !== this.original) this.replace(this.original);
  }
}
