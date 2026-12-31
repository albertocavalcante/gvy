// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { createHash } from "node:crypto";
import {
  access,
  open,
  readFile,
  rename,
  readdir,
  readlink,
  realpath,
  unlink,
} from "node:fs/promises";
import { constants } from "node:fs";
import { join, delimiter } from "node:path";
import { spawn, type ChildProcessByStdio } from "node:child_process";
import type { Readable } from "node:stream";

export const MAX_LOG_BYTES = 16 * 1024 * 1024;
const MAX_JSON_BYTES = 1024 * 1024;

export interface FileIdentity {
  path: string;
  bytes: number;
  sha256: string;
}

export interface AbsentConfigEntry {
  path: string;
  absent: true;
}

export type ConfigurationSnapshotEntry = FileIdentity | AbsentConfigEntry;

export interface CommandOptions {
  cwd?: string;
  env?: NodeJS.ProcessEnv;
  timeoutMs?: number;
  maxBytes?: number;
  onSpawn?: (child: ChildProcessByStdio<null, Readable, Readable>) => void;
}

export interface CommandResult {
  code: number | null;
  signal: NodeJS.Signals | null;
  stdout: string;
  stderr: string;
}

export function isErrnoException(error: unknown): error is NodeJS.ErrnoException {
  return error instanceof Error && "code" in error;
}

export const delay = (ms: number): Promise<void> =>
  new Promise((resolve) => setTimeout(resolve, ms));

/** Check and consume one descriptor. Nonblocking open rejects FIFOs without waiting for a writer. */
async function* regularFileChunks(
  path: string,
  maxBytes: number,
): AsyncGenerator<Buffer> {
  const file = await open(
    path,
    constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK,
  );
  try {
    const metadata = await file.stat();
    if (!metadata.isFile() || metadata.size > maxBytes)
      throw new Error(`Invalid/oversized regular file: ${path}`);
    let bytes = 0;
    while (true) {
      const buffer = Buffer.alloc(Math.min(64 * 1024, maxBytes - bytes + 1));
      const { bytesRead } = await file.read(buffer, 0, buffer.length, null);
      if (bytesRead === 0) break;
      bytes += bytesRead;
      if (bytes > maxBytes)
        throw new Error(`File grew beyond byte limit: ${path}`);
      yield buffer.subarray(0, bytesRead);
    }
    const after = await file.stat();
    if (
      bytes !== metadata.size ||
      after.size !== metadata.size ||
      after.mtimeMs !== metadata.mtimeMs
    )
      throw new Error(`File changed while reading: ${path}`);
  } finally {
    await file.close();
  }
}

export async function readJson<T = unknown>(path: string): Promise<T> {
  const chunks: Buffer[] = [];
  for await (const chunk of regularFileChunks(path, MAX_JSON_BYTES))
    chunks.push(chunk);
  return JSON.parse(
    new TextDecoder("utf-8", { fatal: true }).decode(Buffer.concat(chunks)),
  ) as T;
}

export async function writeJson(path: string, value: unknown): Promise<void> {
  const bytes = Buffer.from(`${JSON.stringify(value, null, 2)}\n`);
  if (bytes.length > MAX_JSON_BYTES)
    throw new Error(`JSON output exceeds byte limit: ${path}`);
  const pending = `${path}.pending`;
  const file = await open(pending, "wx", 0o600);
  try {
    await file.writeFile(bytes);
    await file.close();
    await rename(pending, path);
  } catch (error) {
    await file.close();
    await unlink(pending);
    throw error;
  }
}

export async function fileIdentity(
  path: string,
  maxBytes = 1024 ** 3,
): Promise<FileIdentity> {
  if (!Number.isSafeInteger(maxBytes) || maxBytes < 0 || maxBytes > 1024 ** 3)
    throw new Error("Invalid artifact byte limit");
  const canonical = await realpath(path);
  const hash = createHash("sha256");
  let bytes = 0;
  for await (const chunk of regularFileChunks(canonical, maxBytes)) {
    bytes += chunk.length;
    hash.update(chunk);
  }
  return { path: canonical, bytes, sha256: hash.digest("hex") };
}

