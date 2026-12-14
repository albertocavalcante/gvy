// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import { resolveSettingPath } from "../../../src/configuration/workspacePaths";

describe("resolveSettingPath", () => {
  it("passes absolute paths through", () => {
    assert.strictEqual(
      resolveSettingPath("/opt/jdk", "/ws", { platform: "linux" }),
      "/opt/jdk",
    );
    assert.strictEqual(
      resolveSettingPath("C:\\jdk", "C:\\ws", { platform: "win32" }),
      "C:\\jdk",
    );
  });

  it("resolves relative paths against the workspace folder", () => {
    assert.strictEqual(
      resolveSettingPath("tools/jdk", "/ws", { platform: "linux" }),
      "/ws/tools/jdk",
    );
    assert.strictEqual(
      resolveSettingPath("tools\\jdk", "C:\\ws", { platform: "win32" }),
      "C:\\ws\\tools\\jdk",
    );
  });

  it("ignores a relative path with a warning when there is no workspace", () => {
    const warnings: string[] = [];
    const result = resolveSettingPath("tools/jdk", undefined, {
      platform: "linux",
      settingName: "groovy.x",
      warn: (m) => warnings.push(m),
    });
    assert.strictEqual(result, undefined);
    assert.strictEqual(warnings.length, 1);
    assert.match(warnings[0], /groovy\.x/);
  });

  it("treats empty and undefined values as unset", () => {
    assert.strictEqual(resolveSettingPath(undefined, "/ws"), undefined);
    assert.strictEqual(resolveSettingPath("  ", "/ws"), undefined);
  });
});
