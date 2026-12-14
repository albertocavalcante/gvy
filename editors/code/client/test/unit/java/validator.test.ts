// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import proxyquire from "proxyquire";

type Validator = typeof import("../../../src/java/validator");

function load(findJava: () => Promise<unknown>): Validator {
  return proxyquire.noCallThru()("../../../src/java/validator", {
    vscode: { workspace: {}, window: {}, commands: {} },
    "./finder": {
      findJava,
      findJavaSync: () => "/path/java",
      MINIMUM_JAVA_VERSION: 17,
    },
  });
}

describe("getJavaExecutable", () => {
  const validator = load(async () => null);

  it("builds the executable from an absolute java home", () => {
    const exe = validator.getJavaExecutable({
      path: "/jdk",
      version: 21,
      source: "setting",
    });
    assert.match(exe, /[\\/]jdk[\\/]bin[\\/]java(\.exe)?$/);
  });

  it("refuses a relative java home", () => {
    assert.throws(
      () =>
        validator.getJavaExecutable({
          path: "jdk",
          version: 21,
          source: "setting",
        }),
      /relative Java home/,
    );
  });

  it("falls back to the absolute PATH walk without a resolution", () => {
    assert.strictEqual(validator.getJavaExecutable(), "/path/java");
  });
});

describe("validateJava", () => {
  it("surfaces why a relative java home could not be used", async () => {
    const validator = load(async () => {
      throw new Error("javaHome is relative and no workspace folder is open");
    });
    const result = await validator.validateJava();
    assert.strictEqual(result.isValid, false);
    assert.match(result.error ?? "", /relative and no workspace folder/);
  });
});
