// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { isUtf8 } from 'node:buffer';
import { spawnSync } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { chmodSync, lstatSync, mkdtempSync, readdirSync, realpathSync, writeFileSync } from 'node:fs';
import type { Stats } from 'node:fs';
import { basename, dirname, isAbsolute, join, relative, resolve, sep } from 'node:path';
import { isDeepStrictEqual } from 'node:util';
import { collectDiagnostics } from './check-gradle-diagnostics.mts';
import type { GradleInvocationContext, GradleLogMetadata } from './check-gradle-diagnostics.mts';
import { readEvidenceBytes, readEvidenceText } from './read-evidence.mts';
import * as windowsPrivateRoot from './windows-private-root.mts';
import type { WindowsPrivateRootIdentity, WindowsPrivateRootOptions } from './windows-private-root.mts';

export type NativeTarget = 'linuxX64' | 'macosArm64' | 'mingwX64';

interface HostSpec {
  platform: 'linux' | 'darwin' | 'win32';
  arch: 'x64' | 'arm64';
  bundlePlatform: 'linux-x86_64' | 'macos-aarch64' | 'windows-x86_64';
  producer: 'launcher-linux-x64' | 'launcher-macos-arm64' | 'launcher-windows-x64';
}

export interface PosixFreshRoot {
  path: string;
  uid: number;
  device: string;
  inode: string;
}

export interface WindowsFreshRoot {
  path: string;
  identitySha256: string;
}

export type PublicFreshRoot = PosixFreshRoot | WindowsFreshRoot;

export interface NativeProvisioningPreflight {
  schemaVersion: 1;
  kind: 'native-provisioning-preflight';
  context: GradleInvocationContext;
  invocationId: string;
  target: NativeTarget;
  host: { platform: HostSpec['platform']; arch: HostSpec['arch'] };
  producer: HostSpec['producer'];
  kotlinVersion: string;
  preparedAt: string;
  freshRoot: PublicFreshRoot;
  konanDataDir: string;
  expectedBundleHome: string;
  initialKonanDataDirAbsent: true;
  contextSha256: string;
}

export interface NativeProvisioningPlan {
  schemaVersion: 1;
  context: GradleInvocationContext;
  invocationId: string;
  producer: HostSpec['producer'];
  target: NativeTarget;
  platform: HostSpec['platform'];
  arch: HostSpec['arch'];
  sourceRoot: string;
  runnerTemp: string;
  producerDir: string;
  preflight: NativeProvisioningPreflight;
  preflightPath: string;
  preflightSha256: string;
  childEnv: { KONAN_DATA_DIR: string };
  gradleArgs: string[];
}

export interface PrepareNativeProvisioningOptions {
  target: string;
  platform?: NodeJS.Platform | string;
  arch?: string;
  producer: string;
  runnerTemp: string | undefined;
  sourceRoot: string;
  producerDir: string;
  context: unknown;
  invocationId: string;
}

export interface NativeProvisioningIo {
  checkoutSha?: (sourceRoot: string) => string;
  windowsHelperPath?: string;
}

export interface VerifyNativeProvisioningInput {
  plan: NativeProvisioningPlan;
  context: unknown;
  producer: string;
  rawBytes: Buffer | undefined;
  preliminaryDiagnostics: unknown;
}

export interface CompilerFileEvidence {
  relativePath: string;
  bytes: number;
  sha256: string;
  executable?: boolean;
  executableBitRequired?: false;
}

export interface NativeProvisioningVerification {
  schemaVersion: 1;
  kind: 'native-provisioning-verification';
  ok: true;
  complete: true;
  context: GradleInvocationContext;
  invocationId: string;
  target: NativeTarget;
  producer: HostSpec['producer'];
  kotlinVersion: string;
  preflightSha256: string;
  freshRoot: PublicFreshRoot;
  konanDataDir: string;
  expectedBundleHome: string;
  marker: { relativePath: 'provisioned.ok'; bytes: number };
  compilerFiles: CompilerFileEvidence[];
  eligibleDiagnostics: string[];
  provisioningWarningCount: number;
  preliminaryDiagnosticsSha256: string;
  wrapper: {
    invocationId: string;
    complete: true;
    commandExitCode: 0;
    captureExitCode: 0;
    diagnosticGateOk: boolean;
    log: GradleLogMetadata;
    contextSha256: string;
  };
  limits: string[];
}

