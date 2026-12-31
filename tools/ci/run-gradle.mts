// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { isUtf8 } from 'node:buffer';
import { spawn, spawnSync } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { accessSync, appendFileSync, constants as fsConstants, createWriteStream, lstatSync, mkdirSync, readFileSync, realpathSync, writeFileSync } from 'node:fs';
import { constants } from 'node:os';
import { isAbsolute, join, relative, sep } from 'node:path';
import { finished } from 'node:stream/promises';
import { isDeepStrictEqual } from 'node:util';
import { expandDiagnosticExceptions } from './bazel-diagnostics.mts';
import type { DiagnosticException } from './bazel-diagnostics.mts';
import { checkGradleDiagnostics, loadNativeDiagnosticPolicy, readWrapperGradleVersion, renderSummary } from './check-gradle-diagnostics.mts';
import type { GradleInvocationContext, GradleLogMetadata } from './check-gradle-diagnostics.mts';
import { prepareNativeProvisioning, verifyNativeProvisioning } from './native-provisioning.mts';
import type { NativeProvisioningPlan } from './native-provisioning.mts';
import { effectiveGradleJvmArgs, gradleMemoryPlan, gradleMemoryObservationProfile } from './gradle-memory-options.mts';
import type { GradleMemoryPlan } from './gradle-memory-options.mts';
import { gradleLaunch } from './gradle-launch.mts';
import { startGradleMemoryProbe } from './gradle-memory-probe.mts';
import type { GradleMemoryProbeHandle, GradleMemoryProbeReport } from './gradle-memory-probe.mts';
import { readEvidenceBytes, readEvidenceText } from './read-evidence.mts';

interface ParsedWrapperArgs {
  reportRoot: string;
  producer: string;
  nativeTarget: string | undefined;
  gradleArgs: string[];
}

interface CaptureStatus {
  commandExitCode: number;
  captureExitCode: number;
  commandSignal: NodeJS.Signals | null;
}

const errorMessage = (error: unknown): string => (error instanceof Error ? error.message : String(error));

function parseArgs(args: readonly string[]): ParsedWrapperArgs {
  const options: Record<string, string | undefined> = {};
  let index = 0;
  while (['--report-root', '--producer', '--native-provisioning'].includes(args[index])) {
    const key = args[index];
    if (Object.hasOwn(options, key) || !args[index + 1] || args[index + 1].startsWith('--')) throw new Error('Missing or duplicate Gradle wrapper option');
    options[key] = args[index + 1];
    index += 2;
  }
  const reportRoot = options['--report-root'];
  const producer = options['--producer'];
  if (!reportRoot || !producer || !/^[a-z0-9][a-z0-9-]{0,79}$/.test(producer) || index === args.length) {
    throw new Error('Usage: run-gradle.mts --report-root DIR --producer NAME GRADLE_ARGS...');
  }
  if (args.slice(index).includes('--native-provisioning')) throw new Error('Native provisioning option must precede Gradle arguments');
  if (options['--native-provisioning'] && args.slice(index).some(arg => /^-P(?:konan\.data\.dir|kotlin\.native\.home)(?:=|$)/.test(arg))) {
    throw new Error('Native provisioning cannot override its data directory or home');
  }
  return { reportRoot, producer, nativeTarget: options['--native-provisioning'], gradleArgs: args.slice(index) };
}

function git(args: readonly string[]): string {
  const result = spawnSync('git', args, { encoding: 'utf8' });
  if (result.status !== 0) throw new Error('Cannot determine checkout identity');
  return result.stdout.trim();
}

function createContext(invocationId: string): GradleInvocationContext {
  const testedSha = git(['rev-parse', 'HEAD']);
  if (process.env.GITHUB_SHA && process.env.GITHUB_SHA !== testedSha) throw new Error('GitHub tested SHA does not match checkout HEAD');
  if (process.env.GITHUB_ACTIONS === 'true') {
    for (const field of ['GITHUB_SHA', 'GITHUB_EVENT_PATH', 'GITHUB_RUN_ID', 'GITHUB_RUN_ATTEMPT']) {
      if (!process.env[field]) throw new Error(`Missing ${field} for GitHub invocation`);
    }
  }
  let headSha: unknown = testedSha;
  if (process.env.GITHUB_EVENT_PATH) {
    let event: { pull_request?: { head?: { sha?: unknown } } };
    try {
      event = JSON.parse(readEvidenceText(process.env.GITHUB_EVENT_PATH, 4 * 1024 * 1024)) as {
        pull_request?: { head?: { sha?: unknown } };
      };
    } catch { throw new Error('Cannot read GitHub event JSON'); }
    if (event.pull_request) headSha = event.pull_request.head?.sha;
  }
  const runId = process.env.GITHUB_RUN_ID ?? `local-${invocationId}`;
  const attempt = process.env.GITHUB_RUN_ATTEMPT ?? '1';
  if (typeof headSha !== 'string' || !/^[a-f0-9]{40}$/.test(headSha) || !/^[a-f0-9]{40}$/.test(testedSha)) {
    throw new Error('Context requires full source and tested SHAs');
  }
  if (!/^[A-Za-z0-9_.:-]{1,200}$/.test(runId)) throw new Error('Context requires valid runId');
  if (!/^[1-9][0-9]*$/.test(attempt) || !Number.isSafeInteger(Number(attempt))) throw new Error('Context requires positive integer runAttempt');
  return { schemaVersion: 1, headSha, testedSha, runId, runAttempt: Number(attempt), invocationId, command: 'gradle' };
}

