// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import {
  resolveGlobList,
  resolvePathList,
  resolveSettingPath,
} from "../../../src/configuration/workspacePaths";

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

  it("passes URIs through untouched", () => {
    assert.strictEqual(
      resolveSettingPath("file:///etc/x.properties", undefined, {
        platform: "linux",
      }),
      "file:///etc/x.properties",
    );
  });

  it("passes only file: URIs through, not anything with a colon", () => {
    assert.strictEqual(
      resolveSettingPath("FILE:///x", "/ws", { platform: "linux" }),
      "FILE:///x",
    );
    assert.strictEqual(
      resolveSettingPath("a.jar:b.jar", "/ws", { platform: "linux" }),
      "/ws/a.jar:b.jar",
    );
    assert.strictEqual(
      resolveSettingPath("http://x/y", "/ws", { platform: "linux" }),
      "/ws/http:/x/y",
    );
  });

  it("joins glob patterns to the workspace with / on every platform", () => {
    assert.deepStrictEqual(
      resolveGlobList(
        ["gdsl/*.gdsl", "./a.gdsl", "C:\\abs\\*.gdsl", "file:///x.gdsl"],
        "C:\\ws\\",
        "s",
        "win32",
      ),
      [
        "C:/ws/gdsl/*.gdsl",
        "C:/ws/a.gdsl",
        "C:\\abs\\*.gdsl",
        "file:///x.gdsl",
      ],
    );
    assert.deepStrictEqual(resolveGlobList(["g/*.gdsl"], "/ws", "s", "linux"), [
      "/ws/g/*.gdsl",
    ]);
  });

  it("keeps unresolvable list entries and resolves the rest", () => {
    const warnings: string[] = [];
    const warn = console.warn;
    console.warn = (m: string) => warnings.push(m);
    try {
      assert.deepStrictEqual(
        resolvePathList(["a/b", "/abs"], undefined, "s", "linux"),
        ["a/b", "/abs"],
      );
      assert.deepStrictEqual(
        resolvePathList(["a/b", "/abs"], "/ws", "s", "linux"),
        ["/ws/a/b", "/abs"],
      );
    } finally {
      console.warn = warn;
    }
    assert.strictEqual(warnings.length, 1);
  });
});
