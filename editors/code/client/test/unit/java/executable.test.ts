// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import {
  normalizePlanExecutable,
  resolveExecutableSetting,
} from "../../../src/java/executable";

const onPath = (...files: string[]) => ({
  platform: "linux" as const,
  pathValue: ".:/opt/jdk/bin:/usr/bin",
  isExecutable: (candidate: string) => files.includes(candidate),
});

describe("resolveExecutableSetting", () => {
  it("looks up a bare command name on absolute PATH entries", () => {
    const context = onPath("/usr/bin/java21", "./java21");
    assert.strictEqual(
      resolveExecutableSetting("java21", "/ws", "s", context),
      "/usr/bin/java21",
    );
  });

  it("fails clearly when a command name is not on PATH", () => {
    assert.throws(
      () => resolveExecutableSetting("java", "/ws", "s", onPath()),
      /No java executable found/,
    );
  });

  it("resolves a value with a separator against the workspace folder", () => {
    assert.strictEqual(
      resolveExecutableSetting("tools/java", "/ws", "s", onPath()),
      "/ws/tools/java",
    );
    assert.strictEqual(
      resolveExecutableSetting("/opt/java", "/ws", "s", onPath()),
      "/opt/java",
    );
  });

  it("ignores an empty value", () => {
    assert.strictEqual(
      resolveExecutableSetting("", "/ws", "s", onPath()),
      undefined,
    );
  });
});

describe("normalizePlanExecutable", () => {
  it("keeps absolute paths", () => {
    assert.strictEqual(
      normalizePlanExecutable("/jdk/bin/java", onPath()),
      "/jdk/bin/java",
    );
  });

  it("resolves a bare java through the PATH walk", () => {
    assert.strictEqual(
      normalizePlanExecutable("java", onPath("/opt/jdk/bin/java", "./java")),
      "/opt/jdk/bin/java",
    );
  });

  it("refuses a relative path with a separator", () => {
    assert.throws(
      () => normalizePlanExecutable("bin/java", onPath("/opt/jdk/bin/java")),
      /Java executable for this run.*relative path/,
    );
  });

  it("uses java.exe and drive-absolute rules on win32", () => {
    const context = {
      platform: "win32" as const,
      pathValue: "\\foo;C:\\jdk\\bin",
      isExecutable: () => true,
    };
    assert.strictEqual(
      normalizePlanExecutable("java", context),
      "C:\\jdk\\bin\\java.exe",
    );
    assert.throws(() => normalizePlanExecutable("..\\java.exe", context));
  });
});