function memoryPrivateDirectory(reportRoot: string): string {
  try {
    const runnerTemp = process.env.RUNNER_TEMP;
    if (!runnerTemp || !isAbsolute(runnerTemp)) throw new Error();
    const temp = realpathSync(runnerTemp);
    const dir = join(temp, 'gvy-gradle-memory-private');
    const inside = (parent: string, child: string): boolean => {
      const suffix = relative(parent, child);
      return suffix === '' || (suffix !== '..' && !suffix.startsWith('..' + sep) && !isAbsolute(suffix));
    };
    const report = realpathSync(reportRoot);
    if (inside(realpathSync(process.cwd()), dir) || inside(report, dir) || inside(dir, report)) throw new Error();
    try { mkdirSync(dir, { mode: 0o700 }); }
    catch (error) {
      const code = error instanceof Error && 'code' in error ? error.code : undefined;
      if (code !== 'EEXIST') throw error;
    }
    const stat = lstatSync(dir);
    const uid = process.getuid?.();
    if (!stat.isDirectory() || stat.isSymbolicLink() || uid === undefined || stat.uid !== uid || (stat.mode & 0o777) !== 0o700 || realpathSync(dir) !== dir) throw new Error();
    accessSync(dir, fsConstants.W_OK | fsConstants.X_OK);
    return dir;
  } catch {
    // Filesystem errors may contain private paths. Keep them out of artifacts.
    throw new Error('Cannot prepare private owner-only daemon crash routing outside workspace and artifacts');
  }
}

async function capture(args: string[], dir: string, childEnv: NodeJS.ProcessEnv = {}): Promise<CaptureStatus> {
  const launch = gradleLaunch(args);
  let captureExitCode = 0;
  const streams = ['stdout.log', 'stderr.log', 'console.log'].map(name => createWriteStream(join(dir, name), { flags: 'wx' }));
  const settled = streams.map(stream => finished(stream).catch(() => { captureExitCode = 1; }));
  const child = spawn(launch.executable, launch.args, { stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, ...childEnv } });
  // Multiple pipe sinks preserve backpressure without retaining output in memory.
  child.stdout.pipe(streams[0]);
  child.stdout.pipe(streams[2], { end: false });
  child.stdout.pipe(process.stdout, { end: false });
  child.stderr.pipe(streams[1]);
  child.stderr.pipe(streams[2], { end: false });
  child.stderr.pipe(process.stderr, { end: false });
  let spawnFailed = false;
  child.on('error', () => { spawnFailed = true; });
  const interrupt = (): void => { child.kill('SIGINT'); };
  const terminate = (): void => { child.kill('SIGTERM'); };
  process.on('SIGINT', interrupt);
  process.on('SIGTERM', terminate);
  const status = await new Promise<{ code: number | null; signal: NodeJS.Signals | null }>(resolve =>
    child.on('close', (code, signal) => resolve({ code, signal })),
  );
  process.off('SIGINT', interrupt);
  process.off('SIGTERM', terminate);
  streams[2].end();
  await Promise.all(settled);
  const signalNumber = status.signal ? constants.signals[status.signal] : undefined;
  return {
    commandExitCode: spawnFailed ? 127 : status.code ?? 128 + (signalNumber ?? 0),
    captureExitCode, commandSignal: status.signal ?? null,
  };
}

