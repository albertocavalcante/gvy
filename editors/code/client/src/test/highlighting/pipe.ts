// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { spawn } from "node:child_process";
import { mkdtempSync, realpathSync, rmSync } from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { Readable, Writable } from "node:stream";
import { StringDecoder } from "node:string_decoder";
import { observe, type Frame } from "./frame";

export class ShutdownFailure extends Error {}

export async function usingProfile<T>(
  run: (dir: string) => Promise<T>,
): Promise<T> {
  const dir = mkdtempSync(join(realpathSync(tmpdir()), "gvy-render-"));
  let retain = false;
  try {
    return await run(dir);
  } catch (error) {
    if (error instanceof ShutdownFailure) {
      retain = true;
      throw new Error(
        "Unconfirmed editor shutdown, private profile retained at " + dir,
        { cause: error },
      );
    }
    throw error;
  } finally {
    if (!retain) rmSync(dir, { recursive: true, force: true });
  }
}

export function decodeMessages(
  accept: (value: unknown) => void,
  limit = 4 * 1024 * 1024,
) {
  const decoder = new StringDecoder("utf8");
  let pending = "";
  function add(text: string) {
    pending += text;
    for (;;) {
      const end = pending.indexOf("\0");
      if (end < 0) break;
      if (Buffer.byteLength(pending.slice(0, end)) > limit)
        throw new Error("pipe message too large");
      accept(JSON.parse(pending.slice(0, end)) as unknown);
      pending = pending.slice(end + 1);
    }
    if (Buffer.byteLength(pending) > limit)
      throw new Error("pipe message too large");
  }
  return {
    write: (chunk: Buffer) => add(decoder.write(chunk)),
    end: () => {
      add(decoder.end());
      if (pending) throw new Error("incomplete pipe message");
    },
  };
}

