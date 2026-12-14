// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import { envJavaHomes } from "../../../src/java/envDiscovery";

const realpath = async (file: string) =>
  file === "/usr/bin/java" ? "/usr/bin/java" : file;

describe("envJavaHomes", () => {
  it("ignores relative JAVA_HOME and relative or empty PATH entries", async () => {
    const homes = await envJavaHomes({
      env: { JAVA_HOME: "jdk", JDK_HOME: ".", PATH: "::.:rel/bin:/opt/j/bin" },
      platform: "linux",
      realpath,
      isExecutable: () => true,
    });
    assert.deepStrictEqual(homes, [{ home: "/opt/j", source: "PATH" }]);
  });

  it("reports absolute JAVA_HOME and JDK_HOME with their sources", async () => {
    const homes = await envJavaHomes({
      env: { JAVA_HOME: "/jdk17/", JDK_HOME: "/jdk21", PATH: "" },
      platform: "linux",
      realpath,
      isExecutable: () => false,
    });
    assert.deepStrictEqual(homes, [
      { home: "/jdk21", source: "JDK_HOME" },
      { home: "/jdk17", source: "JAVA_HOME" },
    ]);
  });

  it("follows symlinks to the real home and skips a missing target", async () => {
    const homes = await envJavaHomes({
      env: { PATH: "/brew/bin:/gone/bin" },
      platform: "linux",
      realpath: async (file) =>
        file === "/brew/bin/java" ? "/cellar/jdk/bin/java" : undefined,
      isExecutable: () => true,
    });
    assert.deepStrictEqual(homes, [{ home: "/cellar/jdk", source: "PATH" }]);
  });

  it("skips the macOS /usr launcher stub", async () => {
    const homes = await envJavaHomes({
      env: { PATH: "/usr/bin" },
      platform: "darwin",
      realpath,
      isExecutable: () => true,
    });
    assert.deepStrictEqual(homes, []);
  });
});
