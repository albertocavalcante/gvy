// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

/** Present only the documents already measured through the packaged provider. */
import * as vscode from "vscode";
import { existsSync, renameSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { setTimeout as pause } from "node:timers/promises";
import { verify } from "./host";
import type { LivePlan } from "./packaged";
import type { Theme } from "./overlay";

export async function showLive(
  fixtures: LivePlan["fixtures"],
  theme: Theme,
  documents: Map<string, vscode.TextDocument>,
) {
  for (const [i, { id, sourceSha256: hash }] of fixtures.entries()) {
    const doc = documents.get(id);
    if (!doc || doc.isClosed) throw Error("Missing measured document");
    const uri = vscode.Uri.file(join(__dirname, id + ".groovy")).toString();
    const ticket = { id, uri, version: 1, hash, generation: i + 1 };
    const editor = await vscode.window.showTextDocument(doc, {
      preview: false,
      preserveFocus: false,
    });
    let changed = false;
    const active = vscode.window.onDidChangeActiveTextEditor((current) => {
      if (current !== editor) changed = true;
    });
    const color = vscode.window.onDidChangeActiveColorTheme(() => {
      changed = true;
    });
    const check = () => {
      if (changed || vscode.window.activeTextEditor !== editor)
        throw Error("Changed visible editor");
      verify({ variant: "C", theme }, ticket, doc);
    };
    try {
      check();
      const ready = join(__dirname, id + ".ready");
      writeFileSync(ready + ".tmp", JSON.stringify(ticket), {
        flag: "wx",
        mode: 0o600,
      });
      renameSync(ready + ".tmp", ready);
      const deadline = performance.now() + 35000;
      while (!existsSync(join(__dirname, id + ".ack"))) {
        check();
        if (performance.now() > deadline)
          throw Error("Missing live paint acknowledgement");
        await pause(25);
      }
      check();
    } finally {
      active.dispose();
      color.dispose();
    }
  }
}