type Reply = {
  id?: number;
  result?: Record<string, unknown>;
  error?: { message?: string };
};
export async function withEditor<T>(
  executable: string,
  args: string[],
  run: (read: (uri: string) => Promise<Frame | null>) => Promise<T>,
  temporary?: string,
): Promise<T> {
  if (args.some((arg) => arg.startsWith("--remote-debugging-")))
    throw new Error("debugging argument already supplied");
  if (process.platform !== "darwin" && process.platform !== "linux")
    throw new Error("isolated process groups unavailable");
  const child = spawn(executable, ["--remote-debugging-pipe", ...args], {
    detached: true,
    env: temporary ? { ...process.env, TMPDIR: temporary } : process.env,
    stdio: ["ignore", "ignore", "ignore", "pipe", "pipe"],
  });
  const closed = new Promise<void>((resolve) =>
    child.once("close", () => resolve()),
  );
  const input = child.stdio[3] as Writable | null;
  const output = child.stdio[4] as Readable | null;

  let failure: Error | undefined;
  let next = 0;
  const pending = new Map<
    number,
    {
      resolve: (value: Record<string, unknown>) => void;
      reject: (error: Error) => void;
      timer: NodeJS.Timeout;
    }
  >();
  const fail = (error: Error) => {
    if (!failure) failure = error;
    for (const entry of pending.values()) {
      clearTimeout(entry.timer);
      entry.reject(failure);
    }
    pending.clear();
  };
  const decoder = decodeMessages((value) => {
    if (!value || typeof value !== "object")
      throw new Error("invalid pipe response");
    const reply = value as Reply;
    if (reply.id === undefined) return;
    const entry = pending.get(reply.id);
    if (!entry) throw new Error("unexpected pipe response");
    pending.delete(reply.id);
    clearTimeout(entry.timer);
    if (reply.error)
      entry.reject(
        new Error(`debug command failed: ${reply.error.message ?? "unknown"}`),
      );
    else if (!reply.result || typeof reply.result !== "object")
      entry.reject(new Error("invalid debug result"));
    else entry.resolve(reply.result);
  });
  output?.on("data", (chunk: Buffer) => {
    try {
      decoder.write(chunk);
    } catch (error) {
      fail(error instanceof Error ? error : new Error("invalid pipe"));
    }
  });
  output?.on("end", () => {
    try {
      decoder.end();
    } catch (error) {
      fail(error instanceof Error ? error : new Error("invalid pipe"));
    }
  });
  output?.on("error", fail);
  input?.on("error", fail);
  child.on("error", fail);
  child.on("exit", () => fail(new Error("editor exited")));
  const command = (
    method: string,
    params: object = {},
    sessionId?: string,
  ): Promise<Record<string, unknown>> => {
    if (failure) return Promise.reject(failure);
    if (!input || !output)
      return Promise.reject(new Error("missing debugging pipes"));
    const id = ++next;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        pending.delete(id);
        reject(new Error(`debug command timeout: ${method}`));
      }, 10000);
      pending.set(id, { resolve, reject, timer });
      input.write(
        JSON.stringify({
          id,
          method,
          params,
          ...(sessionId ? { sessionId } : {}),
        }) + "\0",
      );
    });
  };
  const stop = async () => {
    fail(new Error("editor closing"));
    const pid = child.pid;
    const alive = () => {
      if (!pid) return false;
      try {
        process.kill(-pid, 0);
        return true;
      } catch (error) {
        const code = (error as NodeJS.ErrnoException).code;
        if (code === "ESRCH") return false;
        // A group still visible during macOS teardown may temporarily deny
        // the zero signal. Only ESRCH establishes that the group is gone.
        if (code === "EPERM") return true;
        throw error;
      }
    };
    const signal = (value: NodeJS.Signals) => {
      if (!pid) return;
      try {
        process.kill(-pid, value);
      } catch (error) {
        if ((error as NodeJS.ErrnoException).code !== "ESRCH") throw error;
      }
    };
    const waitGroup = async (milliseconds: number) => {
      const until = performance.now() + milliseconds;
      while (alive() && performance.now() < until)
        await new Promise((resolve) => setTimeout(resolve, 25));
      return !alive();
    };
    if (child.exitCode === null && child.signalCode === null && pid)
      child.kill("SIGTERM");
    if (!(await waitGroup(350))) signal("SIGTERM");
    if (!(await waitGroup(2000))) {
      signal("SIGKILL");
      if (!(await waitGroup(2000)))
        throw new Error("owned process group did not exit");
    }
    await Promise.race([
      closed,
      new Promise<never>((_, reject) =>
        setTimeout(
          () => reject(new Error("editor close timeout")),
          2000,
        ).unref(),
      ),
    ]);
  };
  const cleanup = async (primary?: unknown) => {
    try {
      await stop();
    } catch (error) {
      throw new ShutdownFailure("editor cleanup failed", {
        cause:
          primary === undefined
            ? error
            : new AggregateError(
                [primary, error],
                "capture and shutdown failed",
                { cause: error },
              ),
      });
    }
  };
  let value: T;
  try {
    let pages: { targetId?: string }[] = [];
    const deadline = performance.now() + 30000;
    do {
      const targets = await command("Target.getTargets");
      if (!Array.isArray(targets.targetInfos))
        throw new Error("missing targets");
      pages = targets.targetInfos.filter(
        (t: { type?: string; url?: string }) =>
          t.type === "page" && t.url?.includes("workbench.html"),
      );
      if (pages.length > 1) throw new Error("multiple workbench targets");
      if (!pages.length)
        await new Promise((resolve) => setTimeout(resolve, 100));
    } while (!pages.length && performance.now() < deadline);
    if (pages.length !== 1 || typeof pages[0].targetId !== "string")
      throw new Error("expected one workbench target");
    const attached = await command("Target.attachToTarget", {
      targetId: pages[0].targetId,
      flatten: true,
    });
    if (typeof attached.sessionId !== "string")
      throw new Error("missing session");
    const session = attached.sessionId;
    const read = async (uri: string): Promise<Frame | null> => {
      const expression = `new Promise(resolve => requestAnimationFrame(() => resolve((${observe.toString()})(${JSON.stringify(uri)}))))`;
      const response = await command(
        "Runtime.evaluate",
        { expression, returnByValue: true, awaitPromise: true },
        session,
      );
      if (
        response.exceptionDetails ||
        !response.result ||
        typeof response.result !== "object"
      )
        throw new Error("renderer evaluation failed");
      const result = response.result as { value?: Frame | null };
      if (
        result.value !== null &&
        (typeof result.value !== "object" || !result.value)
      )
        throw new Error("invalid frame response");
      return result.value;
    };
    value = await run(read);
    if (failure) throw failure;
  } catch (primary) {
    await cleanup(primary);
    throw primary;
  }
  await cleanup();
  return value;
}