interface WindowsPrivatePlanState {
  readonly identity: Readonly<WindowsPrivateRootIdentity>;
  readonly options: Readonly<WindowsPrivateRootOptions>;
}

interface CheckedProvisioningOptions {
  context: GradleInvocationContext;
  host: HostSpec;
  target: NativeTarget;
  runnerTemp: string;
  sourceRoot: string;
  producerDir: string;
}

const KOTLIN_VERSION = '2.5.0';
const PREFLIGHT = 'native-provisioning-preflight.json';
const PRELIMINARY = 'native-provisioning-unapproved-diagnostics.json';
const VERIFICATION = 'native-provisioning-verification.json';
const UUID = /^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/;
const HOSTS: Record<NativeTarget, HostSpec> = {
  linuxX64: { platform: 'linux', arch: 'x64', bundlePlatform: 'linux-x86_64', producer: 'launcher-linux-x64' },
  macosArm64: { platform: 'darwin', arch: 'arm64', bundlePlatform: 'macos-aarch64', producer: 'launcher-macos-arm64' },
  mingwX64: { platform: 'win32', arch: 'x64', bundlePlatform: 'windows-x86_64', producer: 'launcher-windows-x64' },
};
const isNativeTarget = (value: string): value is NativeTarget => Object.hasOwn(HOSTS, value);
// Raw Windows security/file identities remain in process memory, bound to the exact held plan.
const privateWindowsPlans = new WeakMap<NativeProvisioningPlan, WindowsPrivatePlanState>();
const hash = (bytes: Buffer | string): string => createHash('sha256').update(bytes).digest('hex');
const record = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === 'object' && !Array.isArray(value);
const safePath = (value: unknown): value is string => typeof value === 'string' && value.length <= 4096 && isAbsolute(value) && !/[\x00-\x1f\x7f-\x9f\u2028\u2029]/.test(value);
const inside = (parent: string, child: string): boolean => {
  const suffix = relative(parent, child);
  return suffix === '' || (suffix !== '..' && !suffix.startsWith('..' + sep) && !isAbsolute(suffix));
};
const requireUid = (): number => {
  const uid = process.getuid?.();
  if (uid === undefined) throw new Error();
  return uid;
};

function immutableJson(path: string, value: unknown): void {
  writeFileSync(path, JSON.stringify(value, null, 2) + '\n', { flag: 'wx', mode: 0o400 });
  // Windows chmod's write bit maps to READONLY, not POSIX ownership or ACL protection.
  // No-replace + read-only + bound hashes are logical immutability, not protection from the same SID/admin.
  if (process.platform === 'win32') chmodSync(path, 0o444);
}

function identity(value: unknown, checkoutSha: string, invocationId: string): GradleInvocationContext {
  if (!record(value) || value.schemaVersion !== 1 || value.command !== 'gradle' ||
      !UUID.test(invocationId ?? '') || value.invocationId !== invocationId ||
      typeof value.headSha !== 'string' || !/^[a-f0-9]{40}$/.test(value.headSha) ||
      typeof value.testedSha !== 'string' || !/^[a-f0-9]{40}$/.test(value.testedSha) ||
      value.testedSha !== checkoutSha || typeof value.runId !== 'string' || !/^[1-9][0-9]{0,15}$/.test(value.runId) ||
      !Number.isSafeInteger(Number(value.runId)) || typeof value.runAttempt !== 'number' || !Number.isSafeInteger(value.runAttempt) || value.runAttempt < 1) throw new Error();
  return {
    schemaVersion: 1,
    headSha: value.headSha,
    testedSha: value.testedSha,
    runId: value.runId,
    runAttempt: value.runAttempt,
    invocationId,
    command: 'gradle',
  };
}

