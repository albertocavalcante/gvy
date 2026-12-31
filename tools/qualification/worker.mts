// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { spawn } from "node:child_process";
import { writeFile } from "node:fs/promises";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { isDeepStrictEqual } from "node:util";
import {
  FrameParser,
  RpcPeer,
  type JsonRpcMessage,
} from "../logging/lsp-protocol.mts";
import type { LspScenario, QualificationManifest } from "./core.mts";
import type { FixtureOriginName } from "./fixtures.mts";
import { command, readJson, writeJson, MAX_LOG_BYTES } from "./io.mts";
import { readProcessIdentity } from "./processes.mts";

interface FixtureAccess {
  origins: Record<FixtureOriginName, string>;
  authorization: string;
}

interface LspObservation {
  method: string;
  serverInfo?: unknown;
  pointer?: string;
  passed?: boolean;
}

interface ScenarioResult {
  id: string;
  kind: "command" | "lsp";
  passed: boolean;
  observations?: LspObservation[];
  exitCode?: number | null;
  semanticQualification?: string;
  error?: string;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function selected(value: unknown, pointer: string): unknown {
  if (pointer === "") return value;
  if (!pointer.startsWith("/")) throw new Error("Expected JSON pointer");
  return pointer
    .slice(1)
    .split("/")
    .reduce<unknown>((current, key) => {
      const segment = key.replaceAll("~1", "/").replaceAll("~0", "~");
      if (Array.isArray(current)) return current[Number(segment)];
      if (isRecord(current)) return current[segment];
      return undefined;
    }, value);
}

async function lspScenario(
  scenario: LspScenario,
  manifest: QualificationManifest,
  directory: string,
  env: NodeJS.ProcessEnv,
): Promise<LspObservation[]> {
  const child = spawn(
    join(manifest.javaHome, "bin/java"),
    ["-Xmx512m", "-jar", manifest.artifacts.serverJar.path],
    { cwd: scenario.cwd, env, stdio: ["pipe", "pipe", "pipe"] },
  );
  const exited = new Promise<{
    code: number | null;
    signal: NodeJS.Signals | null;
  }>((resolve) =>
    child.once("exit", (code, signal) => resolve({ code, signal })),
  );
  const notifications: JsonRpcMessage[] = [];
  let notificationBytes = 0;
  const waiters = new Set<() => void>();
  let failure: Error | undefined;
  const stderr: Buffer[] = [];
  let stderrBytes = 0;
  const fatal = (error: unknown): void => {
    const err = error instanceof Error ? error : new Error(String(error));
    failure ??= err;
    peer.close(err);
    child.kill("SIGKILL");
  };
  const peer = new RpcPeer(child.stdin, {
    deadlineMs: 10000,
    configuration: scenario.configuration ?? {},
    onFatal: fatal,
    onNotification: (notification) => {
      notificationBytes += Buffer.byteLength(JSON.stringify(notification));
      if (notificationBytes > 1024 * 1024 || notifications.length >= 1000) {
        fatal(new Error("LSP notification history limit exceeded"));
        return;
      }
      notifications.push(notification);
      for (const waiter of waiters) waiter();
    },
  });
  const parser = new FrameParser((message) => peer.receive(message));
  child.stdout.on("data", (chunk: Buffer) => {
    try {
      parser.write(chunk);
    } catch (error) {
      fatal(error);
    }
  });
  child.stderr.on("data", (chunk: Buffer) => {
    stderrBytes += chunk.length;
    if (stderrBytes > MAX_LOG_BYTES)
      fatal(new Error("LSP stderr limit exceeded"));
    else stderr.push(chunk);
  });
  child.once("error", fatal);
  child.once("exit", () => peer.close(new Error("LSP process exited")));
  const observations: LspObservation[] = [];
  try {
    const rootUri = pathToFileURL(scenario.cwd).href;
    const initialized = await peer.request("initialize", {
      processId: process.pid,
      rootUri,
      workspaceFolders: [{ uri: rootUri, name: "qualification" }],
      capabilities: {},
      initializationOptions: scenario.initializationOptions,
    });
    if (!isRecord(initialized) || !isRecord(initialized.capabilities))
      throw new Error("Real candidate returned no initialize capabilities");
    if (
      Buffer.byteLength(JSON.stringify(initialized.serverInfo ?? null)) > 8192
    )
      throw new Error("LSP serverInfo limit exceeded");
    observations.push({
      method: "initialize",
      serverInfo: initialized.serverInfo ?? null,
    });
    peer.notify("initialized", {});
    for (const step of scenario.steps) {
      if (step.kind === "notify") {
        peer.notify(step.method, step.params);
        continue;
      }
      const pointer = step.pointer ?? "";
      let observed: unknown;
      if (step.kind === "request")
        observed = await peer.request(step.method, step.params);
      else
        observed = await new Promise<unknown>((resolve, reject) => {
          const timer = setTimeout(() => {
            waiters.delete(check);
            reject(new Error(`Notification timed out: ${step.method}`));
          }, 10000);
          const check = (): void => {
            const found = notifications.find(
              (message) =>
                message.method === step.method &&
                isDeepStrictEqual(
                  selected(message.params, pointer),
                  step.equals,
                ),
            );
            if (found) {
              clearTimeout(timer);
              waiters.delete(check);
              resolve(found.params);
            }
          };
          waiters.add(check);
          check();
        });
      if (!isDeepStrictEqual(selected(observed, pointer), step.equals))
        throw new Error(`LSP assertion failed: ${step.method} ${pointer}`);
      observations.push({
        method: step.method,
        pointer,
        passed: true,
      });
    }
    await peer.request("shutdown", null);
    peer.notify("exit");
    const timeout = setTimeout(
      () => fatal(new Error("LSP did not exit after shutdown")),
      5000,
    );
    const outcome = await exited;
    clearTimeout(timeout);
    if (failure) throw failure;
    if (outcome.code !== 0)
      throw new Error(`LSP exit was ${JSON.stringify(outcome)}`);
    return observations;
  } finally {
    peer.close();
    child.kill("SIGKILL");
    await writeFile(
      join(directory, `${scenario.id}.stderr`),
      Buffer.concat(stderr),
      { mode: 0o600 },
    );
  }
}

const [manifestPath, directory, fixturesPath] = process.argv.slice(2);
const manifest = await readJson<QualificationManifest>(manifestPath);
const fixtures = await readJson<FixtureAccess>(fixturesPath);
const scenarios: ScenarioResult[] = [];
const worker = await readProcessIdentity(process.pid);
const env: NodeJS.ProcessEnv = {
  ...process.env,
  JAVA_HOME: manifest.javaHome,
  GVY_QUALIFICATION_SERVER_JAR: manifest.artifacts.serverJar.path,
  GVY_QUALIFICATION_VSIX: manifest.artifacts.extensionVsix.path,
  GVY_QUALIFICATION_GRADLE: manifest.gradle.installation,
  GVY_QUALIFICATION_HTTP_ALLOWED: fixtures.origins.allowed,
  GVY_QUALIFICATION_HTTP_SECOND: fixtures.origins.second,
  GVY_QUALIFICATION_HTTP_DENIED: fixtures.origins.denied,
  GVY_QUALIFICATION_HTTP_AUTHORIZATION: fixtures.authorization,
};
try {
  for (const scenario of manifest.scenarios) {
    const result: ScenarioResult = {
      id: scenario.id,
      kind: scenario.kind,
      passed: false,
    };
    scenarios.push(result);
    try {
      if (scenario.kind === "lsp")
        result.observations = await lspScenario(
          scenario,
          manifest,
          directory,
          env,
        );
      else {
        const outcome = await command(scenario.argv, {
          cwd: scenario.cwd,
          env,
          timeoutMs: manifest.deadlineSeconds * 1000,
        });
        await writeFile(
          join(directory, `${scenario.id}.stdout`),
          outcome.stdout,
          { mode: 0o600 },
        );
        await writeFile(
          join(directory, `${scenario.id}.stderr`),
          outcome.stderr,
          { mode: 0o600 },
        );
        result.exitCode = outcome.code;
        if (outcome.code !== 0)
          throw new Error(
            `Command exited ${outcome.code}, signal ${outcome.signal}`,
          );
        result.semanticQualification =
          "Requires separately reviewed real-candidate command assertions";
      }
      result.passed = true;
    } catch (error) {
      result.error = error instanceof Error ? error.message : String(error);
      break;
    }
  }
} finally {
  await writeJson(join(directory, "worker-result.json"), { worker, scenarios });
}
// Daemons are killed when the owning PID namespace exits, including setsid descendants.
process.exit(scenarios.every((scenario) => scenario.passed) ? 0 : 1);
