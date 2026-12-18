// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
/** Test-only observations from an isolated extension host. No product hooks. */
import { channel } from "node:diagnostics_channel";
import type { Readable } from "node:stream";
import { setTimeout as pause } from "node:timers/promises";
import { ChildProcess } from "node:child_process";
import { EventEmitter, errorMonitor } from "node:events";
import { createHash } from "node:crypto";
import { readFileSync, realpathSync } from "node:fs";
import { basename, join } from "node:path";
import { isDeepStrictEqual } from "node:util";
import { decode, decodeFrames } from "./replay";

type Attempt = {
  args: string[];
  state: "pending" | "running" | "failed" | "exited";
  pid?: number;
  process?: ChildProcess;
};

export function observeLaunches(first?: BeforeProbe) {
  const attempts: Attempt[] = [];
  let disposed = false;
  // Count attempts before the OS accepts or rejects the launch. Version checks
  // without -jar and other host tools are not language-server starts.
  const starts = channel("tracing:child_process.spawn:start");
  const watch = (event: unknown) => {
    if (
      !event ||
      typeof event !== "object" ||
      !("process" in event) ||
      !(event.process instanceof ChildProcess)
    )
      return;
    const child = event.process;
    if (!child.spawnargs.includes("-jar")) return;
    const attempt: Attempt = {
      process: child,
      args: [...child.spawnargs],
      state: "pending",
    };
    attempts.push(attempt);
    child.once("spawn", () => {
      attempt.pid = child.pid;
      attempt.state = "running";
      if (!disposed && child.stdout && attempts[0] === attempt)
        first?.listen(child.stdout);
    });
    const events: EventEmitter = child;
    events.once(errorMonitor, () => {
      attempt.state = "failed";
    });
    child.once("exit", () => {
      attempt.state = "exited";
    });
  };
  starts.subscribe(watch);
  return {
    attempts,
    dispose: () => {
      disposed = true;
      starts.unsubscribe(watch);
    },
  };
}

export function verifyLaunch(attempts: Attempt[], jar: string): number {
  if (attempts.length !== 1)
    throw Error("Expected one server attempt, saw " + attempts.length);
  const { pid, state, args } = attempts[0];
  const index = args.indexOf("-jar");
  if (
    state !== "running" ||
    !pid ||
    !Number.isSafeInteger(pid) ||
    pid < 1 ||
    !/^java(\.exe)?$/i.test(basename(args[0])) ||
    index < 2 ||
    index !== args.lastIndexOf("-jar") ||
    args[index + 1] !== jar ||
    !isDeepStrictEqual(
      args.slice(1, index).filter((v) => v.startsWith("-Xmx")),
      ["-Xmx512m"],
    )
  )
    throw Error("Unexpected packaged server launch");
  return pid;
}

export function verifyArchive(bytes: Buffer, expected: string) {
  if (
    !/^[0-9a-f]{64}$/.test(expected) ||
    createHash("sha256").update(bytes).digest("hex") !== expected
  )
    throw Error("VSIX digest mismatch");
}

export function responseWitness(bytes: Buffer, data: number[]) {
  const matches = decodeFrames(bytes).filter((frame) => {
    if (
      frame.jsonrpc !== "2.0" ||
      frame.method !== undefined ||
      frame.error !== undefined ||
      typeof frame.id !== "number" ||
      !Number.isSafeInteger(frame.id) ||
      frame.id < 0
    )
      return false;
    const result = frame.result;
    return (
      result &&
      typeof result === "object" &&
      "data" in result &&
      isDeepStrictEqual(result.data, data)
    );
  });
  if (matches.length !== 1 || typeof matches[0].id !== "number")
    throw Error(`${matches.length} matching server responses, expected one`);
  return matches[0].id;
}

/** Watch an editor-initiated answer without taking over the language client's stream. */
export class BeforeProbe {
  private chunks: Buffer[] = [];
  private size = 0;
  private stream?: Readable;
  private readonly record = (chunk: Buffer | string) => {
    this.size += Buffer.byteLength(chunk);
    if (this.size <= 1024 * 1024) this.chunks.push(Buffer.from(chunk));
  };
  private readonly attach = () => {
    if (this.stream?.readableFlowing) this.stream.on("data", this.record);
  };

  listen(stream: Readable) {
    if (this.stream) throw Error("Overlapping pre-probe windows");
    this.stream = stream;
    if (stream.readableFlowing) this.attach();
    else stream.once("resume", this.attach);
  }