export function readPinnedKotlinVersion(text: unknown): string {
  try {
    if (typeof text !== 'string' || text.length > 64 * 1024 || text.includes('\0')) throw new Error();
    let inVersions = false;
    let sections = 0;
    const versions: (string | undefined)[] = [];
    for (const line of text.split(/\r?\n/)) {
      if (/^\s*\[/.test(line)) {
        inVersions = /^\s*\[versions\]\s*(?:#.*)?$/.test(line);
        if (inVersions) sections++;
      } else if (inVersions && /^\s*kotlin\s*=/.test(line)) versions.push(line.match(/^\s*kotlin\s*=\s*"([^"]+)"\s*(?:#.*)?$/)?.[1]);
    }
    if (sections !== 1 || versions.length !== 1 || versions[0] !== KOTLIN_VERSION) throw new Error();
    return versions[0];
  } catch { throw new Error('Invalid Native provisioning preparation'); }
}

function ownedDirectory(path: string, privateMode = false, windowsState: WindowsPrivatePlanState | null = null): Stats {
  const info = lstatSync(path);
  if (!info.isDirectory() || info.isSymbolicLink() || realpathSync(path) !== path) throw new Error();
  if (process.platform === 'win32') {
    if (privateMode) throw new Error(); // Root privacy is established by the native same-handle backend.
    if (windowsState) windowsPrivateRoot.inspectWindowsPrivateChild(path, { ...windowsState.options, type: 'directory', rootIdentity: windowsState.identity });
    return info; // Existing source/temp/producer directories are trusted CI inputs, not private roots.
  }
  if (info.uid !== requireUid() || (info.mode & 0o022) !== 0 ||
      (privateMode && (info.mode & 0o777) !== 0o700) || !Number.isSafeInteger(info.dev) || !Number.isSafeInteger(info.ino)) throw new Error();
  return info;
}

interface OwnedFileOptions {
  executable?: boolean;
  empty?: boolean;
  immutable?: boolean;
  windowsState?: WindowsPrivatePlanState | null;
}

function ownedFile(path: string, maxBytes: number, { executable = false, empty = false, immutable = false, windowsState = null }: OwnedFileOptions = {}): Stats {
  const info = lstatSync(path);
  if (!info.isFile() || info.isSymbolicLink() || info.nlink !== 1 || info.size > maxBytes || (!empty && info.size === 0)) throw new Error();
  if (process.platform === 'win32') {
    if (immutable && (info.mode & 0o222) !== 0) throw new Error(); // READONLY mapping only; not an ACL assertion.
    if (windowsState) {
      const native = windowsPrivateRoot.inspectWindowsPrivateChild(path, { ...windowsState.options, type: 'file', rootIdentity: windowsState.identity });
      const size = BigInt('0x' + native.sizeBytes);
      if (native.linkCount !== 1 || size > BigInt(maxBytes) || size !== BigInt(info.size)) throw new Error();
    }
    return info;
  }
  if (info.uid !== requireUid() || (info.mode & 0o022) !== 0 || (immutable && (info.mode & 0o777) !== 0o400) ||
      (executable && (info.mode & 0o100) === 0)) throw new Error();
  return info;
}

function windowsIdentityDigest(id: WindowsPrivateRootIdentity): string {
  return hash(JSON.stringify({ fileId: id.fileId, ownerSid: id.ownerSid, volumeSerial: id.volumeSerial }));
}

function freshRoot(checked: CheckedProvisioningOptions, io: NativeProvisioningIo): { publicIdentity: PublicFreshRoot; state: WindowsPrivatePlanState | null } {
  if (checked.host.platform !== 'win32') {
    const path = mkdtempSync(join(checked.runnerTemp, 'gvy-native-provisioning-'));
    const info = ownedDirectory(path, true);
    return { publicIdentity: { path, uid: info.uid, device: String(info.dev), inode: String(info.ino) }, state: null };
  }
  if (process.platform !== 'win32') throw new Error();
  const path = join(checked.runnerTemp, 'gvy-native-provisioning-' + randomUUID().replaceAll('-', ''));
  const options: WindowsPrivateRootOptions = { helperPath: io.windowsHelperPath ?? process.env.GVY_CI_PRIVATE_ROOT_HELPER };
  const rootIdentity = windowsPrivateRoot.createWindowsPrivateRoot(path, options);
  return {
    publicIdentity: { path, identitySha256: windowsIdentityDigest(rootIdentity) },
    state: Object.freeze({ identity: rootIdentity, options: Object.freeze(options) }),
  };
}

function readOwnedJson(path: string, maxBytes: number, immutable = false): unknown {
  ownedFile(path, maxBytes, { immutable });
  return JSON.parse(readEvidenceText(path, maxBytes));
}

function checkoutSha(sourceRoot: string): string {
  const result = spawnSync('git', ['-C', sourceRoot, 'rev-parse', 'HEAD'], { encoding: 'utf8', maxBuffer: 4096, timeout: 5000 });
  if (result.status !== 0) throw new Error();
  return result.stdout.trim();
}

function checkedOptions(options: PrepareNativeProvisioningOptions, io: NativeProvisioningIo): CheckedProvisioningOptions {
  if (!isNativeTarget(options.target)) throw new Error();
  const host = HOSTS[options.target];
  if (host.platform !== (options.platform ?? process.platform) || host.arch !== (options.arch ?? process.arch) || options.producer !== host.producer ||
      (host.platform !== 'win32' && (!Number.isInteger(process.getuid?.()) || requireUid() <= 0)) ||
      !safePath(options.runnerTemp) || !safePath(options.sourceRoot) || !safePath(options.producerDir)) throw new Error();
  if ([options.runnerTemp, options.sourceRoot, options.producerDir].some(path => lstatSync(path).isSymbolicLink())) throw new Error();
  const runnerTemp = realpathSync(options.runnerTemp);
  const sourceRoot = realpathSync(options.sourceRoot);
  const producerDir = realpathSync(options.producerDir);
  if (host.platform === 'win32' && [options.runnerTemp, options.sourceRoot].some(path => !path.isWellFormed() || realpathSync(path).toLowerCase() !== resolve(path).toLowerCase())) throw new Error();
  // Resolve the trusted runner root, but never allow a report path component to redirect its namespace.
  if (!inside(resolve(options.runnerTemp), resolve(options.producerDir)) ||
      producerDir !== join(runnerTemp, relative(resolve(options.runnerTemp), resolve(options.producerDir)))) throw new Error();
  for (const directory of [runnerTemp, sourceRoot, producerDir, dirname(producerDir), join(sourceRoot, 'gradle')]) ownedDirectory(directory);
  if (inside(sourceRoot, runnerTemp) || inside(runnerTemp, sourceRoot) || !inside(runnerTemp, producerDir) || dirname(producerDir) === runnerTemp ||
      inside(sourceRoot, producerDir) || basename(producerDir) !== `${host.producer}-${options.invocationId}`) throw new Error();
  const context = identity(options.context, (io.checkoutSha ?? checkoutSha)(sourceRoot), options.invocationId);
  const catalog = join(sourceRoot, 'gradle/libs.versions.toml');
  ownedFile(catalog, 64 * 1024);
  readPinnedKotlinVersion(readEvidenceText(catalog, 64 * 1024));
  const siblings = readdirSync(dirname(producerDir)).filter(name => name.startsWith(host.producer + '-'));
  if (siblings.length !== 1 || siblings[0] !== basename(producerDir)) throw new Error();
  return { context, host, target: options.target, runnerTemp, sourceRoot, producerDir };
}

/** Called by the wrapper before capture. Does not write a compiler, marker, or environment file. */
export function prepareNativeProvisioning(options: PrepareNativeProvisioningOptions, io: NativeProvisioningIo = {}): NativeProvisioningPlan {
  try {
    const checked = checkedOptions(options, io);
    if (!isDeepStrictEqual(readdirSync(checked.producerDir), ['context.json']) ||
        !isDeepStrictEqual(readOwnedJson(join(checked.producerDir, 'context.json'), 16 * 1024), checked.context)) throw new Error();
    const created = freshRoot(checked, io);
    const rootPath = created.publicIdentity.path;
    if (readdirSync(rootPath).length !== 0 || inside(dirname(checked.producerDir), rootPath)) throw new Error();
    const dataDir = join(rootPath, '.konan');
    const preflight: NativeProvisioningPreflight = {
      schemaVersion: 1, kind: 'native-provisioning-preflight', context: checked.context, invocationId: options.invocationId,
      target: checked.target, host: { platform: checked.host.platform, arch: checked.host.arch }, producer: checked.host.producer,
      kotlinVersion: KOTLIN_VERSION, preparedAt: new Date().toISOString(),
      freshRoot: created.publicIdentity,
      konanDataDir: dataDir, expectedBundleHome: join(dataDir, `kotlin-native-prebuilt-${checked.host.bundlePlatform}-${KOTLIN_VERSION}`),
      initialKonanDataDirAbsent: true,
      contextSha256: hash(readEvidenceBytes(join(checked.producerDir, 'context.json'), 16 * 1024)),
    };
    const preflightPath = join(checked.producerDir, PREFLIGHT);
    immutableJson(preflightPath, preflight);
    const plan: NativeProvisioningPlan = {
      schemaVersion: 1, context: checked.context, invocationId: options.invocationId, producer: checked.host.producer, target: checked.target,
      platform: checked.host.platform, arch: checked.host.arch, sourceRoot: checked.sourceRoot, runnerTemp: checked.runnerTemp, producerDir: checked.producerDir,
      preflight, preflightPath, preflightSha256: hash(readEvidenceBytes(preflightPath, 16 * 1024)),
      childEnv: { KONAN_DATA_DIR: dataDir }, gradleArgs: [`-Pkonan.data.dir=${dataDir}`],
    };
    if (created.state) privateWindowsPlans.set(plan, created.state);
    return plan;
  } catch { throw new Error('Invalid Native provisioning preparation'); }
}

function verifyPreflight(checked: CheckedProvisioningOptions, plan: NativeProvisioningPlan): NativeProvisioningPreflight {
  const path = join(checked.producerDir, PREFLIGHT);
  const preflight = readOwnedJson(path, 16 * 1024, true);
  if (!record(preflight) || plan.schemaVersion !== 1 || plan.preflightPath !== path || !/^[a-f0-9]{64}$/.test(plan.preflightSha256 ?? '') ||
      hash(readEvidenceBytes(path, 16 * 1024)) !== plan.preflightSha256 || !isDeepStrictEqual(plan.preflight, preflight) ||
      preflight.schemaVersion !== 1 || preflight.kind !== 'native-provisioning-preflight' || !isDeepStrictEqual(preflight.context, checked.context) ||
      preflight.invocationId !== checked.context.invocationId || preflight.target !== plan.target ||
      !isDeepStrictEqual(preflight.host, { platform: checked.host.platform, arch: checked.host.arch }) ||
      preflight.producer !== checked.host.producer || preflight.kotlinVersion !== KOTLIN_VERSION || preflight.initialKonanDataDirAbsent !== true ||
      !record(preflight.freshRoot) || !safePath(preflight.freshRoot.path) || dirname(preflight.freshRoot.path) !== checked.runnerTemp ||
      !(checked.host.platform === 'win32' ? /^gvy-native-provisioning-[a-f0-9]{32}$/ : /^gvy-native-provisioning-[A-Za-z0-9]{6}$/).test(basename(preflight.freshRoot.path)) ||
      typeof preflight.preparedAt !== 'string' || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$/.test(preflight.preparedAt)) throw new Error();
  const freshRootPath = preflight.freshRoot.path;
  const windowsState = privateWindowsPlans.get(plan) ?? null;
  if (checked.host.platform === 'win32') {
    if (!windowsState || Object.keys(preflight.freshRoot).sort().join(',') !== 'identitySha256,path') throw new Error();
    const actual = windowsPrivateRoot.verifyWindowsPrivateRoot(freshRootPath, windowsState.identity, windowsState.options);
    if (preflight.freshRoot.identitySha256 !== windowsIdentityDigest(actual)) throw new Error();
  } else {
    const root = ownedDirectory(freshRootPath, true);
    if (root.uid !== preflight.freshRoot.uid || String(root.dev) !== preflight.freshRoot.device || String(root.ino) !== preflight.freshRoot.inode) throw new Error();
  }
  const dataDir = join(freshRootPath, '.konan');
  const home = join(dataDir, `kotlin-native-prebuilt-${checked.host.bundlePlatform}-${KOTLIN_VERSION}`);
  if (!isDeepStrictEqual(plan.childEnv, { KONAN_DATA_DIR: dataDir }) || !isDeepStrictEqual(plan.gradleArgs, [`-Pkonan.data.dir=${dataDir}`]) ||
      preflight.konanDataDir !== dataDir || preflight.expectedBundleHome !== home || inside(dirname(checked.producerDir), freshRootPath)) throw new Error();
  for (const directory of [dataDir, home, join(home, 'bin'), join(home, 'konan'), join(home, 'konan', 'lib')]) ownedDirectory(directory, false, windowsState);
  const contextPath = join(checked.producerDir, 'context.json');
  if (!isDeepStrictEqual(readOwnedJson(contextPath, 16 * 1024), checked.context) ||
      hash(readEvidenceBytes(contextPath, 16 * 1024)) !== preflight.contextSha256) throw new Error();
  return preflight as unknown as NativeProvisioningPreflight;
}

interface VerifiedCapture {
  eligibleDiagnostics: string[];
  provisioningWarningCount: number;
  preliminaryDiagnosticsSha256: string;
  wrapper: NativeProvisioningVerification['wrapper'];
}

function verifyCapture(
  checked: CheckedProvisioningOptions,
  preflight: NativeProvisioningPreflight,
  rawBytes: Buffer | undefined,
  preliminaryDiagnostics: unknown,
): VerifiedCapture {
  if (!Buffer.isBuffer(rawBytes) || rawBytes.length === 0 || rawBytes.length > 128 * 1024 * 1024 || !isUtf8(rawBytes)) throw new Error();
  const consolePath = join(checked.producerDir, 'console.log');
  ownedFile(consolePath, 128 * 1024 * 1024);
  if (!readEvidenceBytes(consolePath, 128 * 1024 * 1024).equals(rawBytes)) throw new Error();
  const pendingBytes = Buffer.from(JSON.stringify(preliminaryDiagnostics, null, 2) + '\n');
  if (pendingBytes.length > 2 * 1024 * 1024) throw new Error();
  const report: unknown = JSON.parse(pendingBytes.toString('utf8'));
  immutableJson(join(checked.producerDir, PRELIMINARY), report);
  const raw = rawBytes.toString('utf8');
  const plainText = raw.replaceAll('\r\n', '\n');
  const markers = [...plainText.matchAll(/^BUILD (SUCCESSFUL|FAILED) in .+$/gm)];
  const expectedWarning = `Kotlin/Native bundle directory ${preflight.expectedBundleHome} is not empty. Native bundle files will be overwritten.`;
  const warnings = plainText.split('\n').filter(line => /Kotlin\/Native.*bundle.*directory|Native bundle files.*overwritten/i.test(line));
  if (warnings.length > 1 || warnings.some(line => line.trim() !== expectedWarning)) throw new Error();
  const eligibleDiagnostics = warnings.length ? [`[emitter kotlin-native bundle provisioning] Kotlin/Native bundle directory <konan>/kotlin-native-prebuilt-${checked.host.bundlePlatform}-${KOTLIN_VERSION} is not empty. Native bundle files will be overwritten.`] : [];
  const expectedLog: GradleLogMetadata = { bytes: rawBytes.length, sha256: hash(rawBytes) };
  if (!record(report) || report.schemaVersion !== 1 || report.producer !== checked.host.producer || !isDeepStrictEqual(report.context, checked.context) ||
      report.complete !== true || typeof report.ok !== 'boolean' || report.commandExitCode !== 0 || report.captureExitCode !== 0 || report.commandSignal !== null ||
      !Array.isArray(report.errors) || report.errors.length !== 0 || !isDeepStrictEqual(report.unexpected, eligibleDiagnostics) || report.ok !== (eligibleDiagnostics.length === 0) ||
      !isDeepStrictEqual(report.log, expectedLog) ||
      !isDeepStrictEqual(report.diagnostics, collectDiagnostics(raw, { rootDir: checked.sourceRoot })) ||
      !plainText.endsWith('\n') || /[\x00\x1b\r]/.test(plainText) || markers.length !== 1 || markers[0][1] !== 'SUCCESSFUL' ||
      /^> (?:Task|Configure project) /m.test(plainText.slice(markers[0].index + markers[0][0].length))) throw new Error();
  return {
    eligibleDiagnostics,
    provisioningWarningCount: warnings.length,
    preliminaryDiagnosticsSha256: hash(pendingBytes),
    wrapper: {
      invocationId: checked.context.invocationId,
      complete: true,
      commandExitCode: 0,
      captureExitCode: 0,
      diagnosticGateOk: report.ok,
      log: expectedLog,
      contextSha256: preflight.contextSha256,
    },
  };
}

/** Eligibility only: the parent still owns normal diagnostic evaluation and reviewed expiry metadata. */
export function verifyNativeProvisioning(
  { plan, context, producer, rawBytes, preliminaryDiagnostics }: VerifyNativeProvisioningInput,
  io: NativeProvisioningIo = {},
): NativeProvisioningVerification {
  try {
    const checked = checkedOptions(plan, io);
    if (!isDeepStrictEqual(context, checked.context) || producer !== checked.host.producer) throw new Error();
    const preflight = verifyPreflight(checked, plan);
    const observed = verifyCapture(checked, preflight, rawBytes, preliminaryDiagnostics);
    const home = preflight.expectedBundleHome;
    const windowsState = privateWindowsPlans.get(plan) ?? null;
    const marker = ownedFile(join(home, 'provisioned.ok'), 4096, { empty: true, windowsState });
    if (marker.size !== 0) throw new Error();
    const compilerSpecs: readonly [string, number, boolean][] = [
      [windowsState ? 'bin/konanc.bat' : 'bin/konanc', 256 * 1024, !windowsState],
      [windowsState ? 'bin/kotlinc-native.bat' : 'bin/kotlinc-native', 256 * 1024, !windowsState],
      ['konan/konan.properties', 128 * 1024, false],
      ['konan/lib/kotlin-native-compiler-embeddable.jar', 256 * 1024 * 1024, false],
    ];
    const compilerFiles: CompilerFileEvidence[] = compilerSpecs.map(([relativePath, limit, executable]) => {
      const path = join(home, relativePath);
      const info = ownedFile(path, limit, { executable, windowsState });
      return {
        relativePath,
        bytes: info.size,
        sha256: hash(readEvidenceBytes(path, limit)),
        ...(windowsState ? { executableBitRequired: false as const } : { executable }),
      };
    });
    if (windowsState) windowsPrivateRoot.verifyWindowsPrivateRoot(preflight.freshRoot.path, windowsState.identity, windowsState.options);
    const verification: NativeProvisioningVerification = {
      schemaVersion: 1, kind: 'native-provisioning-verification', ok: true, complete: true,
      context: checked.context, invocationId: checked.context.invocationId, target: plan.target, producer: checked.host.producer, kotlinVersion: KOTLIN_VERSION,
      preflightSha256: plan.preflightSha256, freshRoot: preflight.freshRoot, konanDataDir: preflight.konanDataDir, expectedBundleHome: home,
      marker: { relativePath: 'provisioned.ok', bytes: marker.size }, compilerFiles, ...observed,
      limits: ['A fresh private namespace proves containment, not observed lock-only contents at the copy boundary.',
        'Marker/compiler presence is functional evidence under trusted pinned KGP installation, not full compiler integrity.',
        'No diagnostic exception is adopted; native unit and real-JAR CLI/LSP tests remain required.',
        ...(windowsState ? ['Windows public receipts use exclusive creation, READONLY and hashes; the same SID or privileged actors can still replace them.',
          'Raw Windows SID and full file/volume identities stay only in the held invocation plan; public receipts contain a digest.'] : [])],
    };
    immutableJson(join(checked.producerDir, VERIFICATION), verification);
    return verification;
  } catch { throw new Error('Invalid Native provisioning evidence'); }
}
