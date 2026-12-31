// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { createHash } from 'node:crypto';
import { writeFileSync } from 'node:fs';
import { spawn, execFileSync } from 'node:child_process';
import { readFile, writeFile, mkdir, mkdtemp, rm, copyFile, open, statfs } from 'node:fs/promises';
import { resolve, join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

export type OracleProfile = 'current' | 'legacy';

export interface CapturedInput {
  bytes: Buffer;
  sha256: string;
}

export interface PluginDependency {
  id: string;
  minimumVersion: string;
  optional: boolean;
}

export interface PluginManifest {
  id: string | undefined;
  version: string | undefined;
  requiredCore: string | undefined;
  dependencies: PluginDependency[];
}

export interface PackagedPlugin extends PluginManifest {
  member: string;
  sha256: string;
}

export interface CoreArtifact {
  version: string;
  file: string;
  url: string;
  sha256: string;
  packagedPlugins?: PackagedPlugin[];
}

export interface PluginArtifact {
  id: string;
  version: string;
  requiredCore: string;
  file: string;
  url: string;
  sha256: string;
  dependencies: PluginDependency[];
}

export interface RootPin {
  id: string;
  version: string;
  sha256: string;
}

export interface RootsProfile {
  core: {
    version: string;
    sha256: string;
  };
  converterRevision: string;
  roots: RootPin[];
  latest: boolean;
  overrides: RootPin[];
}

export interface RootsFile {
  schemaVersion: number;
  tool: {
    version: string;
    file: string;
    sha256: string;
    url: string;
    revision: string;
  };
  profiles: Record<OracleProfile, RootsProfile>;
}

export interface OracleLock {
  schemaVersion: 1;
  profile: OracleProfile;
  core: CoreArtifact;
  plugins: PluginArtifact[];
  converterRevision?: string;
  resolver?: unknown;
  roots?: RootPin[];
}

export interface VerifiedArtifactIdentity {
  readonly file: string;
  readonly url: string;
  readonly sha256: string;
}

export interface RunProcessOptions {
  timeout?: number;
  env?: NodeJS.ProcessEnv;
  log?: string;
  signal?: AbortSignal;
  guard?: () => void | Promise<void>;
  cwd?: string;
}

export interface RetainableError extends Error {
  retainHome?: boolean;
}

interface ProcessReceipt {
  pid: number | undefined;
  pgid: number | undefined;
  startedAt: string;
  command: string;
  args: string[];
  timeout: number | undefined;
  cwd: string;
}

interface ControlCase {
  id: string;
  file: string;
  expected: string;
}

interface ControlFixture extends ControlCase {
  source: string;
  sha256: string;
}

interface OracleRunResult {
  ok: boolean;
  core: string;
  results: Array<{ id: string; sha256: string; actual: string }>;
  socketChecks?: Array<{ internetSockets: number }>;
  plugins: Array<{ id: string; version: string }>;
  [key: string]: unknown;
}

export interface OracleReport extends OracleRunResult {
  inspectorSha256: string;
  lockSha256: string;
  initSha256: string;
  configSha256: string;
  controlsSha256: string;
  cleanup: string;
}

export function isOracleProfile(value: string): value is OracleProfile {
  return value === 'current' || value === 'legacy';
}

export function isNodeError(error: unknown): error is NodeJS.ErrnoException {
  return error instanceof Error;
}

export function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

export const directory = dirname(fileURLToPath(import.meta.url));
export const digest = (bytes: string | NodeJS.ArrayBufferView): string => createHash('sha256').update(bytes).digest('hex');
export async function json<T = unknown>(file: string): Promise<T> {
  return JSON.parse(await readFile(file, 'utf8')) as T;
}

export async function captureInput(file: string): Promise<CapturedInput> {
  const bytes = await readFile(file);
  return { bytes, sha256: digest(bytes) };
}

export async function stageInput(file: string, captured: CapturedInput): Promise<void> {
  await writeFile(file, captured.bytes, { mode: 0o600 });
  await verifyArtifact(file, captured.sha256);
}

export function parseLock(bytes: Buffer, profile: string): OracleLock {
  const lock: unknown = JSON.parse(bytes.toString('utf8'));
  if (!lock || typeof lock !== 'object' || (lock as Record<string, unknown>).profile !== profile) {
    throw Error('lock does not match requested profile: ' + profile);
  }
  validateLock(lock);
  return lock;
}

export function manifest(text: string): PluginManifest {
  const fields = Object.fromEntries(text.replace(/\r\n/g, '\n').replace(/\n /g, '').split('\n\n')[0]
    .split('\n').filter(Boolean).map(line => {
      const colon = line.indexOf(': ');
      if (colon < 1) throw Error('invalid manifest field');
      return [line.slice(0, colon), line.slice(colon + 2)] as const;
    }));
  const dependencies: PluginDependency[] = (fields['Plugin-Dependencies'] || '').split(',').filter(Boolean).map(entry => {
    const [identity, ...options] = entry.split(';');
    const [id, minimumVersion] = identity.split(':');
    if (!id || !minimumVersion || options.some(option => option !== 'resolution:=optional')) throw Error('invalid dependency');
    return { id, minimumVersion, optional: options.length === 1 };
  });
  return { id: fields['Short-Name'], version: fields['Plugin-Version'],
    requiredCore: fields['Jenkins-Version'] || fields['Hudson-Version'], dependencies };
}

export function archiveManifest(file: string): PluginManifest {
  return manifest(execFileSync('unzip', ['-p', file, 'META-INF/MANIFEST.MF'], { maxBuffer: 1024 * 1024 }).toString());
}

export async function verifyArtifact(file: string, sha256: string): Promise<Buffer> {
  let bytes: Buffer;
  try { bytes = await readFile(file); } catch { throw Error('oracle input unavailable: ' + file); }
  if (!/^[a-f0-9]{64}$/.test(sha256) || digest(bytes) !== sha256) throw Error('oracle input SHA-256 mismatch: ' + file);
  return bytes;
}

export function verifyGraph(plugins: ReadonlyArray<{ id: string; dependencies: readonly PluginDependency[] }>): void {
  const ids = new Set(plugins.map(plugin => plugin.id));
  if (ids.size !== plugins.length) throw Error('duplicate plugin identity');
  for (const plugin of plugins) {
    for (const dependency of plugin.dependencies) {
      if (!dependency.optional && !ids.has(dependency.id)) throw Error('missing mandatory dependency: ' + dependency.id);
    }
  }
}

export async function withHome<T>(parent: string, action: (home: string, signal: AbortSignal) => Promise<T>): Promise<T> {
  await mkdir(parent, { recursive: true, mode: 0o700 });
  const controller = new AbortController();
  const interrupted = (): void => controller.abort(Error('oracle interrupted'));
  process.once('SIGINT', interrupted);
  process.once('SIGTERM', interrupted);
  let home: string | undefined;
  let result!: T;
  let retainHome = false;
  try {
    home = await mkdtemp(join(parent, 'gvy-oracle-'));
    controller.signal.throwIfAborted();
    result = await action(home, controller.signal);
    controller.signal.throwIfAborted();
  } catch (error: unknown) {
    retainHome = error instanceof Error && (error as RetainableError).retainHome === true;
    if (retainHome && error instanceof Error) error.message += "; retained owned home: " + home;
    throw error;
  } finally {
    try { if (home && !retainHome) await rm(home, { recursive: true, force: true }); }
    finally {
      process.removeListener('SIGINT', interrupted);
      process.removeListener('SIGTERM', interrupted);
    }
  }
  controller.signal.throwIfAborted();
  return result;
}

// Own a process group and settle only after the complete group has drained.
export async function runProcess(command: string, args: string[], { timeout, env = process.env, log, signal, guard, cwd }: RunProcessOptions = {}): Promise<void> {
  signal?.throwIfAborted();
  await guard?.();
  signal?.throwIfAborted();
  const fd = log ? await open(log, 'wx', 0o600) : undefined;
  try {
    await new Promise<void>((resolvePromise, reject) => {
      const child = spawn(command, args, { env, cwd, detached: true, stdio: ['ignore', fd?.fd ?? 'ignore', fd?.fd ?? 'ignore'] });
      let failure: Error | undefined;
      let receipt: ProcessReceipt | undefined;
      let finishing = false;
      let settled = false;
      let termAt: number | undefined;
      let killAt: number | undefined;
      let drained = !child.pid;

      const groupExists = (): boolean => {
        if (drained || !child.pid) return false;
        try { process.kill(-child.pid, 0); return true; }
        catch (error: unknown) {
          if (!isNodeError(error) || error.code !== 'ESRCH') throw error;
          drained = true;
          return false;
        }
      };
      const send = (signalName: NodeJS.Signals): void => {
        if (!groupExists() || !child.pid) return;
        try { process.kill(-child.pid, signalName); }
        catch (error: unknown) { if (!isNodeError(error) || error.code !== 'ESRCH') throw error; drained = true; }
      };
      const terminate = (reason: string): void => {
        if (settled) return;
        failure ||= Error(reason);
        if (termAt === undefined) {
          termAt = Date.now();
          try { send('SIGTERM'); } catch (error: unknown) { failure = error instanceof Error ? error : Error(String(error)); }
        }
      };
      const onSignal = (): void => terminate('oracle interrupted');
      signal?.addEventListener('abort', onSignal, { once: true });
      if (signal?.aborted) onSignal();
      process.once('SIGINT', onSignal);
      process.once('SIGTERM', onSignal);
      const timer = setTimeout(() => terminate('oracle process timed out'), timeout ?? 180000);
      const monitor = setInterval(() => {
        if (termAt !== undefined && killAt === undefined && Date.now() - termAt >= 3000) {
          killAt = Date.now();
          try { send('SIGKILL'); } catch (error: unknown) { failure = error instanceof Error ? error : Error(String(error)); }
        }
      }, 50);
      const guardTimer = guard ? setInterval(() => {
        Promise.resolve().then(guard).catch((error: unknown) => terminate(errorMessage(error)));
      }, 1000) : undefined;
      child.once('spawn', () => {
        receipt = { pid: child.pid, pgid: child.pid, startedAt: new Date().toISOString(), command, args, timeout, cwd: cwd ?? process.cwd() };
        if (log) {
          try { writeFileSync(log + '.process.json', JSON.stringify(receipt, null, 2) + '\n', { mode: 0o600 }); }
          catch (error: unknown) { terminate('cannot record owned process: ' + errorMessage(error)); }
        }
      });
      const finish = async (error?: Error): Promise<void> => {
        if (finishing) return;
        finishing = true;
        failure ||= error;
        try {
          if (groupExists()) terminate('oracle leader exited with live descendants');
          while (groupExists()) {
            if (killAt !== undefined && Date.now() - killAt >= 3000) {
              throw Error('owned process group did not drain: ' + child.pid);
            }
            await new Promise<void>(resolveDelay => setTimeout(resolveDelay, 50));
          }
        } catch (drainError: unknown) {
          const retained: RetainableError = drainError instanceof Error ? drainError : Error(String(drainError));
          retained.retainHome = true;
          failure = retained;
        }
        settled = true;
        clearTimeout(timer);
        clearInterval(monitor);
        clearInterval(guardTimer);
        signal?.removeEventListener('abort', onSignal);
        process.removeListener('SIGINT', onSignal);
        process.removeListener('SIGTERM', onSignal);
        if (log && receipt) {
          try {
            writeFileSync(log + '.process.json', JSON.stringify({
              ...receipt, endedAt: new Date().toISOString(), groupDrained: drained, ok: !failure,
            }, null, 2) + '\n', { mode: 0o600 });
          } catch (receiptError: unknown) {
            failure ||= receiptError instanceof Error ? receiptError : Error(String(receiptError));
          }
        }
        if (failure) reject(failure); else resolvePromise();
      };
      child.once('error', error => { void finish(Error('oracle executable unavailable: ' + error.message)); });
      child.once('close', (code, exitSignal) => {
        void finish(code === 0 ? undefined : Error('oracle process exit ' + code + ' signal ' + exitSignal));
      });
    });
  } finally { await fd?.close(); }
}

export async function diskGuard(...paths: string[]): Promise<void> {
  for (const path of paths) {
    const space = await statfs(path);
    if (space.bavail * space.bsize < 4 * 1024 ** 3) throw Error('oracle needs at least 4 GiB free: ' + path);
  }
}

export function artifactIdentity(artifact: unknown): VerifiedArtifactIdentity {
  if (!artifact || typeof artifact !== 'object' || Array.isArray(artifact)) throw Error('invalid artifact metadata');
  const { id, version, file, url, sha256 } = artifact as Record<string, unknown>;
  let expectedFile: string;
  let expectedUrl: string;
  if (id !== undefined) {
    if (typeof id !== 'string' || typeof version !== 'string' || !/^[a-z0-9][a-z0-9-]*$/.test(id) || !/^[a-zA-Z0-9][a-zA-Z0-9._+-]{0,127}$/.test(version)) throw Error('invalid plugin identity');
    expectedFile = id + '-' + version + '.hpi';
    expectedUrl = 'https://updates.jenkins.io/download/plugins/' + id + '/' + version + '/' + id + '.hpi';
  } else {
    if (typeof version !== 'string' || !/^\d+(\.\d+)+$/.test(version)) throw Error('invalid core identity');
    expectedFile = 'jenkins-' + version + '.war';
    expectedUrl = 'https://get.jenkins.io/war-stable/' + version + '/jenkins.war';
  }
  if (file !== expectedFile) throw Error('invalid artifact filename');
  if (url !== expectedUrl) throw Error('invalid artifact URL');
  if (typeof sha256 !== 'string' || !/^[a-f0-9]{64}$/.test(sha256)) throw Error('invalid artifact digest');
  return Object.freeze({ file: expectedFile, url: expectedUrl, sha256 });
}

export function validateLock(lock: unknown): asserts lock is OracleLock {
  if (!lock || typeof lock !== 'object' || Array.isArray(lock)) throw Error('unsupported oracle lock');
  const candidate = lock as Record<string, unknown>;
  if (candidate.schemaVersion !== 1 || typeof candidate.profile !== 'string' || !isOracleProfile(candidate.profile) || !Array.isArray(candidate.plugins) || !candidate.plugins.length) {
    throw Error('unsupported oracle lock');
  }
  const identity = /^[a-z0-9][a-z0-9-]*$/;
  const version = /^[a-zA-Z0-9][a-zA-Z0-9._+-]{0,127}$/;
  const validatedPlugins: PluginArtifact[] = [];
  for (const entry of candidate.plugins) {
    if (!entry || typeof entry !== 'object' || Array.isArray(entry)) throw Error('invalid plugin identity');
    const plugin = entry as Record<string, unknown>;
    if (typeof plugin.id !== 'string' || typeof plugin.version !== 'string' || typeof plugin.requiredCore !== 'string' ||
        !identity.test(plugin.id) || !version.test(plugin.version) || !/^\d+(\.\d+)+$/.test(plugin.requiredCore)) {
      throw Error('invalid plugin identity');
    }
    artifactIdentity(plugin);
    if (!Array.isArray(plugin.dependencies)) throw Error('invalid dependencies');
    for (const rawEdge of plugin.dependencies) {
      if (!rawEdge || typeof rawEdge !== 'object' || Array.isArray(rawEdge)) throw Error('invalid dependency');
      const edge = rawEdge as Record<string, unknown>;
      if (typeof edge.id !== 'string' || typeof edge.minimumVersion !== 'string' ||
          !identity.test(edge.id) || !version.test(edge.minimumVersion) || typeof edge.optional !== 'boolean') {
        throw Error('invalid dependency');
      }
    }
    validatedPlugins.push(plugin as unknown as PluginArtifact);
  }
  const core = candidate.core;
  if (!core || typeof core !== 'object' || Array.isArray(core)) throw Error('invalid core');
  const coreRecord = core as Record<string, unknown>;
  if (typeof coreRecord.version !== 'string' || !/^\d+(\.\d+)+$/.test(coreRecord.version) || coreRecord.file !== 'jenkins-' + coreRecord.version + '.war') {
    throw Error('invalid core');
  }
  artifactIdentity(coreRecord);
  verifyGraph(validatedPlugins);
}

export async function verifyInputs(lock: OracleLock, cache: string): Promise<void> {
  validateLock(lock);
  const target = (await json<RootsFile>(join(directory, 'roots.json'))).profiles[lock.profile];
  if (target.core.version !== lock.core.version || target.core.sha256 !== lock.core.sha256 ||
      target.converterRevision !== lock.converterRevision) throw Error('unapproved compatibility target');
  for (const root of [...target.roots, ...target.overrides]) {
    const plugin = lock.plugins.find(candidate => candidate.id === root.id);
    if (plugin?.version !== root.version || plugin.sha256 !== root.sha256) throw Error('unapproved root: ' + root.id);
  }
  for (const artifact of [lock.core, ...lock.plugins]) {
    if (!/^[a-zA-Z0-9._-]+$/.test(artifact.file)) throw Error('invalid artifact filename');
    await verifyArtifact(join(cache, artifact.file), artifact.sha256);
  }
  if (archiveManifest(join(cache, lock.core.file)).requiredCore !== lock.core.version) throw Error('core manifest mismatch');
  const manifestFields = ['id', 'version', 'requiredCore', 'dependencies'] as const;
  for (const plugin of lock.plugins) {
    const actual = archiveManifest(join(cache, plugin.file));
    for (const field of manifestFields) {
      if (JSON.stringify(actual[field]) !== JSON.stringify(plugin[field])) throw Error('manifest mismatch: ' + plugin.id + ' ' + field);
    }
  }
}

export function assertOracleHost(): void {
  if (process.platform === 'win32') throw Error('oracle requires Linux or macOS process groups');
  if (process.getuid?.() === 0) throw Error('oracle refuses root');
}

export async function oracle(profile: OracleProfile, cache: string, evidence: string, java: string): Promise<OracleReport> {
  assertOracleHost();
  const lockPath = join(directory, 'locks', profile + '.json');
  const lockInput = await captureInput(lockPath);
  const lock = parseLock(lockInput.bytes, profile);
  const initInput = await captureInput(join(directory, 'validate.groovy'));
  const inspectorInput = await captureInput(join(directory, 'inspect-sockets.mts'));
  const configInput = await captureInput(join(directory, 'config.xml'));
  await verifyInputs(lock, cache);
  await mkdir(evidence, { recursive: true, mode: 0o700 });
  await diskGuard(cache, evidence);
  const controlsInput = await captureInput(join(directory, 'controls.json'));
  const cases = JSON.parse(controlsInput.bytes.toString('utf8')) as ControlCase[];
  const fixtures: ControlFixture[] = [];
  for (const control of cases) {
    if (!/^[a-z-]+\.Jenkinsfile$/.test(control.file)) throw Error('invalid control filename');
    const source = await readFile(join(directory, 'fixtures', control.file), 'utf8');
    fixtures.push({ ...control, source, sha256: digest(source) });
  }
  const report = await withHome(join(evidence, 'homes'), async (home, signal): Promise<OracleReport> => {
    await mkdir(join(home, 'tmp'));
    await mkdir(join(home, 'plugins'));
    await mkdir(join(home, 'init.groovy.d'));
    const war = join(home, 'jenkins.war');
    await copyFile(join(cache, lock.core.file), war);
    await verifyArtifact(war, lock.core.sha256);
    for (const plugin of lock.plugins) {
      signal.throwIfAborted();
      const installed = join(home, 'plugins', plugin.id + '.jpi');
      await copyFile(join(cache, plugin.file), installed);
      await verifyArtifact(installed, plugin.sha256);
    }
    await stageInput(join(home, 'init.groovy.d', 'validate.groovy'), initInput);
    await stageInput(join(home, 'config.xml'), configInput);
    await stageInput(join(home, 'inspect-sockets.mts'), inspectorInput);
    await writeFile(join(home, 'request.json'), JSON.stringify({ lock, fixtures, node: process.execPath }), { mode: 0o600 });
    const cleanEnv = {
      PATH: process.env.PATH, LANG: 'en_US.UTF-8', HOME: home, JENKINS_HOME: home,
      JAVA_HOME: dirname(dirname(java)), TMPDIR: home,
    };
    await runProcess(java, [
      '-Xmx1024m', '-XX:MaxMetaspaceSize=384m', '-Djava.awt.headless=true',
      '-Duser.home=' + home, '-Djava.io.tmpdir=' + join(home, 'tmp'),
      '-XX:ErrorFile=' + join(evidence, profile + '-crash-%p.log'), '-XX:-CreateCoredumpOnCrash',
      '-Djenkins.install.runSetupWizard=false', '-Dhudson.model.UpdateCenter.never=true',
      '-Dhudson.model.UsageStatistics.disabled=true',
      // Fresh-home tool catalogs have mtime zero: defer their default due time beyond this bounded run.
      '-Dhudson.model.DownloadService$Downloadable.defaultInterval=' + (Date.now() + 60 * 60 * 1000),
      '-Dhudson.cli.CLIAction.ALLOW_WEBSOCKET=false',
      '-jar', war, '--httpListenAddress=127.0.0.1', '--httpPort=-1',
      '--httpsListenAddress=127.0.0.1', '--httpsPort=-1', '--http2ListenAddress=127.0.0.1', '--http2Port=-1', '--controlPort=-1',
      '--webroot=' + join(home, 'war'), '--extractedFilesFolder=' + join(home, 'tmp'),
    ], { timeout: 240000, env: cleanEnv, cwd: home, log: join(evidence, profile + '.log'), signal, guard: () => diskGuard(cache, evidence) });
    const result = await json<OracleRunResult>(join(home, 'result.json'));
    if (!result.ok || result.core !== lock.core.version || result.results.length !== fixtures.length) throw Error('oracle failed: invalid result');
    for (const [index, fixture] of fixtures.entries()) {
      const resultCase = result.results[index];
      if (resultCase.id !== fixture.id || resultCase.sha256 !== fixture.sha256 || resultCase.actual !== fixture.expected) throw Error('oracle control mismatch: ' + fixture.id);
    }
    if (result.socketChecks?.length !== 2 || result.socketChecks.some(check => check.internetSockets !== 0)) throw Error('socket inspection missing');
    return { ...result, inspectorSha256: inspectorInput.sha256, lockSha256: lockInput.sha256, initSha256: initInput.sha256, configSha256: configInput.sha256, controlsSha256: controlsInput.sha256, cleanup: 'owned home removed' };
  });
  await writeFile(join(evidence, profile + '.json'), JSON.stringify(report, null, 2) + '\n', { flag: 'wx', mode: 0o600 });
  return report;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const [command, profile, cache, evidence, java] = process.argv.slice(2);
  try {
    if (command !== 'run' || !profile || !isOracleProfile(profile) || !cache || !evidence || !java) {
      throw Error('usage: node oracle.mts run current|legacy CACHE NEW-EVIDENCE-DIR JAVA');
    }
    const result = await oracle(profile, resolve(cache), resolve(evidence), resolve(java));
    console.log(JSON.stringify({ ok: result.ok, profile, controls: result.results.length, plugins: result.plugins.length, cleanup: result.cleanup }));
  } catch (error: unknown) { console.error(errorMessage(error)); process.exitCode = 1; }
}
