// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
/** Executed by VS Code's extension test runner. Does not register a provider. */
import * as vscode from "vscode";
import { createHash } from "node:crypto";
import { readFileSync, realpathSync, writeFileSync, renameSync } from "node:fs";
import { join } from "node:path";
import { setTimeout as pause } from "node:timers/promises";
import { isDeepStrictEqual } from "node:util";
import {
  assess,
  probe,
  observeLaunches,
  verifyLaunch,
  verifyPackage,
  type Legend,
} from "./live";
import {
  quietBeforeEdit,
  verifyActivation,
  workspaceRoute,
} from "./activation";
import type { LivePlan } from "./packaged";

const digest = (text: string) =>
  createHash("sha256").update(text).digest("hex");
async function trigger(
  plan: LivePlan,
  extension: vscode.Extension<unknown>,
  monitor: ReturnType<typeof observeLaunches>,
  jar: string,
) {
  const route = plan.route,
    workspace = join(__dirname, "workspace");
  const folders = vscode.workspace.workspaceFolders ?? [];
  if (
    workspaceRoute(route)
      ? folders.length !== 1 || folders[0].uri.fsPath !== workspace
      : folders.length !== 0
  )
    throw Error("Unexpected activation workspace");
  const path =
    route === "jenkins"
      ? join(__dirname, "Jenkinsfile")
      : workspaceRoute(route)
        ? join(workspace, "pipeline.gdsl")
        : join(__dirname, "Edit.groovy");
  const doc =
    route === "untitled"
      ? await vscode.workspace.openTextDocument({
          language: "groovy",
          content: "class Scratch {}",
        })
      : await vscode.workspace.openTextDocument(vscode.Uri.file(path));
  if (doc.isClosed || (route !== "untitled" && doc.uri.fsPath !== path))
    throw Error("Wrong activation source");
  const deadline = performance.now() + 30000;
  // Calling extension.activate() would conceal a missing automatic activation.
  while (!extension.isActive) {
    if (performance.now() > deadline)
      throw Error("Missing automatic activation for " + route);
    await pause(25);
  }
  // Extension activation awaits project discovery in the GDSL branch. The
  // isolated folder can contain only the trigger and the optional .gvy file.
  let project = false;
  if (workspaceRoute(route)) {
    const files = await vscode.workspace.findFiles("**/*", null, 3);
    const expected = [path];
    if (files.some((file) => file.fsPath === join(workspace, "Project.gvy"))) {
      project = true;
      expected.push(join(workspace, "Project.gvy"));
    }
    if (
      !isDeepStrictEqual(
        files.map((file) => file.fsPath).sort(),
        expected.sort(),
      )
    )
      throw Error("Unexpected project inventory");
  }
  // FIXME(#2796): retain the project-start failure before a later Groovy open can mask it.
  //   See: https://github.com/albertocavalcante/gvy/issues/2796
  const fact = verifyActivation(route, {
    route,
    scheme: doc.uri.scheme,
    language: doc.languageId,
    project,
    initial: monitor.attempts.length,
  });
  if (fact.initial) verifyLaunch(monitor.attempts, jar);
  return fact;
}

async function waitForDeferredProvider(uri: vscode.Uri) {
  const deadline = performance.now() + 30000;
  while (performance.now() <= deadline) {
    if (
      await vscode.commands.executeCommand(
        "vscode.provideDocumentSemanticTokensLegend",
        uri,
      )
    )
      return;
    await pause(50);
  }
  throw Error("Missing server after deferred GDSL startup");
}

