// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

const assert = require("node:assert/strict");
const path = require("node:path");
const { test } = require("node:test");
const { createSourcePlan, sourceEnvironment } = require("../source-install.js");

test("source install plan stages file execution runtime and sets GVY_RUNTIME_SOURCE", () => {
  const plan = createSourcePlan("/repo", "/scratch/build-root", {
    GVY_RUNTIME_SOURCE: "/stale/runtime",
  });
  const serverStep = plan.steps.find((step) => step.phase === "server");
  const packageStep = plan.steps.find((step) => step.phase === "package");
  assert.ok(serverStep, "plan must include server step");
  assert.ok(packageStep, "plan must include package step");

  const gradleArgs = serverStep.args.map((arg) => arg.replaceAll('"', ""));
  assert.ok(gradleArgs.includes(":gls:stageEditorServer"));
  assert.ok(gradleArgs.includes("stageFileExecutionRuntime"));
  assert.ok(gradleArgs.includes(":gls:smokeShadowJar"));

  const expectedRuntime = path.join(path.dirname(plan.jar), "runtime");
  assert.equal(packageStep.env.GLS_LOCAL_JAR, plan.jar);
  assert.equal(packageStep.env.GVY_RUNTIME_SOURCE, expectedRuntime);
  assert.equal(packageStep.env.FORCE_DOWNLOAD, "true");
  assert.equal(packageStep.env.SKIP_PREPARE_SERVER, "false");
});

test("sourceEnvironment overrides inherited GVY_RUNTIME_SOURCE with staged runtime next to jar", () => {
  const jar = path.join(
    "/build-root",
    "build",
    "gls",
    "editor-server",
    "gls.jar",
  );
  const env = sourceEnvironment({ GVY_RUNTIME_SOURCE: "/other/runtime" }, jar);
  assert.equal(env.GLS_LOCAL_JAR, jar);
  assert.equal(env.GVY_RUNTIME_SOURCE, path.join(path.dirname(jar), "runtime"));
});
