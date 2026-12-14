// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import { serverEnvironment } from "../../../src/server/serverEnvironment";

describe("serverEnvironment", () => {
  it("removes the JVM option variables and keeps the rest", () => {
    const input = {
      JAVA_TOOL_OPTIONS: "-javaagent:x.jar",
      _JAVA_OPTIONS: "-Xmx1",
      JDK_JAVA_OPTIONS: "-Xmx2",
      PATH: "/usr/bin",
      HOME: "/home/u",
    };
    assert.deepStrictEqual(serverEnvironment(input, "linux"), {
      PATH: "/usr/bin",
      HOME: "/home/u",
    });
  });

  it("matches names case-insensitively on win32 only", () => {
    const input = { Java_Tool_Options: "x", jdk_java_options: "y", Path: "C:\\" };
    assert.deepStrictEqual(serverEnvironment(input, "win32"), { Path: "C:\\" });
    assert.deepStrictEqual(serverEnvironment(input, "linux"), input);
  });

  it("does not mutate its input", () => {
    const input = { JAVA_TOOL_OPTIONS: "x", A: "1" };
    serverEnvironment(input, "linux");
    assert.deepStrictEqual(input, { JAVA_TOOL_OPTIONS: "x", A: "1" });
  });
});
