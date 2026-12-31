// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { isAbsolute } from "node:path";
import { isIP } from "node:net";

export interface ExecutionHost {
  platform: string;
  uid: number | undefined;
  euid: number | undefined;
  elf: boolean;
  nodeMajor: number;
  kernel: string;
  interop: boolean;
}

export interface HostBoundary {
  wsl: boolean;
  interop: boolean;
  qualificationHost: boolean;
}

export interface ArtifactSpec {
  path: string;
  sha256: string;
}

export interface LspStep {
  kind: "request" | "notify" | "waitNotification";
  method: string;
  params?: unknown;
  pointer?: string;
  equals?: unknown;
}

export interface CommandScenario {
  id: string;
  kind: "command";
  cwd: string;
  argv: string[];
}

export interface LspScenario {
  id: string;
  kind: "lsp";
  cwd: string;
  initializationOptions: Record<string, unknown>;
  configuration?: Record<string, unknown>;
  steps: LspStep[];
}

export type QualificationScenario = CommandScenario | LspScenario;

export interface QualificationManifest {
  schemaVersion: 1;
  exclusiveGradleLane: true;
  deadlineSeconds: number;
  artifacts: {
    serverJar: ArtifactSpec;
    extensionVsix: ArtifactSpec;
  };
  javaHome: string;
  gradle: {
    installation: string;
    version: string;
  };
  scenarios: QualificationScenario[];
}

export interface DeniedIoUringCall {
  syscall: string;
  errno: "ENOSYS";
}

export interface TraceClassification {
  socketCreations: number;
  loopbackAttempts: number;
  externalAttempts: number;
  blockedExternalAttempts: number;
  unixAttempts: number;
  deniedIoUring: DeniedIoUringCall[];
  unclassified: string[];
}

export interface QualificationEvidence {
  namespace?: { verified?: boolean };
  cleanup?: { verified?: boolean };
  observer?: { naturalExit?: boolean; exitCode?: number; drained?: boolean };
  processTeardown?: { verified?: boolean; workerExitedNaturally?: boolean };
  ioUringEnforcement?: { verified?: boolean };
  lifetimeControl?: { verified?: boolean };
  negativeControl?: { verified?: boolean };
  trace?: TraceClassification;
  [key: string]: unknown;
}

export type QualificationReceipt<T extends QualificationEvidence> = T & {
  schemaVersion: 1;
  networkObservationPassed: boolean;
  completeAcceptanceMatrixQualified: false;
  limits: string[];
};

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function requireValue(condition: unknown, message: string): asserts condition {
  if (!condition) throw new Error(message);
}

function absolute(value: unknown): value is string {
  return (
    typeof value === "string" && isAbsolute(value) && !value.includes("\0")
  );
}

export function validateExecutionHost(
  host: ExecutionHost,
  probe: boolean | undefined,
): HostBoundary {
  requireValue(
    host.platform === "linux" &&
      typeof host.uid === "number" &&
      host.uid !== 0 &&
      host.uid === host.euid,
    "Expected a non-root native Linux process with unchanged uid",
  );
  requireValue(
    host.elf && host.nodeMajor >= 20,
    "Invoke an explicit Linux ELF Node 20+ executable; Windows Node is unsupported",
  );
  const wsl = /microsoft|wsl/i.test(host.kernel);
  requireValue(
    probe || (!wsl && !host.interop),
    "Full qualification is refused on WSL or with an interoperability handler; use a native Linux fixture",
  );
  return {
    wsl,
    interop: host.interop,
    qualificationHost: !wsl && !host.interop,
  };
}

