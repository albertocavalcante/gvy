// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
// Native mechanism control; never a candidate qualification receipt.
import assert from "node:assert/strict";
import { spawn, type ChildProcessByStdio } from "node:child_process";
import { createConnection } from "node:net";
import { mkdir, readFile, readlink } from "node:fs/promises";
import { join } from "node:path";
import type { Readable } from "node:stream";
import { fileURLToPath } from "node:url";
import {
  command,
  delay,
  isErrnoException,
  readJson,
  writeJson,
  processesInNamespace,
  executable,
  type CommandResult,
} from "./io.mts";
import { captureTrace } from "./trace.mts";
import { classifyTrace } from "./core.mts";
import {
  readProcessIdentity,
  retireNamespaceTracees,
  type ProcessIdentity,
  type TraceeTeardownReceipt,
} from "./processes.mts";
import { filteredArgv } from "./seccomp.mts";
import { validateLifetimeInvocation } from "./lifetime-core.mts";

interface ParentNamespaceInfo {
  uid: number;
  pidNamespace: string;
  networkNamespace: string;
  mountNamespace: string;
}

interface WorkerMarker {
  worker: ProcessIdentity;
  descendant: ProcessIdentity;
}

interface LateNetworkReceipt {
  tcp: string | undefined;
  afterMarkerObserved: boolean;
}

interface HostCleanup {
  verified: boolean;
  observed: number[];
  remaining: number[] | null;
}

interface InterfaceEntry {
  ifname?: string;
}

interface RouteEntry {
  dev?: string;
}

function currentUid(): number {
  const uid = process.getuid?.();
  if (uid === undefined)
    throw new Error("POSIX uid is unavailable on this platform");
  return uid;
}

const [role, directory, helper, profile] = process.argv.slice(2);
validateLifetimeInvocation({
  role,
  directory,
  helper,
  profile,
  platform: process.platform,
  uid: process.getuid?.(),
  euid: process.geteuid?.(),
});
const tools = {
  ip: await executable("ip"),
  strace: await executable("strace"),
  unshare: await executable("unshare"),
};
if (role !== "host")
  assert.equal(
    currentUid(),
    (await readJson<ParentNamespaceInfo>(join(directory, "parent.json"))).uid,
  );

async function waitJson<T>(path: string, milliseconds = 5000): Promise<T> {
  const deadline = Date.now() + milliseconds;
  while (Date.now() < deadline) {
    try {
      return await readJson<T>(path);
    } catch (error) {
      if (!isErrnoException(error) || error.code !== "ENOENT") throw error;
    }
    await delay(10);
  }
  throw Error(`Timed out waiting for ${path}`);
}

function invocation(mode: string): string[] {
  return [
    process.execPath,
    fileURLToPath(import.meta.url),
    mode,
    directory,
    helper,
    profile,
  ];
}

