// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import {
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
});