/** Trusted CLI input, never workspace-discovered configuration or shell text. */
export function validateManifest(value: unknown): QualificationManifest {
  requireValue(
    isRecord(value) && value.schemaVersion === 1,
    "Expected manifest schemaVersion 1",
  );
  requireValue(
    value.exclusiveGradleLane === true,
    "An exclusive Gradle lane is required",
  );
  requireValue(
    typeof value.deadlineSeconds === "number" &&
      Number.isInteger(value.deadlineSeconds) &&
      value.deadlineSeconds >= 5 &&
      value.deadlineSeconds <= 1800,
    "deadlineSeconds must be 5..1800",
  );
  const artifacts = isRecord(value.artifacts) ? value.artifacts : undefined;
  for (const key of ["serverJar", "extensionVsix"] as const) {
    const artifact =
      artifacts && isRecord(artifacts[key]) ? artifacts[key] : undefined;
    requireValue(
      artifact &&
        absolute(artifact.path) &&
        typeof artifact.sha256 === "string" &&
        /^[a-f0-9]{64}$/.test(artifact.sha256),
      `Invalid ${key} artifact identity`,
    );
  }
  requireValue(absolute(value.javaHome), "javaHome must be absolute");
  const gradle = isRecord(value.gradle) ? value.gradle : undefined;
  requireValue(
    gradle &&
      absolute(gradle.installation) &&
      typeof gradle.version === "string" &&
      /^\d+\.\d+(?:\.\d+)?(?:-[a-zA-Z0-9.-]+)?$/.test(gradle.version),
    "Invalid provisioned Gradle installation/version",
  );
  requireValue(
    Array.isArray(value.scenarios) &&
      value.scenarios.length > 0 &&
      value.scenarios.length <= 64,
    "Expected 1..64 scenarios",
  );
  const ids = new Set<string>();
  for (const scenario of value.scenarios) {
    requireValue(
      isRecord(scenario) &&
        typeof scenario.id === "string" &&
        /^[a-z][a-z0-9-]{0,63}$/.test(scenario.id) &&
        !ids.has(scenario.id),
      "Invalid/duplicate scenario id",
    );
    ids.add(scenario.id);
    requireValue(absolute(scenario.cwd), "Scenario cwd must be absolute");
    requireValue(
      typeof scenario.kind === "string" &&
        ["command", "lsp"].includes(scenario.kind),
      "Expected command or lsp scenario",
    );
    if (scenario.kind === "command") {
      requireValue(
        Array.isArray(scenario.argv) &&
          scenario.argv.length > 0 &&
          scenario.argv.length <= 128 &&
          absolute(scenario.argv[0]) &&
          scenario.argv.every(
            (arg) =>
              typeof arg === "string" &&
              !arg.includes("\0") &&
              arg.length < 8192,
          ),
        "Expected bounded argv array with absolute executable",
      );
    } else {
      requireValue(
        isRecord(scenario.initializationOptions),
        "Expected explicit LSP initializationOptions",
      );
      requireValue(
        Array.isArray(scenario.steps) && scenario.steps.length <= 128,
        "Expected bounded LSP steps",
      );
      for (const step of scenario.steps) {
        requireValue(
          isRecord(step) &&
            typeof step.kind === "string" &&
            ["request", "notify", "waitNotification"].includes(step.kind) &&
            typeof step.method === "string",
          "Invalid LSP step",
        );
        if (step.kind !== "notify")
          requireValue(
            typeof step.pointer === "string" && Object.hasOwn(step, "equals"),
            "LSP observation needs pointer and equals",
          );
      }
    }
  }
  return value as unknown as QualificationManifest;
}

export function loopback(address: string): boolean {
  const text = address.toLowerCase();
  if (isIP(text) === 4) return text.startsWith("127.");
  if (isIP(text) !== 6) return false;
  // URL normalizes expanded/compressed IPv6 and IPv4-mapped IPv6 to one representation.
  const normalized = new URL(`http://[${text}]/`).hostname.slice(1, -1);
  if (normalized === "::1") return true;
  const mapped = normalized.match(/^::ffff:([a-f0-9]+):[a-f0-9]+$/);
  return Boolean(mapped && parseInt(mapped[1], 16) >>> 8 === 127);
}

