// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
// Uses the installed native extension host; no npm packages or source builds.
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { createHash } from "node:crypto";
import { fileURLToPath } from "node:url";
import { spawn, execFileSync } from "node:child_process";
import { setTimeout as sleep } from "node:timers/promises";
import {
  capabilities,
  readScenarios,
  readReceipt,
  type Project,
  type Receipt,
  type ProjectResult,
  type Row,
} from "./schema.cjs";

const hash = (file: string) =>
  createHash("sha256").update(fs.readFileSync(file)).digest("hex");
const writeJson = (file: string, value: unknown) =>
  fs.writeFileSync(file, JSON.stringify(value, null, 2), {
    flag: "wx",
    mode: 0o600,
  });

function errno(error: unknown): unknown {
  return error instanceof Error && "code" in error ? error.code : undefined;
}

function traceResult(lines: string[], method: string): unknown {
  const indexes = lines.flatMap((line, index) =>
    line.includes(`Received response '${method} - (`) ? [index] : [],
  );
  assert.equal(indexes.length, 1, `expected one ${method} response`);
  const first = indexes[0] + 1;
  assert.ok(lines[first]?.startsWith("Result: "), `missing ${method} result`);
  let last = first + 1;
  while (
    last < lines.length &&
    !/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d+ \[/.test(lines[last])
  )
    last++;
  return JSON.parse(
    [
      lines[first].slice("Result: ".length),
      ...lines.slice(first + 1, last),
    ].join("\n"),
  );
}

export function verifyRenameTrace(
  row: Row,
  lines: string[],
  source: string,
): void {
  let result: unknown;
  try {
    result = traceResult(lines, "textDocument/rename");
  } catch (error) {
    row.status = "blocked";
    row.detail = {
      textEdits: row.detail,
      error: `could not inspect resource operations: ${String(error)}`,
    };
    return;
  }
  try {
    assert.ok(typeof result === "object" && result !== null);
    const textEdits = row.detail;
    assert.ok(
      typeof textEdits === "object" &&
        textEdits !== null &&
        "documentVersion" in textEdits &&
        typeof textEdits.documentVersion === "number" &&
        Number.isInteger(textEdits.documentVersion),
      "rename receipt missing captured document version",
    );
    const sameUri = (uri: unknown) =>
      typeof uri === "string" && fileURLToPath(uri) === source;
    let representations = 0;
    if ("changes" in result && result.changes != null) {
      assert.ok(typeof result.changes === "object");
      assert.ok(
        Object.keys(result.changes).every(sameUri),
        "rename response changes another file",
      );
      representations++;
    }
    if ("documentChanges" in result && result.documentChanges != null) {
      assert.ok(Array.isArray(result.documentChanges));
      for (const change of result.documentChanges as unknown[]) {
        assert.ok(
          typeof change === "object" &&
            change !== null &&
            !("kind" in change) &&
            "textDocument" in change,
          "rename response contains resource operation",
        );
        const target = change.textDocument;
        assert.ok(
          typeof target === "object" &&
            target !== null &&
            "uri" in target &&
            sameUri(target.uri),
          "rename response changes another file",
        );
        if ("version" in target && target.version != null) {
          assert.equal(
            target.version,
            textEdits.documentVersion,
            "rename response has a different document version",
          );
        }
      }
      representations++;
    }
    assert.equal(
      representations,
      1,
      "rename response must use one text edit representation",
    );
    row.detail = {
      textEdits,
      resourceOperations: 0,
      verifiedFromTrace: true,
    };
  } catch (error) {
    row.status = "fail";
    row.detail = { textEdits: row.detail, error: String(error) };
  }
}

async function runProject(
  executable: string,
  extensionRoot: string,
  jarSha256: string,
  javaHome: string,
  sourceRoot: string,
  project: Project,
  parent: string,
): Promise<ProjectResult> {
  const dir = fs.mkdtempSync(path.join(parent, "p-"));
  const workspace = path.join(dir, "workspace");
  const profile = path.join(dir, "profile");
  const extensions = path.join(dir, "extensions");
  const home = path.join(dir, "java-home");
  const hostScript = path.join(dir, "host.cjs");
  fs.mkdirSync(workspace);
  fs.mkdirSync(extensions);
  fs.mkdirSync(home);
  fs.mkdirSync(path.join(profile, "User"), { recursive: true });
  // Only the explicitly named inert source file enters the workspace. Build
  // descriptors and user/editor project settings never enter it.
  const sourceFile = path.join(workspace, project.file);
  fs.copyFileSync(path.join(sourceRoot, project.id, project.file), sourceFile);
  const originalSourceHash = hash(sourceFile);
  fs.copyFileSync(path.join(__dirname, "host.cjs"), hostScript);
  fs.copyFileSync(
    path.join(__dirname, "schema.cjs"),
    path.join(dir, "schema.cjs"),
  );
  writeJson(path.join(dir, "plan.json"), {
    extensionRoot,
    jarSha256,
    workspace,
    project,
  });
  writeJson(path.join(profile, "User/settings.json"), {
    "workbench.startupEditor": "none",
    "files.autoSave": "off",
    "extensions.autoCheckUpdates": false,
    "extensions.autoUpdate": false,
    "telemetry.telemetryLevel": "off",
    "git.enabled": false,
    "update.mode": "none",
    "security.workspace.trust.enabled": false,
    "groovy.update.checkOnStartup": false,
    "groovy.trace.server": "verbose",
    "groovy.languageServer.javaHome": javaHome,
    "groovy.server.vmargs": [
      "-Xmx512m",
      "-XX:ActiveProcessorCount=2",
      "-Duser.home=" + home,
    ],
    "groovy.bsp.enabled": false,
    "groovy.jenkins.gdslExecution.enabled": false,
  });
  const args = [
    "--user-data-dir=" + profile,
    "--extensions-dir=" + extensions,
    "--extensionDevelopmentPath=" + extensionRoot,
    "--extensionTestsPath=" + hostScript,
    "--disable-extension=vscode.groovy",
    "--disable-telemetry",
    "--disable-updates",
    "--disable-sync",
    "--skip-welcome",
    "--skip-release-notes",
    "--log=trace",
    "--new-window",
    workspace,
  ];
  const child = spawn(executable, args, {
    detached: true,
    env: { ...process.env, TMPDIR: dir },
    stdio: ["ignore", "pipe", "pipe"],
  });
  let tail = "",
    spawnError: Error | undefined,
    closed = false;
  for (const stream of [child.stdout, child.stderr]) {
    stream.on("data", (bytes) => {
      tail = (tail + bytes.toString()).slice(-16000);
    });
  }
  child.once("error", (error) => {
    spawnError = error;
  });
  child.once("close", () => {
    closed = true;
  });
  const resultFile = path.join(dir, "result.json");
  const deadline = Date.now() + 120000;
  let error: string | undefined, receipt: Receipt | undefined;
  const appendError = (message: string) => {
    error = error ? `${error}; ${message}` : message;
  };
  let groupExited = false;
  const forcedCleanup: NodeJS.Signals[] = [];
  try {
    while (
      !fs.existsSync(resultFile) &&
      !spawnError &&
      !closed &&
      Date.now() < deadline
    )
      await sleep(100);
    if (fs.existsSync(resultFile)) {
      const candidate = readReceipt(resultFile);
      assert.ok(
        candidate.rows.every((row) => row.project === project.id),
        "receipt mixes project IDs",
      );
      assert.equal(
        new Set(candidate.rows.map((row) => row.capability)).size,
        candidate.rows.length,
        "receipt duplicates capabilities",
      );
      if (!candidate.error)
        assert.ok(
          candidate.metadata,
          "successful host receipt missing metadata",
        );
      if (candidate.metadata) {
        assert.equal(
          candidate.metadata.jarSha256,
          jarSha256,
          "receipt JAR hash mismatch",
        );
        assert.equal(
          candidate.metadata.sourceSha256,
          originalSourceHash,
          "receipt source hash mismatch",
        );
      }
      receipt = candidate;
      error = receipt.error;
      // The extension host should close itself after returning from run().
      const grace = Date.now() + 5000;
      while (!closed && Date.now() < grace) await sleep(100);
    } else {
      error = spawnError
        ? String(spawnError)
        : closed
          ? `editor exited before receipt (${child.exitCode ?? child.signalCode})`
          : "extension host receipt timed out";
    }
  } catch (cause) {
    appendError(`invalid extension host receipt: ${String(cause)}`);
  } finally {
    // Signal only the process group spawned by this runner, including the
    // extension host and any language-server child left after a timeout.
    const alive = () => {
      if (!child.pid) return false;
      try {
        process.kill(-child.pid, 0);
        return true;
      } catch (e) {
        if (errno(e) === "ESRCH") return false;
        if (errno(e) === "EPERM") return true;
        throw e;
      }
    };
    const waitGroup = async () => {
      const until = Date.now() + 3000;
      while (alive() && Date.now() < until) await sleep(50);
      return !alive();
    };
    try {
      if (!(await waitGroup())) {
        for (const signal of ["SIGTERM", "SIGKILL"] as const) {
          if (!alive()) break;
          try {
            if (child.pid) {
              process.kill(-child.pid, signal);
              forcedCleanup.push(signal);
            }
          } catch (cause) {
            if (errno(cause) !== "ESRCH" && errno(cause) !== "EPERM")
              throw cause;
          }
          if (await waitGroup()) break;
        }
      }
      groupExited = !alive();
    } catch (cause) {
      appendError(
        `could not verify owned process group exit: ${String(cause)}`,
      );
    }
    if (!groupExited) appendError("owned editor process group did not exit");
    if (forcedCleanup.length)
      appendError(`forced editor cleanup: ${forcedCleanup.join(", ")}`);
  }
  // A failed capability makes the test host return exit 1. A signal, missing
  // exit status or a different nonzero status is an editor lifecycle failure.
  const testFailed =
    receipt?.rows.some((row) => row.status !== "pass") || receipt?.error;
  const expectedExit =
    !child.signalCode &&
    (child.exitCode === 0 || (child.exitCode === 1 && !!testFailed));
  if (!expectedExit)
    appendError(
      `abnormal editor exit: ${child.exitCode ?? child.signalCode ?? "unknown"}`,
    );
  try {
    assert.equal(
      hash(sourceFile),
      originalSourceHash,
      "source file changed on disk",
    );
  } catch (cause) {
    appendError(String(cause));
  }
  const logRoot = path.join(profile, "logs");
  let traceLines: string[] = [];
  try {
    const trace = fs.existsSync(logRoot)
      ? fs
          .readdirSync(logRoot, { recursive: true, encoding: "utf8" })
          .find((name) => name.endsWith("Groovy Language Server Trace.log"))
      : undefined;
    if (trace)
      traceLines = fs
        .readFileSync(path.join(logRoot, trace), "utf8")
        .split("\n");
  } catch (cause) {
    appendError(`could not read extension trace: ${String(cause)}`);
  }
  const formattingTrace = traceLines.flatMap((line, index) => {
    if (line.includes("Received response 'textDocument/formatting"))
      return [line, traceLines[index + 1] ?? ""];
    if (line.includes("Sending request 'textDocument/formatting"))
      return [line];
    return [];
  });
  const rows = receipt?.rows || [];
  const rename = rows.find((row) => row.capability === "rename");
  if (rename?.status === "pass")
    verifyRenameTrace(rename, traceLines, sourceFile);
  const startupTrace = traceLines.filter(
    (line) =>
      line.includes("Sending request 'initialize - (") ||
      line.includes("Received response 'initialize - (") ||
      line.includes("Sending notification 'initialized'"),
  );
  const started =
    startupTrace.some((line) => line.includes("Sending request 'initialize")) &&
    startupTrace.some((line) =>
      line.includes("Received response 'initialize"),
    ) &&
    startupTrace.some((line) =>
      line.includes("Sending notification 'initialized'"),
    );
  if (receipt && !started)
    appendError("native LSP startup could not be verified");
  const shutdownTrace = traceLines.flatMap((line, index) => {
    if (line.includes("Received response 'shutdown - ("))
      return [line, traceLines[index + 1] ?? ""];
    if (
      line.includes("Sending request 'shutdown - (") ||
      line.includes("Sending notification 'exit'")
    )
      return [line];
    return [];
  });
  const graceful =
    groupExited &&
    !forcedCleanup.length &&
    expectedExit &&
    shutdownTrace.some((line) => line.includes("Sending request 'shutdown")) &&
    shutdownTrace.some((line) =>
      line.includes("Received response 'shutdown"),
    ) &&
    shutdownTrace.some(
      (line) => line === "No result returned." || line === "Result: null",
    ) &&
    shutdownTrace.some((line) => line.includes("Sending notification 'exit'"));
  if (receipt && !graceful)
    appendError("graceful server shutdown could not be verified");
  const lifecycle = {
    exitCode: child.exitCode,
    signalCode: child.signalCode,
    groupExited,
    forcedCleanup,
    startupTrace,
    started,
    shutdownTrace,
    graceful,
  };
  const formatting = rows.find((row) => row.capability === "formatting");
  if (formatting?.status === "pass") {
    const requests = formattingTrace.filter((line) =>
      line.includes("Sending request 'textDocument/formatting"),
    );
    const responses = formattingTrace.filter((line) =>
      line.includes("Received response 'textDocument/formatting"),
    );
    const successful = formattingTrace.filter((line) =>
      line.startsWith("Result:"),
    );
    if (
      requests.length !== 2 ||
      responses.length !== 2 ||
      successful.length !== 2
    ) {
      formatting.status = "blocked";
      formatting.detail = {
        result: formatting.detail,
        error:
          "two successful provider responses could not be verified from client trace",
      };
    }
  }
  for (const capability of capabilities) {
    if (!rows.some((row) => row.capability === capability))
      rows.push({
        project: project.id,
        capability,
        status: "blocked",
        detail: error || "extension host omitted capability",
      });
  }
  return {
    project: project.id,
    metadata: receipt?.metadata,
    error,
    launchTail: error ? tail : undefined,
    formattingTrace,
    lifecycle,
    rows,
  };
}

async function main() {
  const [
    executableArg,
    vsixArg,
    vsixSha256,
    jarSha256,
    javaHomeArg,
    scenarioFile,
    sourceRootArg,
    projectId,
  ] = process.argv.slice(2);
  assert.ok(
    executableArg &&
      vsixArg &&
      vsixSha256 &&
      jarSha256 &&
      javaHomeArg &&
      scenarioFile &&
      sourceRootArg,
    "usage: node run.cjs CODE_EXECUTABLE VSIX VSIX_SHA256 EMBEDDED_JAR_SHA256 JAVA_HOME SCENARIOS_JSON SOURCE_ROOT [PROJECT_ID]",
  );
  assert.ok(
    ["darwin", "linux"].includes(process.platform),
    "native POSIX client required",
  );
  const executable = fs.realpathSync(executableArg);
  const vsix = fs.realpathSync(vsixArg);
  const javaHome = fs.realpathSync(javaHomeArg);
  const sourceRoot = fs.realpathSync(sourceRootArg);
  assert.equal(hash(vsix), vsixSha256, "VSIX hash mismatch");
  const projects = readScenarios(scenarioFile).filter(
    (project) => !projectId || project.id === projectId,
  );
  assert.ok(projects.length, "no matching scenario");
  const ids = new Set<string>();
  for (const project of projects) {
    assert.match(project.id, /^[a-z0-9-]+$/);
    assert.ok(!ids.has(project.id), "duplicate project ID");
    ids.add(project.id);
    // Workspace trust is disabled only for an inert single source file.
    // Reject build descriptors, dotfiles and paths before creating scratch.
    assert.match(project.file, /^[a-zA-Z0-9_-][a-zA-Z0-9_.-]*\.groovy$/);
  }
  const parent = fs.mkdtempSync(
    path.join(
      process.platform === "darwin" ? "/private/tmp" : os.tmpdir(),
      "gvy-vsc-",
    ),
  );
  const results: ProjectResult[] = [];
  let retainedScratch: string | undefined;
  try {
    execFileSync("unzip", ["-q", vsix, "-d", parent], { timeout: 30000 });
    const extensionRoot = path.join(parent, "extension");
    const manifest: unknown = JSON.parse(
      fs.readFileSync(path.join(extensionRoot, "package.json"), "utf8"),
    );
    assert.ok(
      typeof manifest === "object" &&
        manifest !== null &&
        "publisher" in manifest &&
        "name" in manifest,
    );
    assert.equal(manifest.publisher, "albertocavalcante");
    assert.equal(manifest.name, "gvy");
    assert.equal(
      hash(path.join(extensionRoot, "server/gls.jar")),
      jarSha256,
      "embedded jar hash mismatch",
    );
    for (const project of projects) {
      const result = await runProject(
        executable,
        extensionRoot,
        jarSha256,
        javaHome,
        sourceRoot,
        project,
        parent,
      );
      results.push(result);
      if (result.lifecycle && !result.lifecycle.groupExited) {
        retainedScratch = parent;
        break;
      }
    }
  } finally {
    if (!retainedScratch) fs.rmSync(parent, { recursive: true, force: true });
  }
  for (const project of projects.filter(
    (project) => !results.some((result) => result.project === project.id),
  )) {
    results.push({
      project: project.id,
      rows: capabilities.map((capability) => ({
        project: project.id,
        capability,
        status: "blocked",
        detail: "previous isolated editor did not exit",
      })),
    });
  }
  const output = {
    client: "vscode",
    vsixSha256,
    jarSha256,
    retainedScratch,
    results,
    rows: results.flatMap((result) => result.rows),
  };
  process.stdout.write(JSON.stringify(output, null, 2) + "\n");
  if (
    output.rows.some((row) => row.status !== "pass") ||
    results.some((result) => result.error)
  )
    process.exitCode = 1;
}

if (require.main === module) {
  main().catch((error) => {
    console.error(error);
    process.exitCode = 1;
  });
}
