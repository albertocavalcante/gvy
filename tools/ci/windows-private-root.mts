// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { spawnSync } from "node:child_process";
import { lstatSync } from "node:fs";

export interface WindowsPrivateRootIdentity {
  readonly fileId: string;
  readonly ownerSid: string;
  readonly volumeSerial: string;
}

export type WindowsPrivateChildType = "directory" | "file";
export type WindowsPrivateOwnerSource = "token-user" | "token-owner";

export interface WindowsPrivateChildIdentity extends WindowsPrivateRootIdentity {
  readonly principalSid: string;
  readonly ownerSource: WindowsPrivateOwnerSource;
  readonly type: WindowsPrivateChildType;
  readonly sizeBytes: string;
  readonly linkCount: number;
}

export interface WindowsPrivateRootOptions {
  helperPath: string | undefined;
}

export interface WindowsPrivateChildOptions extends WindowsPrivateRootOptions {
  type: WindowsPrivateChildType;
  rootIdentity: WindowsPrivateRootIdentity | null | undefined;
}

type InspectRootMode = "create" | "verify";
type InspectChildMode = `inspect-child-${WindowsPrivateChildType}`;

const fullyQualified = (path: unknown): path is string =>
  typeof path === "string" &&
  (/^[A-Za-z]:[\\/]/.test(path) || /^\\\\[^\\]+\\[^\\]+/.test(path));

const failure = (): Error =>
  new Error("Cannot establish a private Windows provisioning root");

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === "object" && value !== null && !Array.isArray(value);

function inspect(
  mode: InspectRootMode,
  path: unknown,
  helperPath: unknown,
): Readonly<WindowsPrivateRootIdentity>;
function inspect(
  mode: InspectChildMode,
  path: unknown,
  helperPath: unknown,
): Readonly<WindowsPrivateChildIdentity>;
function inspect(
  mode: InspectRootMode | InspectChildMode,
  path: unknown,
  helperPath: unknown,
): Readonly<WindowsPrivateRootIdentity> | Readonly<WindowsPrivateChildIdentity> {
  if (
    typeof path !== "string" ||
    !path.isWellFormed() ||
    !fullyQualified(path) ||
    /[\0\r\n]/.test(path) ||
    Buffer.byteLength(path) > 256 * 1024
  )
    throw failure();
  try {
    if (
      !fullyQualified(helperPath) ||
      /[\0\r\n]/.test(helperPath) ||
      !lstatSync(helperPath).isFile()
    )
      throw failure();
  } catch {
    throw failure();
  }
  const result = spawnSync(helperPath, [mode], {
    input: Buffer.from(path),
    timeout: 10000,
    maxBuffer: 4096,
    shell: false,
    windowsHide: true,
  });
  if (result.error || result.signal || result.status !== 0) throw failure();
  let parsed: unknown;
  try {
    parsed = JSON.parse(result.stdout.toString("utf8"));
  } catch {
    throw failure();
  }
  const childType: WindowsPrivateChildType | null =
    mode === "inspect-child-directory"
      ? "directory"
      : mode === "inspect-child-file"
        ? "file"
        : null;
  const expectedKeys = childType
    ? "fileId,linkCount,ownerSid,ownerSource,principalSid,sizeBytes,type,volumeSerial"
    : "fileId,ownerSid,volumeSerial";
  if (
    !isRecord(parsed) ||
    Object.keys(parsed).sort().join(",") !== expectedKeys ||
    typeof parsed.ownerSid !== "string" ||
    typeof parsed.fileId !== "string" ||
    typeof parsed.volumeSerial !== "string" ||
    !/^S-1-(?:\d+-)*\d+$/.test(parsed.ownerSid) ||
    !/^[0-9a-f]{32}$/.test(parsed.fileId) ||
    !/^[0-9a-f]{16}$/.test(parsed.volumeSerial)
  )
    throw failure();
  if (childType) {
    if (
      typeof parsed.principalSid !== "string" ||
      !/^S-1-(?:\d+-)*\d+$/.test(parsed.principalSid) ||
      (parsed.ownerSource !== "token-user" &&
        parsed.ownerSource !== "token-owner") ||
      parsed.type !== childType ||
      typeof parsed.sizeBytes !== "string" ||
      !/^[0-9a-f]{16}$/.test(parsed.sizeBytes) ||
      typeof parsed.linkCount !== "number" ||
      !Number.isSafeInteger(parsed.linkCount) ||
      parsed.linkCount < 1 ||
      parsed.linkCount > 0xffffffff ||
      (childType === "file" && parsed.linkCount !== 1)
    )
      throw failure();
    const childIdentity: WindowsPrivateChildIdentity = {
      fileId: parsed.fileId,
      ownerSid: parsed.ownerSid,
      volumeSerial: parsed.volumeSerial,
      principalSid: parsed.principalSid,
      ownerSource: parsed.ownerSource,
      type: childType,
      sizeBytes: parsed.sizeBytes,
      linkCount: parsed.linkCount,
    };
    return Object.freeze(childIdentity);
  }
  const rootIdentity: WindowsPrivateRootIdentity = {
    fileId: parsed.fileId,
    ownerSid: parsed.ownerSid,
    volumeSerial: parsed.volumeSerial,
  };
  return Object.freeze(rootIdentity);
}

export function createWindowsPrivateRoot(
  path: string,
  { helperPath }: WindowsPrivateRootOptions,
): Readonly<WindowsPrivateRootIdentity> {
  return inspect("create", path, helperPath);
}

export function inspectWindowsPrivateRoot(
  path: string,
  { helperPath }: WindowsPrivateRootOptions,
): Readonly<WindowsPrivateRootIdentity> {
  return inspect("verify", path, helperPath);
}

export function verifyWindowsPrivateRoot(
  path: string,
  expectedIdentity: WindowsPrivateRootIdentity | null | undefined,
  { helperPath }: WindowsPrivateRootOptions,
): Readonly<WindowsPrivateRootIdentity> {
  const actual = inspectWindowsPrivateRoot(path, { helperPath });
  if (
    !expectedIdentity ||
    actual.fileId !== expectedIdentity.fileId ||
    actual.ownerSid !== expectedIdentity.ownerSid ||
    actual.volumeSerial !== expectedIdentity.volumeSerial
  )
    throw failure();
  return actual;
}

export function inspectWindowsPrivateChild(
  path: string,
  { helperPath, type, rootIdentity }: WindowsPrivateChildOptions,
): Readonly<WindowsPrivateChildIdentity> {
  if ((type !== "directory" && type !== "file") || !rootIdentity?.ownerSid)
    throw failure();
  const value = inspect(`inspect-child-${type}`, path, helperPath);
  if (value.principalSid !== rootIdentity.ownerSid) throw failure();
  return value;
}
