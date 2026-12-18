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
  BeforeProbe,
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
import { showLive } from "./paintHost";
import { EditVisits, openEdit } from "./reopenHost";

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
    route === "reopen"
      ? await openEdit()
      : route === "untitled"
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
  // Check discovery before a later Groovy open can mask a missed project (#2796).
  const fact = verifyActivation(route, {
    route,
    scheme: doc.uri.scheme,
    language: doc.languageId,
    project,
    initial: monitor.attempts.length,
  });
  if (fact.initial) verifyLaunch(monitor.attempts, jar);
  return { activation: fact, triggerDocument: doc };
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
      (g: { language: string; scopeName: string }) =>
        g.language === "groovy" ||
        (plan.theme && g.scopeName === "source.groovy"),
    ),
  );
  if (grammars.length !== 1 || grammars[0].id !== extension.id)
    throw Error("Ambiguous grammar");
  const jar = verifyPackage(plan.root, plan.hash);
  const before = plan.route === "reopen" ? new BeforeProbe() : undefined;
  const monitor = observeLaunches(before);
  let legend: Legend | undefined;
  const clock = performance.now();
  let visits: EditVisits | undefined;
  try {
    const { activation, triggerDocument } = await trigger(
      plan,
      extension,
      monitor,
      jar,
    );
    const edit = plan.fixtures[0];
    if (plan.route === "reopen") {
      if (edit.id !== "Edit") throw Error("Missing initial Edit fixture");
      visits = new EditVisits(triggerDocument, edit.source, clock);
    }
    const observations = [];
    const documents = new Map<string, vscode.TextDocument>();
    const measure = async (
      { id, source, sourceSha256 }: LivePlan["fixtures"][number],
      generation = 1,
      deferred = false,
    ) => {
      const uri = vscode.Uri.file(join(__dirname, id + ".groovy"));
      const session = id === "Edit" ? visits : undefined;
      const doc = session
        ? session.check(generation)
        : await vscode.workspace.openTextDocument(uri);
      const version = doc.version;
      const verify = () => {
        session?.check(generation);
        const config = vscode.workspace.getConfiguration("groovy", doc);
        if (
          doc.isClosed ||
          doc.isDirty ||
          doc.version !== version ||
          (generation === 1 && version !== 1) ||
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
            (plan.theme ?? "Dark+")
        )
          throw Error("Unexpected editor settings");
      };
      verify();
      if (deferred) await waitForDeferredProvider(uri);
      // Wait for an answer during this visible visit before asking for our own.
      // A fixed timer can let a late automatic answer race the first probe.
      const beforeProbe =
        session && before
          ? { ...(await before.wait()), elapsed: performance.now() - clock }
          : undefined;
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
        ).catch((error: unknown) => {
          const message =
            error instanceof Error ? error.message : "unknown failure";
          throw Error(
            `${id} generation ${generation} probe ${i + 1}: ${message}`,
          );
        });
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
      if (plan.theme) documents.set(id, doc);
      return {
        id,
        sourceSha256,
        version: doc.version,
        beforeProbe,
        elapsed,
        responseIds,
        ...sample,
        repeat: probes[2],
      };
    };
    for (const fixture of plan.fixtures) {
      const deferred = activation.initial === 0 && fixture === edit;
      if (deferred) await quietBeforeEdit(() => monitor.attempts.length, pause);
      observations.push(await measure(fixture, 1, deferred));
    }
    if (plan.theme) await showLive(plan.fixtures, plan.theme, documents);
    const reopened = [];
    if (visits && before) {
      for (const generation of [2, 3] as const) {
        const events = await visits.next(generation, () => {
          const stdout = monitor.attempts[0].process?.stdout;
          if (!stdout?.readableFlowing)
            throw Error("Missing active server stream");
          before.listen(stdout);
        });
        const source = generation === 2 ? "\n" + edit.source : edit.source;
        const row = await measure(
          { id: edit.id, source, sourceSha256: digest(source) },
          generation,
        );
        reopened.push({ ...row, ...events });
      }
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
      reopened: visits ? reopened : undefined,
    };
  } finally {
    monitor.dispose();
    before?.dispose();
    visits?.dispose();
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
