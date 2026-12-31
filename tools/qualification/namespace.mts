// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { spawn } from "node:child_process";
import {
  readlink,
  readFile,
  unlink,
  writeFile,
  access,
} from "node:fs/promises";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import {
  command,
  isErrnoException,
  readJson,
  writeJson,
  delay,
  type FileIdentity,
} from "./io.mts";
import { classifyTrace, type TraceClassification } from "./core.mts";
import { startFixtures, fixtureControlReceipt } from "./fixtures.mts";
import { captureTrace } from "./trace.mts";
import {
  retireNamespaceTracees,
  type ProcessIdentity,
  type TraceeTeardownReceipt,
} from "./processes.mts";
import { filteredArgv, verifyCanary, type CanaryReport } from "./seccomp.mts";

interface IoUringInputConfig {
  helper: FileIdentity;
  profile: FileIdentity;
  abi: string;
  deniedErrno: string;
  inheritedDescriptors: string;
  capabilityPolicy: string;
}

interface NamespaceInput {
  uid: number;
  tools: {
    unshare: string;
    ip: string;
    strace: string;
  };
  ioUringEnforcement: IoUringInputConfig;
  parentNetworkNamespace: string;
  parentPidNamespace: string;
  parentMountNamespace: string;
  manifestPath?: string;
  deadlineSeconds?: number;
}

interface NegativeControlResult {
  tcp: string | undefined;
  udp: string;
  ipv6Loopback: boolean;
}

interface WorkerRunResult {
  worker: ProcessIdentity;
  scenarios: unknown[];
}

interface InterfaceEntry {
  ifname?: string;
}

interface RouteEntry {
  dev?: string;
}

interface TraceRunSummary<T> {
  result: T;
  trace: TraceClassification;
  processTeardown: TraceeTeardownReceipt | undefined;
  observer: { naturalExit: true; exitCode: 0; drained: true };
}

function currentUid(): number {
  const uid = process.getuid?.();
  if (uid === undefined)
    throw new Error("POSIX uid is unavailable on this platform");
  return uid;
}

const source = dirname(fileURLToPath(import.meta.url));
const [mode, directory, inputPath] = process.argv.slice(2);
const input = await readJson<NamespaceInput>(inputPath);
if (
  process.pid !== 1 ||
  currentUid() === 0 ||
  currentUid() !== input.uid
)
  throw new Error("Expected non-root PID namespace init at the original uid");
const networkNamespace = await readlink("/proc/self/ns/net");
const pidNamespace = await readlink("/proc/self/ns/pid");
const mountNamespace = await readlink("/proc/self/ns/mnt");
if (
  networkNamespace === input.parentNetworkNamespace ||
  pidNamespace === input.parentPidNamespace ||
  mountNamespace === input.parentMountNamespace
)
  throw new Error("Namespace isolation was not established");
const deadline = setTimeout(
  () => process.exit(124),
  (input.deadlineSeconds ?? 15) * 1000,
);
process.on("SIGTERM", () => process.exit(143));
process.on("SIGINT", () => process.exit(130));
let negativeControl:
  | (TraceRunSummary<NegativeControlResult> & { verified: boolean })
  | undefined;
let ioUringEnforcement: Record<string, unknown> | undefined;

async function runTrace<T>(
  name: string,
  argv: readonly string[],
  resultPath: string,
  filtered = true,
): Promise<TraceRunSummary<T>> {
  const path = join(directory, `${name}.strace`);
  const teardownRef: { current: TraceeTeardownReceipt | undefined } = {
    current: undefined,
  };
  // Node's pipe is a socketpair on Linux and cannot be reopened via /proc/self/fd/N.
  // strace writes directly to its existing stderr; workers capture candidate stderr themselves.
  const { result, rawTrace } = await captureTrace<T>(
    [
      input.tools.strace,
      "-f",
      "-qq",
      "-yy",
      "-s",
      "0",
      "-e",
      "trace=%network,io_uring_setup,io_uring_enter,io_uring_register",
      ...(filtered
        ? filteredArgv(
            input.ioUringEnforcement.helper.path,
            input.ioUringEnforcement.profile.path,
            argv,
          )
        : argv),
    ],
    {
      tracePath: path,
      resultPath,
      deadlineMs: (input.deadlineSeconds ?? 15) * 1000,
      afterResult:
        name === "candidate"
          ? async (res, observer) => {
              teardownRef.current = await retireNamespaceTracees(
                (res as unknown as WorkerRunResult).worker,
                observer,
              );
            }
          : undefined,
    },
  );
  return {
    result,
    trace: classifyTrace(rawTrace),
    processTeardown: teardownRef.current,
    observer: { naturalExit: true, exitCode: 0, drained: true },
  };
}