if (role === "descendant") {
  await writeJson(
    join(directory, "descendant.json"),
    await readProcessIdentity(process.pid),
  );
  setTimeout(() => {}, 15000); // Finite backup; namespace ownership is the primary cleanup boundary.
} else if (role === "worker") {
  const child = spawn(process.execPath, invocation("descendant").slice(1), {
    detached: true,
    stdio: "ignore",
  });
  child.unref();
  const descendant = await waitJson<ProcessIdentity>(
    join(directory, "descendant.json"),
  );
  await writeJson(join(directory, "worker-result.json"), {
    worker: await readProcessIdentity(process.pid),
    descendant,
  });
  await waitJson(join(directory, "marker-observed.json"));
  const tcp = await new Promise<string | undefined>((resolve) => {
    const socket = createConnection({ host: "198.51.100.1", port: 9 });
    socket.setTimeout(1000, () => {
      socket.destroy();
      resolve("TIMEOUT");
    });
    socket.once("connect", () => {
      socket.destroy();
      resolve("UNEXPECTED_SUCCESS");
    });
    socket.once("error", (error) =>
      resolve(isErrnoException(error) ? error.code : undefined),
    );
  });
  await writeJson(join(directory, "late-network.json"), {
    tcp,
    afterMarkerObserved: true,
  });
} else if (role === "init") {
  assert.equal(process.pid, 1);
  const timer = setTimeout(() => process.exit(124), 12000);
  try {
    const parent = await readJson<ParentNamespaceInfo>(
      join(directory, "parent.json"),
    );
    const namespace = {
      uid: currentUid(),
      pid: process.pid,
      pidNamespace: await readlink("/proc/self/ns/pid"),
      networkNamespace: await readlink("/proc/self/ns/net"),
      mountNamespace: await readlink("/proc/self/ns/mnt"),
      uidMap: await readFile("/proc/self/uid_map", "utf8"),
    };
    for (const key of [
      "pidNamespace",
      "networkNamespace",
      "mountNamespace",
    ] as const)
      assert.notEqual(namespace[key], parent[key]);
    assert.equal(
      (await command([tools.ip, "link", "set", "lo", "up"])).code,
      0,
    );
    const interfaces = JSON.parse(
      (await command([tools.ip, "-j", "link", "show"])).stdout,
    ) as InterfaceEntry[];
    const routes4 = JSON.parse(
      (await command([tools.ip, "-j", "-4", "route", "show", "table", "all"]))
        .stdout,
    ) as RouteEntry[];
    const routes6 = JSON.parse(
      (await command([tools.ip, "-j", "-6", "route", "show", "table", "all"]))
        .stdout,
    ) as RouteEntry[];
    assert.ok(interfaces.every((item) => item.ifname === "lo"));
    assert.ok([...routes4, ...routes6].every((route) => route.dev === "lo"));
    await writeJson(join(directory, "ready.json"), namespace);
    await waitJson(join(directory, "host-admit.json"));
    const teardownRef: { current: TraceeTeardownReceipt | undefined } = {
      current: undefined,
    };
    const { result, rawTrace } = await captureTrace<WorkerMarker>(
      [
        tools.strace,
        "-f",
        "-qq",
        "-yy",
        "-s",
        "0",
        "-e",
        "trace=%network,io_uring_setup,io_uring_enter,io_uring_register",
        ...filteredArgv(helper, profile, invocation("worker")),
      ],
      {
        tracePath: join(directory, "lifetime.strace"),
        resultPath: join(directory, "worker-result.json"),
        deadlineMs: 8000,
        afterResult: async (marker, observer) => {
          await writeJson(join(directory, "marker-observed.json"), {
            observed: true,
          });
          teardownRef.current = await retireNamespaceTracees(
            marker.worker,
            observer,
          );
        },
      },
    );
    const teardown = teardownRef.current;
    assert.ok(teardown, "Expected teardown receipt");
    const trace = classifyTrace(rawTrace);
    const late = await readJson<LateNetworkReceipt>(
      join(directory, "late-network.json"),
    );
    assert.equal(late.afterMarkerObserved, true);
    assert.ok(
      typeof late.tcp === "string" &&
        ["ENETUNREACH", "EHOSTUNREACH"].includes(late.tcp),
    );
    assert.equal(trace.externalAttempts, 1);
    assert.equal(trace.blockedExternalAttempts, 1);
    assert.equal(trace.unclassified.length, 0);
    assert.equal(trace.unixAttempts, 0);
    assert.equal(teardown.workerExitedNaturally, true);
    assert.equal(teardown.verified, true);
    assert.ok(
      teardown.signalAttempts.some(
        (item) =>
          item.pid === result.descendant.pid &&
          item.startTime === result.descendant.startTime,
      ),
    );
    await writeJson(join(directory, "init-result.json"), {
      kind: "mechanism-only-observer-lifetime",
      namespace,
      interfaces,
      routes4,
      routes6,
      result,
      teardown,
      trace,
      late,
      observer: { naturalExit: true, exitCode: 0, drained: true },
      candidateQualified: false,
    });
  } catch (error) {
    await writeJson(join(directory, "init-error.json"), {
      error: error instanceof Error ? error.stack : String(error),
    });
    process.exitCode = 1;
  } finally {
    clearTimeout(timer);
  }
  process.exit(typeof process.exitCode === "number" ? process.exitCode : 0);
} else if (role === "host") {
  await mkdir(directory, { mode: 0o700 });
  await writeJson(join(directory, "parent.json"), {
    uid: currentUid(),
    pidNamespace: await readlink("/proc/self/ns/pid"),
    networkNamespace: await readlink("/proc/self/ns/net"),
    mountNamespace: await readlink("/proc/self/ns/mnt"),
  });
  const childRef: {
    current: ChildProcessByStdio<null, Readable, Readable> | undefined;
  } = { current: undefined };
  const execution: Promise<{ value?: CommandResult; error?: string }> = command(
    [
      tools.unshare,
      "--keep-caps",
      "--user",
      "--map-current-user",
      "--net",
      "--mount",
      "--propagation",
      "private",
      "--pid",
      "--fork",
      "--kill-child=KILL",
      "--mount-proc",
      ...invocation("init"),
    ],
    {
      timeoutMs: 16000,
      onSpawn: (value) => {
        childRef.current = value;
      },
    },
  ).then(
    (value) => ({ value }),
    (error: unknown) => ({
      error: error instanceof Error ? error.message : String(error),
    }),
  );
  let namespace: ParentNamespaceInfo | undefined;
  let observed: number[] = [];
  let failure: string | undefined;
  try {
    namespace = await waitJson<ParentNamespaceInfo>(
      join(directory, "ready.json"),
    );
    observed = await processesInNamespace(namespace.pidNamespace);
    assert.ok(observed.length > 0);
    await writeJson(join(directory, "host-admit.json"), { admitted: true });
  } catch (error) {
    failure = error instanceof Error ? error.stack : String(error);
    childRef.current?.kill("SIGKILL");
  }
  const outcome = await execution;
  const deadline = Date.now() + 3000;
  let remaining: number[] | null = namespace
    ? await processesInNamespace(namespace.pidNamespace)
    : null;
  while (remaining?.length && Date.now() < deadline) {
    await delay(25);
    if (namespace) remaining = await processesInNamespace(namespace.pidNamespace);
  }
  const cleanup: HostCleanup = {
    verified: Boolean(namespace && observed.length && remaining?.length === 0),
    observed,
    remaining,
  };
  await writeJson(join(directory, "host-result.json"), {
    namespace,
    cleanup,
    outcome,
    failure,
    candidateQualified: false,
  });
  assert.equal(failure, undefined);
  assert.equal(outcome.error, undefined);
  assert.equal(outcome.value?.code, 0);
  assert.equal(cleanup.verified, true);
  const result = await readJson(join(directory, "init-result.json"));
  console.log(JSON.stringify({ result, cleanup }));
} else throw Error("Unknown lifetime control role");