async function observe(plan: LivePlan) {
  const extension = vscode.extensions.getExtension("albertocavalcante.gvy");
  if (
    !extension ||
    extension.isActive ||
    realpathSync(extension.extensionPath) !== plan.root ||
    realpathSync(vscode.env.appRoot) !== plan.app ||
    vscode.version !== plan.version ||
    vscode.workspace.textDocuments.some((d) =>
      ["groovy", "gdsl", "jenkinsfile"].includes(d.languageId),
    )
  )
    throw Error("Expected a cold packaged Groovy extension before the trigger");
  const grammars = vscode.extensions.all.filter((e) =>
    e.packageJSON.contributes?.grammars?.some(
      (g: { language: string }) => g.language === "groovy",
    ),
  );
  if (grammars.length !== 1 || grammars[0].id !== extension.id)
    throw Error("Ambiguous grammar");
  const jar = verifyPackage(plan.root, plan.hash);
  const monitor = observeLaunches();
  const observations = [];
  let legend: Legend | undefined;
  const clock = performance.now();
  try {
    const activation = await trigger(plan, extension, monitor, jar);
    for (const { id, source, sourceSha256 } of plan.fixtures) {
      const uri = vscode.Uri.file(join(__dirname, id + ".groovy"));
      if (activation.initial === 0 && observations.length === 0)
        await quietBeforeEdit(() => monitor.attempts.length, pause);
      const doc = await vscode.workspace.openTextDocument(uri);
      const verify = () => {
        const config = vscode.workspace.getConfiguration("groovy", doc);
        if (
          doc.isClosed ||
          doc.isDirty ||
          doc.version !== 1 ||
          doc.languageId !== "groovy" ||
          doc.uri.toString() !== uri.toString() ||
          doc.getText() !== source ||
          digest(source) !== sourceSha256
        )
          throw Error("Changed " + id + " document");
        if (
          config.get("server.path") ||
          config.get("update.checkOnStartup") !== false ||
          !isDeepStrictEqual(config.get("server.vmargs"), plan.vmargs) ||
          vscode.workspace
            .getConfiguration("editor", doc)
            .get("semanticHighlighting.enabled") !== true ||
          vscode.workspace.getConfiguration("workbench").get("colorTheme") !==
            "Dark+"
        )
          throw Error("Unexpected editor settings");
      };
      verify();
      if (activation.initial === 0 && observations.length === 0)
        await waitForDeferredProvider(uri);
      verifyLaunch(monitor.attempts, jar);
      const probes: number[][] = [];
      const elapsed: number[] = [];
      const responseIds: number[] = [];
      for (let i = 0; i < 3; i++) {
        if (i) await pause(i === 1 ? 500 : 250);
        verify();
        const result = await probe(monitor.attempts[0], () =>
          vscode.commands.executeCommand<vscode.SemanticTokens>(
            "vscode.provideDocumentSemanticTokens",
            uri,
          ),
        );
        responseIds.push(result.id);
        elapsed.push(performance.now() - clock);
        verify();

        const roles =
          await vscode.commands.executeCommand<vscode.SemanticTokensLegend>(
            "vscode.provideDocumentSemanticTokensLegend",
            uri,
          );
        if (!roles) throw Error("Missing legend");
        const current = {
          tokenTypes: [...roles.tokenTypes],
          tokenModifiers: [...roles.tokenModifiers],
        };
        if (legend && !isDeepStrictEqual(legend, current))
          throw Error("Changed legend");
        legend = current;
        probes.push(result.data);
        verify();
        verifyLaunch(monitor.attempts, jar);
      }
      if (!legend) throw Error("No legend");
      const sample = assess(source, legend, probes);
      observations.push({
        id,
        sourceSha256,
        version: doc.version,
        elapsed,
        responseIds,
        ...sample,
        repeat: probes[2],
      });
    }
    verifyPackage(plan.root, plan.hash);
    verifyLaunch(monitor.attempts, jar);
    return {
      label: "packaged-groovy",
      activation,
      version: vscode.version,
      starts: monitor.attempts.length,
      legend,
      observations,
    };
  } finally {
    monitor.dispose();
  }
}

export async function run() {
  const file = join(__dirname, "result.json");
  let result;
  try {
    result = await observe(
      JSON.parse(readFileSync(join(__dirname, "plan.json"), "utf8")),
    );
  } catch (error) {
    result = { error: error instanceof Error ? error.message : "Host failure" };
  }
  writeFileSync(file + ".tmp", JSON.stringify(result), {
    flag: "wx",
    mode: 0o600,
  });
  renameSync(file + ".tmp", file);
  // The parent owns the editor and reads the receipt before terminating the group.
  await pause(10000);
}