try {
  const up = await command([input.tools.ip, "link", "set", "lo", "up"]);
  if (up.code !== 0) throw new Error(`Loopback setup failed: ${up.stderr}`);
  const interfaces = JSON.parse(
    (await command([input.tools.ip, "-j", "link", "show"])).stdout,
  ) as InterfaceEntry[];
  const ipv4Routes = JSON.parse(
    (
      await command([
        input.tools.ip,
        "-j",
        "-4",
        "route",
        "show",
        "table",
        "all",
      ])
    ).stdout,
  ) as RouteEntry[];
  const ipv6Routes = JSON.parse(
    (
      await command([
        input.tools.ip,
        "-j",
        "-6",
        "route",
        "show",
        "table",
        "all",
      ])
    ).stdout,
  ) as RouteEntry[];
  if (
    interfaces.some((item) => item.ifname !== "lo") ||
    [...ipv4Routes, ...ipv6Routes].some((route) => route.dev !== "lo")
  )
    throw new Error("Unexpected external interface or route");
  const namespace = {
    uid: currentUid(),
    pid: process.pid,
    uidMap: await readFile("/proc/self/uid_map", "utf8"),
    gidMap: await readFile("/proc/self/gid_map", "utf8"),
    networkNamespace,
    pidNamespace,
    mountNamespace,
    interfaces,
    ipv4Routes,
    ipv6Routes,
    verified: true,
  };
  await writeJson(join(directory, "namespace-ready.json"), { namespace });
  while (true) {
    try {
      await readFile(join(directory, "host-admit"));
      break;
    } catch (error) {
      if (!isErrnoException(error) || error.code !== "ENOENT") throw error;
    }
    await delay(50);
  }
  const helperPath = input.ioUringEnforcement.helper.path;
  const baselinePath = join(directory, "uring-baseline.json");
  const baseline = await runTrace<CanaryReport>(
    "uring-baseline",
    [helperPath, "--canary", baselinePath],
    baselinePath,
    false,
  );
  const mutantPath = join(directory, "uring-mutant.bpf");
  const mutant = await readFile(input.ioUringEnforcement.profile.path);
  mutant[0] ^= 1;
  await writeFile(mutantPath, mutant, { flag: "wx", mode: 0o600 });
  const unexpectedPath = join(directory, "mutant-must-not-execute.json");
  const rejected = await command(
    filteredArgv(helperPath, mutantPath, [
      helperPath,
      "--canary",
      unexpectedPath,
    ]),
  );
  if (
    rejected.code !== 125 ||
    !rejected.stderr.includes("differs from fixed reviewed denial program")
  )
    throw new Error("Altered seccomp profile did not fail before execution");
  try {
    await access(unexpectedPath);
    throw new Error("Altered profile executed its target");
  } catch (error) {
    if (!isErrnoException(error) || error.code !== "ENOENT") throw error;
  }
  const canaryPath = join(directory, "uring-filtered.json");
  const filtered = await runTrace<CanaryReport>(
    "uring-filtered",
    [helperPath, "--canary", canaryPath],
    canaryPath,
  );
  ioUringEnforcement = {
    ...input.ioUringEnforcement,
    baseline,
    filtered,
    alteredProfileRejected: true,
    baselineDemonstratesDifferentErrno: baseline.result.calls.some(
      (call) => call.errno !== 38,
    ),
    verified:
      verifyCanary(filtered.result, input.uid) &&
      filtered.trace.deniedIoUring.length === 3 &&
      filtered.trace.unclassified.length === 0 &&
      filtered.trace.externalAttempts === 0 &&
      filtered.trace.unixAttempts === 0,
  };
  if (!ioUringEnforcement.verified)
    throw new Error("io_uring denial/inheritance canary failed");
  const control = await runTrace<NegativeControlResult>(
    "negative-control",
    [
      process.execPath,
      join(source, "negative-control.mts"),
      join(directory, "control-result.json"),
    ],
    join(directory, "control-result.json"),
  );
  negativeControl = {
    ...control,
    verified:
      typeof control.result.tcp === "string" &&
      ["ENETUNREACH", "EHOSTUNREACH"].includes(control.result.tcp) &&
      ["ENETUNREACH", "EHOSTUNREACH"].includes(control.result.udp) &&
      control.result.ipv6Loopback &&
      control.trace.externalAttempts >= 2 &&
      control.trace.blockedExternalAttempts ===
        control.trace.externalAttempts &&
      control.trace.loopbackAttempts > 0 &&
      control.trace.unclassified.length === 0,
  };
  if (!negativeControl.verified)
    throw new Error(
      `Intentional negative control did not prove prevention AND observer coverage: ${JSON.stringify(negativeControl)}`,
    );
  if (mode === "probe") {
    const fixtures = await startFixtures();
    let fixtureControl;
    try {
      const unauthenticated = await fetch(`${fixtures.origins.allowed}/auth`);
      const authenticated = await fetch(`${fixtures.origins.allowed}/auth`, {
        headers: { authorization: fixtures.authorization },
      });
      const redirect = await fetch(
        `${fixtures.origins.allowed}/redirect/denied`,
        { redirect: "manual" },
      );
      fixtureControl = fixtureControlReceipt(
        unauthenticated.status,
        authenticated.status,
        redirect.status,
        fixtures.requests,
      );
    } finally {
      await fixtures.close();
    }
    // detached=true creates a new session; PID namespace teardown must still reap it.
    const child = spawn(
      process.execPath,
      ["-e", "setInterval(() => {}, 1000)"],
      { detached: true, stdio: "ignore" },
    );
    child.unref();
    await writeJson(join(directory, "probe-ready.json"), {
      namespace,
      ioUringEnforcement,
      negativeControl,
      fixtureControl,
      detachedChildPid: child.pid,
    });
    while (true) {
      try {
        await readFile(join(directory, "probe-release"));
        break;
      } catch (error) {
        if (!isErrnoException(error) || error.code !== "ENOENT") throw error;
      }
      await delay(50);
    }
    await writeJson(join(directory, "namespace-result.json"), {
      namespace,
      ioUringEnforcement,
      negativeControl,
      fixtureControl,
    });
  } else {
    if (!input.manifestPath)
      throw new Error("Missing manifestPath for candidate mode");
    const fixtures = await startFixtures();
    const fixturesPath = join(directory, "fixture-access.json");
    try {
      await writeJson(fixturesPath, {
        origins: fixtures.origins,
        authorization: fixtures.authorization,
      });
      const candidate = await runTrace<WorkerRunResult>(
        "candidate",
        [
          process.execPath,
          join(source, "worker.mts"),
          input.manifestPath,
          directory,
          fixturesPath,
        ],
        join(directory, "worker-result.json"),
      );
      await writeJson(join(directory, "namespace-result.json"), {
        namespace,
        ioUringEnforcement,
        negativeControl,
        trace: candidate.trace,
        observer: candidate.observer,
        processTeardown: candidate.processTeardown,
        scenarios: candidate.result.scenarios,
        fixtureRequests: fixtures.requests,
        fixtureOrigins: fixtures.origins,
      });
    } finally {
      await fixtures.close();
      await unlink(fixturesPath).catch(() => {});
    }
  }
} catch (error) {
  await writeJson(join(directory, "namespace-error.json"), {
    error: error instanceof Error ? error.message : String(error),
    networkNamespace,
    pidNamespace,
    mountNamespace,
    negativeControl,
    ioUringEnforcement,
  });
  process.exitCode = 1;
} finally {
  clearTimeout(deadline);
}
// Linux kills every remaining member when PID1 exits, including detached/session-leader daemons.
// The host independently checks namespace membership after this exit before confirming cleanup.
process.exit(typeof process.exitCode === "number" ? process.exitCode : 0);