async function main(args: readonly string[]): Promise<void> {
  const options = parseArgs(args);
  const invocationId = randomUUID();
  const dir = join(options.reportRoot, `${options.producer}-${invocationId}`);
  mkdirSync(dir, { recursive: true });
  let context: GradleInvocationContext | null = null;
  let worktreeDirty: boolean | null = null;
  let status: CaptureStatus = { commandExitCode: 2, captureExitCode: 0, commandSignal: null };
  let bytes: Buffer | undefined;
  let exceptions: DiagnosticException[] | undefined;
  let conditional: DiagnosticException[] | undefined;
  let nativePlan: NativeProvisioningPlan | undefined;
  const memoryRequired = process.env.GVY_GRADLE_MEMORY_PROBE === 'true';
  const memoryPath = join(dir, 'memory.json');
  let memoryProbe: GradleMemoryProbeHandle | null = null;
  let memoryPlan: GradleMemoryPlan | null = null;
  let memoryOutcome: GradleMemoryProbeReport | null = null;
  let memoryReport: GradleLogMetadata | null = null;
  let memoryComplete = false;
  const errors: string[] = [];
  try {
    conditional = loadNativeDiagnosticPolicy();
    exceptions = [...expandDiagnosticExceptions(JSON.parse(readFileSync(new URL('./gradle-diagnostics.json', import.meta.url), 'utf8'))), ...conditional];
    // The standalone JetBrains build's root project is also labelled `:`, so its project-keyed debt must not be
    // accepted for main Gradle producers. Its Kotlin plugin call sites use emitter keys and match the main ledger.
    if (options.producer === 'jetbrains') {
      exceptions.push(...expandDiagnosticExceptions(JSON.parse(readFileSync(new URL('./gradle-jetbrains-diagnostics.json', import.meta.url), 'utf8'))));
    }
    context = createContext(invocationId);
    writeFileSync(join(dir, 'context.json'), `${JSON.stringify(context, null, 2)}\n`, { flag: 'wx' });
    worktreeDirty = Boolean(git(['status', '--porcelain', '--untracked-files=normal']));
    const gradleArgs = [...options.gradleArgs];
    if (options.nativeTarget) {
      if (memoryRequired || process.env.GVY_GRADLE_MEMORY_PROFILE !== undefined) {
        throw new Error('Native provisioning does not support numeric memory observation');
      }
      nativePlan = prepareNativeProvisioning({ context, producer: options.producer, target: options.nativeTarget,
        sourceRoot: process.cwd(), runnerTemp: process.env.RUNNER_TEMP, producerDir: dir, invocationId });
      gradleArgs.push(...nativePlan.gradleArgs);
    }
    if (!['true', 'false', undefined].includes(process.env.GVY_GRADLE_MEMORY_PROBE)) throw new Error('Invalid memory observation opt-in');
    const memoryProfile = gradleMemoryObservationProfile(process.env.GVY_GRADLE_MEMORY_PROFILE);
    if (process.env.GVY_GRADLE_MEMORY_PROFILE !== undefined && !memoryRequired) {
      throw new Error('Memory observation profile requires probe opt-in');
    }
    if (memoryRequired) {
      if (process.platform !== 'linux' || process.env.GITHUB_ACTIONS !== 'true' || process.env.RUNNER_OS !== 'Linux' || process.env.RUNNER_ENVIRONMENT !== 'github-hosted') {
        throw new Error('Required memory observation needs a Linux GitHub-hosted runner');
      }
      if (['JDK_JAVA_OPTIONS', 'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS'].some(key => /-XX:[+-]?ErrorFile/.test(process.env[key] ?? ''))) {
        throw new Error('Memory observation cannot use an inherited ErrorFile override');
      }
      const properties = readEvidenceText(join(process.cwd(), 'gradle.properties'), 64 * 1024);
      memoryPlan = gradleMemoryPlan({ context, producer: options.producer, job: process.env.GITHUB_JOB,
        jvmArgs: effectiveGradleJvmArgs(gradleArgs, properties), privateDirectory: memoryPrivateDirectory(options.reportRoot) });
      // Private crash-file routing proves ownership without changing memory/GC limits.
      gradleArgs.push('-Dorg.gradle.jvmargs=' + memoryPlan.jvmArgs);
      memoryProbe = startGradleMemoryProbe({ ...memoryProfile, ownerArgument: memoryPlan.ownerArgument, identity: memoryPlan.identity,
        reportPath: memoryPath });
    }
    status = await capture([...gradleArgs, '--console=plain', '--warning-mode=all', '-Dorg.gradle.deprecation.trace=true'], dir, nativePlan?.childEnv);
    // Oversize logs stay intact as artifacts; evidence fails instead of truncating.
    bytes = readEvidenceBytes(join(dir, 'console.log'), 128 * 1024 * 1024);
  } catch (error) { errors.push(errorMessage(error)); }
  finally {
    if (memoryProbe) {
      try { memoryOutcome = await memoryProbe.stop(); }
      catch { errors.push('Gradle memory observation failed'); }
    }
  }
  if (memoryRequired && memoryPlan && memoryOutcome) {
    try {
      const reportBytes = readEvidenceBytes(memoryPath, 256 * 1024);
      if (!isUtf8(reportBytes)) throw new Error('Invalid memory report encoding');
      const report = JSON.parse(reportBytes.toString('utf8')) as {
        schemaVersion?: unknown;
        identity?: unknown;
        complete?: unknown;
      };
      if (report.schemaVersion !== 1 || !isDeepStrictEqual(report.identity, memoryPlan.identity) ||
          typeof report.complete !== 'boolean' || report.complete !== memoryOutcome.complete) throw new Error('Invalid memory report identity');
      memoryReport = { bytes: reportBytes.length, sha256: createHash('sha256').update(reportBytes).digest('hex') };
      memoryComplete = report.complete;
    } catch { errors.push('Gradle memory evidence is missing, malformed or mismatched'); }
  }
  if (memoryRequired && !memoryComplete) errors.push('Required Gradle memory observation is incomplete');
  const gradleVersion = readWrapperGradleVersion(process.cwd());
  if (!gradleVersion) errors.push('Cannot determine Gradle version from gradle/wrapper/gradle-wrapper.properties');
  const result = checkGradleDiagnostics({
    log: bytes?.toString('utf8'), exceptions,
    commandExitCode: status.commandExitCode, captureExitCode: status.captureExitCode,
    gradleVersion, encodingValid: bytes ? isUtf8(bytes) : false,
  });
  Object.assign(result, {
    producer: options.producer, context, worktreeDirty, commandSignal: status.commandSignal,
    log: bytes ? { bytes: bytes.length, sha256: createHash('sha256').update(bytes).digest('hex') } : null,
  });
  if (memoryRequired) result.memoryProbe = { schemaVersion: 1, required: true, complete: memoryComplete, report: memoryReport };
  result.errors.push(...errors);
  result.ok &&= errors.length === 0 && context !== null;
  result.complete &&= errors.length === 0 && context !== null;
  if (options.nativeTarget) {
    try {
      if (!nativePlan || !conditional) throw new Error('Native provisioning preparation unavailable');
      const proof = verifyNativeProvisioning({ plan: nativePlan, context, producer: options.producer, rawBytes: bytes, preliminaryDiagnostics: result });
      const admitted = proof.eligibleDiagnostics.map(diagnostic => {
        const entry = conditional.find(item => item.diagnostic === diagnostic);
        if (!entry || !result.unexpected.includes(diagnostic)) throw new Error('Native diagnostic policy mismatch');
        return entry;
      });
      const proofBytes = readEvidenceBytes(join(dir, 'native-provisioning-verification.json'), 2 * 1024 * 1024);
      const unexpected = result.unexpected.filter(value => !proof.eligibleDiagnostics.includes(value));
      const nativeProvisioning = { schemaVersion: 1 as const, required: true, complete: true,
        preflightSha256: nativePlan.preflightSha256, preliminaryDiagnosticsSha256: proof.preliminaryDiagnosticsSha256,
        proofSha256: createHash('sha256').update(proofBytes).digest('hex') };
      const candidate = { ...result, unexpected, accepted: [...result.accepted, ...admitted], nativeProvisioning,
        ok: result.complete && result.commandExitCode === 0 && result.captureExitCode === 0 && result.errors.length === 0 && unexpected.length === 0 };
      const candidateBytes = Buffer.from(`${JSON.stringify(candidate, null, 2)}\n`);
      writeFileSync(join(dir, 'native-provisioning-final-verdict.json'), `${JSON.stringify({ schemaVersion: 1,
        diagnosticsSha256: createHash('sha256').update(candidateBytes).digest('hex'), proofSha256: nativeProvisioning.proofSha256 }, null, 2)}\n`, { flag: 'wx', mode: 0o400 });
      Object.assign(result, candidate);
    } catch (error) {
      result.errors.push(`Native provisioning proof failed: ${errorMessage(error)}`);
      result.ok = false;
      result.complete = false;
      result.nativeProvisioning = { schemaVersion: 1, required: true, complete: false,
        preflightSha256: nativePlan?.preflightSha256 ?? null, preliminaryDiagnosticsSha256: null, proofSha256: null };
    }
  }
  writeFileSync(join(dir, 'raw.log'), bytes ?? '');
  const summary = renderSummary(result);
  const resultBytes = Buffer.from(`${JSON.stringify(result, null, 2)}\n`);
  writeFileSync(join(dir, 'diagnostics.json'), resultBytes);
  writeFileSync(join(dir, 'summary.json'), resultBytes);
  writeFileSync(join(dir, 'summary.md'), summary);
  if (process.env.GITHUB_STEP_SUMMARY) appendFileSync(process.env.GITHUB_STEP_SUMMARY, summary);
  console.log(`Gradle evidence ${result.ok ? 'passed' : 'failed'}: ${dir}`);
  process.exitCode = status.commandExitCode !== 0 ? status.commandExitCode : result.ok ? 0 : 1;
}

try { await main(process.argv.slice(2)); }
catch (error) { console.error(errorMessage(error)); process.exitCode = 2; }