/** Fingerprints only: never copy user repository credentials or init-script contents into receipts. */
export async function configurationSnapshot(
  gradleHome: string,
  mavenHome: string,
): Promise<ConfigurationSnapshotEntry[]> {
  const files = [
    join(gradleHome, "gradle.properties"),
    join(gradleHome, "init.gradle"),
    join(gradleHome, "init.gradle.kts"),
    join(mavenHome, "settings.xml"),
    join(mavenHome, "settings-security.xml"),
  ];
  try {
    const scripts = (await readdir(join(gradleHome, "init.d"))).filter((name) =>
      /\.gradle(?:\.kts)?$/.test(name),
    );
    if (scripts.length > 128)
      throw new Error("Init script inventory limit exceeded");
    files.push(...scripts.map((name) => join(gradleHome, "init.d", name)));
  } catch (error) {
    if (!isErrnoException(error) || error.code !== "ENOENT") throw error;
  }
  const result: ConfigurationSnapshotEntry[] = [];
  for (const path of files.sort()) {
    try {
      result.push(await fileIdentity(path, MAX_JSON_BYTES));
    } catch (error) {
      if (isErrnoException(error) && error.code === "ENOENT")
        result.push({ path, absent: true });
      else throw error;
    }
  }
  return result;
}

export async function executable(name: string): Promise<string> {
  for (const directory of (process.env.PATH ?? "").split(delimiter)) {
    if (!directory.startsWith("/")) continue;
    const path = join(directory, name);
    try {
      await access(path, constants.X_OK);
      return await realpath(path);
    } catch {
      /* next PATH directory */
    }
  }
  throw new Error(`Required preinstalled tool unavailable: ${name}`);
}

/** Bounded direct argv execution; never invokes a shell. Logs remain private to the receipt folder. */
export function command(
  argv: readonly string[],
  {
    cwd,
    env = process.env,
    timeoutMs = 10000,
    maxBytes = MAX_LOG_BYTES,
    onSpawn,
  }: CommandOptions = {},
): Promise<CommandResult> {
  return new Promise((resolve, reject) => {
    const child = spawn(argv[0], argv.slice(1), {
      cwd,
      env,
      stdio: ["ignore", "pipe", "pipe"],
    });
    onSpawn?.(child);
    let bytes = 0;
    let failure: Error | undefined;
    const stdout: Buffer[] = [];
    const stderr: Buffer[] = [];
    const stop = (error: Error): void => {
      failure ??= error;
      child.kill("SIGKILL");
      child.stdout.destroy();
      child.stderr.destroy();
    };
    const timer = setTimeout(
      () => stop(new Error(`Command deadline exceeded: ${argv[0]}`)),
      timeoutMs,
    );
    const streams: Array<[Readable, Buffer[]]> = [
      [child.stdout, stdout],
      [child.stderr, stderr],
    ];
    for (const [stream, buffers] of streams) {
      stream.on("data", (chunk: Buffer) => {
        bytes += chunk.length;
        if (bytes > maxBytes)
          stop(new Error(`Command output exceeds limit: ${argv[0]}`));
        else buffers.push(chunk);
      });
    }
    child.once("error", (error) => {
      failure ??= error;
    });
    child.once("close", (code, signal) => {
      clearTimeout(timer);
      if (failure) reject(failure);
      else
        resolve({
          code,
          signal,
          stdout: Buffer.concat(stdout).toString(),
          stderr: Buffer.concat(stderr).toString(),
        });
    });
  });
}

export async function processesInNamespace(
  namespace: string,
): Promise<number[]> {
  const found: number[] = [];
  for (const entry of await readdir("/proc")) {
    if (!/^\d+$/.test(entry)) continue;
    try {
      if ((await readlink(`/proc/${entry}/ns/pid`)) === namespace)
        found.push(Number(entry));
    } catch (error) {
      if (
        !isErrnoException(error) ||
        !["ENOENT", "ESRCH", "EACCES", "EPERM"].includes(error.code ?? "")
      )
        throw error;
    }
  }
  return found;
}

/** Never stop a foreign daemon or substitute an isolated Gradle home. */
export async function requireNoGradleDaemons(version: string): Promise<void> {
  const found: number[] = [];
  for (const entry of await readdir("/proc")) {
    if (!/^\d+$/.test(entry)) continue;
    try {
      const args = (await readFile(`/proc/${entry}/cmdline`, "utf8")).split(
        "\0",
      );
      const marker = args.indexOf(
        "org.gradle.launcher.daemon.bootstrap.GradleDaemon",
      );
      if (marker >= 0 && args[marker + 1] === version)
        found.push(Number(entry));
    } catch (error) {
      if (
        !isErrnoException(error) ||
        !["ENOENT", "ESRCH"].includes(error.code ?? "")
      )
        throw error;
    }
  }
  if (found.length)
    throw new Error(
      `Foreign Gradle ${version} daemons must exit before qualification: ${found.join(", ")}`,
    );
}
