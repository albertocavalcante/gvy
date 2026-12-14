// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import {
  executableFileName,
  expandLeadingTilde,
  expandPathTildes,
  isCommandName,
  listExecutablesOnPath,
  requireExecutableOnPath,
  requireJavaOnPath,
  resolveJavaOnPath,
} from "../../../src/java/pathResolver";

const existing =
  (...files: string[]) =>
  (candidate: string) =>
    files.includes(candidate);

describe("resolveJavaOnPath", () => {
  it("skips relative, dot and empty entries even when java exists there", () => {
    const result = resolveJavaOnPath({
      platform: "linux",
      pathValue: "bin::.:./bin:/opt/jdk/bin",
      isExecutable: existing(
        "bin/java",
        "./bin/java",
        "java",
        "/opt/jdk/bin/java",
      ),
    });
    assert.strictEqual(result, "/opt/jdk/bin/java");
  });

  it("returns undefined when only relative entries hold java", () => {
    const result = resolveJavaOnPath({
      platform: "linux",
      pathValue: ":.:relative",
      isExecutable: () => true,
    });
    assert.strictEqual(result, undefined);
  });

  it("picks the first absolute entry containing java", () => {
    const result = resolveJavaOnPath({
      platform: "darwin",
      pathValue: "/a/bin:/b/bin:/c/bin",
      isExecutable: existing("/b/bin/java", "/c/bin/java"),
    });
    assert.strictEqual(result, "/b/bin/java");
  });

  it("handles the Windows form", () => {
    const result = resolveJavaOnPath({
      platform: "win32",
      pathValue: "tools;.;;C:\\Missing;C:\\jdk\\bin",
      isExecutable: existing("C:\\jdk\\bin\\java.exe", "tools\\java.exe"),
    });
    assert.strictEqual(result, "C:\\jdk\\bin\\java.exe");
  });

  it("returns undefined for an empty or missing PATH", () => {
    const isExecutable = () => true;
    assert.strictEqual(
      resolveJavaOnPath({ platform: "linux", pathValue: "", isExecutable }),
      undefined,
    );
    assert.strictEqual(
      resolveJavaOnPath({
        platform: "linux",
        pathValue: undefined,
        isExecutable,
      }),
      undefined,
    );
  });

  it("requireJavaOnPath fails with a clear error", () => {
    assert.throws(
      () =>
        requireJavaOnPath({
          platform: "linux",
          pathValue: "/usr/bin",
          isExecutable: () => false,
        }),
      /No java executable found/,
    );
  });

  it("accepts only drive-absolute and UNC entries on win32", () => {
    const entries = [
      "C:foo",
      "C:",
      "\\foo",
      "\\\\server\\share\\bin",
      '"D:\\quoted dir"',
      "E:/fwd",
    ];
    const found = listExecutablesOnPath({
      name: "java",
      platform: "win32",
      pathValue: entries.join(";"),
      isExecutable: () => true,
    });
    assert.deepStrictEqual(found, [
      "\\\\server\\share\\bin\\java.exe",
      "D:\\quoted dir\\java.exe",
      "E:\\fwd\\java.exe",
    ]);
  });

  it("looks up other command names and adds .exe on win32", () => {
    assert.strictEqual(executableFileName("java21", "win32"), "java21.exe");
    assert.strictEqual(executableFileName("java.cmd", "win32"), "java.cmd");
    assert.strictEqual(executableFileName("java21", "linux"), "java21");
    assert.strictEqual(isCommandName("java", "linux"), true);
    assert.strictEqual(isCommandName("bin/java", "linux"), false);
    assert.strictEqual(isCommandName("bin\\java", "win32"), false);
    assert.throws(
      () =>
        requireExecutableOnPath({
          name: "java21",
          platform: "linux",
          pathValue: "/usr/bin",
          isExecutable: () => false,
          hint: "custom hint",
        }),
      /java21 executable.*custom hint/,
    );
  });

  it("uses a caller-supplied hint instead of the server-launch one", () => {
    assert.throws(
      () =>
        requireJavaOnPath({
          platform: "linux",
          pathValue: "",
          isExecutable: () => false,
          hint: "Set groovy.project.javaHome.",
        }),
      (error: Error) =>
        /groovy\.project\.javaHome/.test(error.message) &&
        !/languageServer\.javaHome/.test(error.message),
    );
  });

  it("expands only a leading ~ alone or before a separator", () => {
    assert.strictEqual(expandLeadingTilde("~", "/h"), "/h");
    assert.strictEqual(expandLeadingTilde("~/bin", "/h"), "/h/bin");
    assert.strictEqual(expandLeadingTilde("~x/bin", "/h"), "~x/bin");
    assert.strictEqual(expandLeadingTilde("/a/~/b", "/h"), "/a/~/b");
    assert.strictEqual(
      expandPathTildes("~/a:/b:~/c", "linux", "/h"),
      "/h/a:/b:/h/c",
    );
    assert.strictEqual(expandPathTildes(undefined, "linux", "/h"), undefined);
  });
});