  async wait(timeout = 15000) {
    const deadline = performance.now() + timeout;
    try {
      let checked = 0;
      while (performance.now() < deadline) {
        if (this.size > 1024 * 1024) throw Error("oversized pre-probe window");
        if (checked !== this.size) {
          checked = this.size;
          const bytes = Buffer.concat(this.chunks);
          let frames;
          try {
            frames = decodeFrames(bytes);
          } catch (error) {
            // The next chunk may finish a split header or payload. Never
            // consume just a complete prefix or discard malformed bytes.
            if (
              !(error instanceof Error) ||
              !["Invalid header", "Incomplete frame"].includes(error.message)
            )
              throw error;
          }
          let answer;
          for (const frame of frames ?? []) {
            const result = frame.result;
            if (
              result &&
              typeof result === "object" &&
              "data" in result &&
              Array.isArray(result.data)
            ) {
              const data = numbers(result.data);
              if (answer) throw Error("Multiple pre-probe token answers");
              answer = { id: responseWitness(bytes, data), data };
            }
          }
          if (answer) return answer;
        }
        await pause(25);
      }
      throw Error("Timed out waiting for a pre-probe token answer");
    } finally {
      this.dispose();
    }
  }

  dispose() {
    this.stream?.off("resume", this.attach);
    this.stream?.off("data", this.record);
    this.stream = undefined;
    this.size = 0;
    this.chunks = [];
  }
}

// Observe an already-flowing stream only during a public API request. Never
// start reading before the client or modify the process or its input stream.
export async function probe(
  attempt: Attempt,
  request: () => PromiseLike<{ data: Uint32Array } | undefined>,
) {
  const stdout = attempt.process?.stdout;
  if (!stdout || !stdout.readableFlowing)
    throw Error("Expected an active server stream");
  const chunks: Buffer[] = [];
  let size = 0;
  const record = (chunk: Buffer | string) => {
    size += Buffer.byteLength(chunk);
    if (size <= 1024 * 1024) chunks.push(Buffer.from(chunk));
  };
  stdout.on("data", record);
  try {
    const result = await request();
    if (!result || size > 1024 * 1024)
      throw Error("Missing or oversized server probe");
    const data = Array.from(result.data);
    return { data, id: responseWitness(Buffer.concat(chunks), data) };
  } finally {
    stdout.off("data", record);
  }
}

export function verifyPackage(root: string, expected: string) {
  const jar = join(root, "server/gls.jar");
  if (
    !/^[0-9a-f]{64}$/.test(expected) ||
    realpathSync(jar) !== join(realpathSync(root), "server/gls.jar") ||
    createHash("sha256").update(readFileSync(jar)).digest("hex") !== expected
  )
    throw Error("Unexpected bundled server");
  return jar;
}