/** Conservative strace classifier. Unknown/unfinished records prohibit a clean observation. */
export function classifyTrace(text: string): TraceClassification {
  const result: TraceClassification = {
    socketCreations: 0,
    loopbackAttempts: 0,
    externalAttempts: 0,
    blockedExternalAttempts: 0,
    unixAttempts: 0,
    deniedIoUring: [],
    unclassified: [],
  };
  const pending = new Map<string, string>();
  for (const raw of text.split("\n")) {
    if (!raw.trim()) continue;
    const prefix = raw.match(/^(?:\[pid\s+(\d+)\]|(\d+))\s+(.*)$/);
    // strace omits the main pid before the tracee creates its first thread/child.
    const pid = prefix ? (prefix[1] ?? prefix[2]) : "main";
    let line = prefix ? prefix[3] : raw;
    if (line.includes("<unfinished ...>")) {
      const existing = pending.get(pid);
      if (existing !== undefined) result.unclassified.push(existing);
      pending.set(pid, line.replace("<unfinished ...>", ""));
      continue;
    }
    if (line.startsWith("<... ")) {
      const previous = pending.get(pid);
      if (!previous) {
        result.unclassified.push(line);
        continue;
      }
      line = previous + line.replace(/^<\.\.\. \w+ resumed>/, "");
      pending.delete(pid);
    }
    if (/^(?:\+\+\+|---)/.test(line)) continue;
    const call = line.match(/^(\w+)\(/)?.[1];
    if (
      call !== undefined &&
      ["io_uring_setup", "io_uring_enter", "io_uring_register"].includes(call)
    ) {
      if (/ = -1 ENOSYS(?: \([^\n]*\))?$/.test(line))
        result.deniedIoUring.push({ syscall: call, errno: "ENOSYS" });
      else result.unclassified.push(line.slice(0, 512));
      continue;
    }
    if (call === "socket") {
      result.socketCreations++;
      if (/SOCK_RAW|AF_PACKET|AF_XDP/.test(line))
        result.unclassified.push(line.slice(0, 512));
      continue;
    }
    if (
      call !== undefined &&
      [
        "bind",
        "listen",
        "accept",
        "accept4",
        "getsockname",
        "getpeername",
        "getsockopt",
        "setsockopt",
        "shutdown",
        "recvfrom",
        "recvmsg",
        "recvmmsg",
        "socketpair",
      ].includes(call)
    )
      continue;
    if (
      call === undefined ||
      !["connect", "sendto", "sendmsg", "sendmmsg"].includes(call)
    ) {
      result.unclassified.push(line.slice(0, 512));
      continue;
    }
    if (line.includes("AF_UNIX")) {
      result.unixAttempts++;
      continue;
    }
    const addresses = [
      ...line.matchAll(/(?:inet_addr\("|inet_pton\(AF_INET6, ")([^"]+)"/g),
    ].map((match) => match[1]);
    if (!addresses.length) {
      // -yy supplies the peer of connected UDP/TCP sockets when msg_name is NULL.
      const peer = line.match(
        /<(?:UDP|TCP)(?:v6)?:\[[^\]]*->(?:\[([^\]]+)\]|([^:\]]+)):\d+\]>/,
      );
      if (peer) addresses.push(peer[1] ?? peer[2]);
    }
    if (!addresses.length || addresses.some((address) => !isIP(address))) {
      result.unclassified.push(line.slice(0, 512));
      continue;
    }
    if (addresses.every(loopback)) result.loopbackAttempts++;
    else {
      result.externalAttempts++;
      if (/ = -1 (?:ENETUNREACH|EHOSTUNREACH|EACCES|EPERM)\b/.test(line))
        result.blockedExternalAttempts++;
    }
  }
  for (const line of pending.values()) {
    // A daemon waiting to receive/accept at observer teardown has made no outbound attempt.
    if (!/^(?:recvfrom|recvmsg|recvmmsg|accept|accept4)\(/.test(line))
      result.unclassified.push(line);
  }
  return result;
}

export function qualificationReceipt<T extends QualificationEvidence>(
  evidence: T,
): QualificationReceipt<T> {
  const { trace } = evidence;
  return {
    schemaVersion: 1,
    ...evidence,
    networkObservationPassed: Boolean(
      evidence.namespace?.verified &&
      evidence.cleanup?.verified &&
      evidence.observer?.naturalExit &&
      evidence.observer?.exitCode === 0 &&
      evidence.observer?.drained &&
      evidence.processTeardown?.verified &&
      evidence.processTeardown?.workerExitedNaturally &&
      evidence.ioUringEnforcement?.verified &&
      evidence.lifetimeControl?.verified &&
      evidence.negativeControl?.verified &&
      trace &&
      trace.externalAttempts === 0 &&
      trace.unixAttempts === 0 &&
      trace.unclassified.length === 0,
    ),
    completeAcceptanceMatrixQualified: false,
    limits: [
      "Trusted fixture commands only; not a hostile-code sandbox",
      "Successful or unknown io_uring is unqualified; no privileged namespace escape coverage",
      "Host AF_UNIX services may bridge namespaces; attempts prohibit clean qualification",
      "Generic command success is not proof of editor/LSP semantic assertions",
      "Complete accepted matrix requires separately reviewed scenario evidence",
    ],
  };
}
