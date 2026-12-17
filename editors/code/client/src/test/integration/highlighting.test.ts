// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { strict as assert } from "node:assert";
import * as vscode from "vscode";
import { both } from "../highlighting/capture";

suite("Groovy grammar evidence", () => {
  test("the installed stock grammar and gvy match their own VS Code scope captures", async () => {
    const [stock, bundled] = await both(vscode.env.appRoot);
    assert.deepEqual(stock.unavailable, ["text.html.javadoc"]);
    assert.deepEqual(bundled.unavailable, []);
    assert.notEqual(stock.reference.sha256, bundled.reference.sha256);
    for (const arm of [stock, bundled]) {
      assert.equal(arm.installation.version, vscode.version);
      assert.equal(arm.reference.editorVersion, "1.148.0");
      assert.equal(arm.files.length, 9);
      assert.equal(
        arm.files.filter((f) => f.version === 1).flatMap((f) => f.probes)
          .length,
        26,
      );
    }
  });
});