export type Legend = { tokenTypes: string[]; tokenModifiers: string[] };
export function assess(source: string, legend: Legend, probes: number[][]) {
  const { tokenTypes, tokenModifiers } = legend;
  for (const values of [tokenTypes, tokenModifiers]) {
    if (
      !Array.isArray(values) ||
      values.some((v) => typeof v !== "string" || !v) ||
      new Set(values).size !== values.length
    )
      throw Error("Invalid provider legend");
  }
  if (probes.length !== 3) throw Error("Expected three semantic answers");
  const [first, settled, repeat] = probes.map((data) => {
    if (!data.length) throw Error("Empty semantic answer");
    return decode(data, source, tokenTypes, tokenModifiers).data;
  });
  if (!isDeepStrictEqual(settled, repeat))
    throw Error("Unstable semantic answers");
  return { first, settled, changed: !isDeepStrictEqual(first, settled) };
}
function object(value: unknown): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value))
    throw Error("Expected a receipt object");
  return value as Record<string, unknown>;
}
function list(value: unknown): unknown[] {
  if (!Array.isArray(value)) throw Error("Expected an array");
  return value;
}
function names(value: unknown) {
  return list(value).map((v) => {
    if (typeof v !== "string") throw Error("Invalid name");
    return v;
  });
}
function numbers(value: unknown) {
  return list(value).map((v) => {
    if (typeof v !== "number" || !Number.isFinite(v) || v < 0)
      throw Error("Invalid number");
    return v;
  });
}
/** Revalidate the host output against the controller's independent fixture order. */
export function verifyReceipt(
  value: unknown,
  fixtures: readonly { id: string; source: string; sourceSha256: string }[],
  version: string,
  expectReopen = false,
) {
  const result = object(value);
  const { label, starts } = result;
  const rows = list(result.observations);
  if (
    label !== "packaged-groovy" ||
    result.version !== version ||
    starts !== 1 ||
    !fixtures.length ||
    rows.length !== fixtures.length
  )
    throw Error("Incomplete packaged receipt");
  const roles = object(result.legend);
  const legend = {
    tokenTypes: names(roles.tokenTypes),
    tokenModifiers: names(roles.tokenModifiers),
  };
  let last = -1;
  const observed = new Set<number>();
  const observation = (
    row: Record<string, unknown>,
    fixture: (typeof fixtures)[number],
  ) => {
    const { id, source, sourceSha256 } = fixture;
    if (
      row.id !== id ||
      row.sourceSha256 !== sourceSha256 ||
      typeof row.version !== "number" ||
      !Number.isSafeInteger(row.version) ||
      row.version < 1
    )
      throw Error("Wrong document");
    let beforeProbe;
    if (expectReopen && id === "Edit") {
      const before = object(row.beforeProbe);
      const [response, time] = numbers([before.id, before.elapsed]);
      const data = numbers(before.data);
      if (
        !Number.isSafeInteger(response) ||
        observed.has(response) ||
        time <= last ||
        !data.length
      )
        throw Error("Invalid pre-probe answer");
      decode(data, source, legend.tokenTypes, legend.tokenModifiers);
      observed.add(response);
      last = time;
      beforeProbe = { id: response, data, elapsed: time };
    } else if (row.beforeProbe !== undefined)
      throw Error("Unexpected pre-probe answer");
    const responseIds = numbers(row.responseIds);
    if (responseIds.length !== 3) throw Error("Missing server responses");
    for (const response of responseIds) {
      if (!Number.isSafeInteger(response) || observed.has(response))
        throw Error("Reused or invalid server response");
      observed.add(response);
    }
    const elapsed = numbers(row.elapsed);
    if (elapsed.length !== 3) throw Error("Missing probe times");
    for (const time of elapsed) {
      if (time <= last) throw Error("Out-of-order probes");
      last = time;
    }
    const repeat = numbers(row.repeat);
    const sample = assess(source, legend, [
      numbers(row.first),
      numbers(row.settled),
      repeat,
    ]);
    if (row.changed !== sample.changed) throw Error("Incorrect drift flag");
    return {
      id,
      sourceSha256,
      version: row.version,
      ...(beforeProbe && { beforeProbe }),
      elapsed,
      responseIds,
      ...sample,
      repeat,
    };
  };
  const observations = fixtures.map((fixture, i) => {
    const row = observation(object(rows[i]), fixture);
    if (row.version !== 1) throw Error("Wrong initial version");
    return row;
  });
  const initial = { label, version, starts, legend, observations };
  if (!expectReopen) {
    if (result.reopened !== undefined) throw Error("Unexpected reopen records");
    return initial;
  }

  const visits = list(result.reopened);
  const edit = fixtures[0];
  if (edit.id !== "Edit" || visits.length !== 2)
    throw Error("Expected two Edit reopens");
  const reopened = visits.map((value, index) => {
    const row = object(value);
    const { closedAt, openedAt } = row;
    const generation = index + 2;
    if (
      row.generation !== generation ||
      typeof closedAt !== "number" ||
      typeof openedAt !== "number" ||
      !Number.isFinite(closedAt) ||
      !Number.isFinite(openedAt) ||
      closedAt <= last ||
      openedAt <= closedAt
    )
      throw Error("Missing or out-of-order close and reopen");
    last = openedAt;
    const source = index === 0 ? "\n" + edit.source : edit.source;
    const visit = observation(row, {
      id: edit.id,
      source,
      sourceSha256: createHash("sha256").update(source).digest("hex"),
    });
    // LSP positions are relative. One leading newline shifts only the first delta.
    const expected = observations[0].settled.slice();
    if (index === 0) expected[0]++;
    if (
      visit.changed ||
      !isDeepStrictEqual(visit.beforeProbe?.data, expected) ||
      !isDeepStrictEqual(visit.settled, expected)
    )
      throw Error("Unexpected Edit tokens after reopen " + generation);
    return { ...visit, generation, closedAt, openedAt };
  });
  return { ...initial, reopened };
}
