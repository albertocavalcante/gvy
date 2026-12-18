// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { strict as assert } from "node:assert";
import {
  routeFor,
  quietBeforeEdit,
  verifyEditor,
  verifyActivation,
  type Activation,
} from "../../src/test/highlighting/activation";

describe("Packaged activation controls", () => {
  it("pins both editors separately and rejects a switched binary", () => {
    const floor = "2c33b50b16c472efe58357d1d2a8a5414bc23fbf",
      reference = "661626d0e72f97806550790a98fb87116c9db825";
    verifyEditor("1.144.0", floor);
    verifyEditor("1.148.0", reference);
    assert.throws(() => verifyEditor("1.148.0", floor));
    assert.throws(() => verifyEditor("1.144.0", reference));
    assert.throws(() => verifyEditor("1.144.1", floor));
  });
  it("requires a named route and keeps Groovy first as the default", () => {
    assert.equal(routeFor(undefined), "groovy");
    for (const choice of ["", "gdsl-typo", "ALL", "untitled "])
      assert.throws(() => routeFor(choice));
  });
  it("rejects a late server launch before a Groovy open could mask it", async () => {
    const attempts: string[] = [];
    const count = () => attempts.length;
    await quietBeforeEdit(count, async (ms: number) => {
      assert.equal(ms, 1500);
    });
    await assert.rejects(
      quietBeforeEdit(count, async () => {
        await Promise.resolve();
        attempts.push("spawn");
      }),
      /deferred/,
    );
    await assert.rejects(
      quietBeforeEdit(count, async () => assert.fail("already started")),
      /deferred/,
    );
  });
  const routes: Activation[] = [
    {
      route: "reopen",
      scheme: "file",
      language: "groovy",
      project: false,
      initial: 1,
    },
    {
      route: "groovy",
      scheme: "file",
      language: "groovy",
      project: false,
      initial: 1,
    },
    {
      route: "jenkins",
      scheme: "file",
      language: "jenkinsfile",
      project: false,
      initial: 1,
    },
    {
      route: "untitled",
      scheme: "untitled",
      language: "groovy",
      project: false,
      initial: 1,
    },
    {
      route: "gdsl",
      scheme: "file",
      language: "gdsl",
      project: false,
      initial: 0,
    },
    {
      route: "gdsl-project",
      scheme: "file",
      language: "gdsl",
      project: true,
      initial: 1,
    },
  ];
  it("refuses early launches, suppressed starts, the wrong language, workspace or scheme and swapped routes", () => {
    for (const expected of routes) {
      assert.deepEqual(verifyActivation(expected.route, expected), expected);
      for (const key of Object.keys(expected)) {
        assert.throws(() =>
          verifyActivation(expected.route, { ...expected, [key]: undefined }),
        );
      }
      for (const wrong of [
        { initial: 1 - expected.initial },
        { initial: 2 },
        { language: "plaintext" },
        { scheme: "other" },
        { project: !expected.project },
        { route: "wrong" },
      ])
        assert.throws(() =>
          verifyActivation(expected.route, { ...expected, ...wrong }),
        );
    }
  });
});
