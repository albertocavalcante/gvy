// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { spawn } from 'node:child_process';
import type { ChildProcessWithoutNullStreams } from 'node:child_process';
import { performance } from 'node:perf_hooks';
import { TextDecoder } from 'node:util';
import { classifyNativeFailure } from './diagnostics.mts';
import { classifyRustDiagnostics } from '../../../ci/check-rust-diagnostics.mts';

export type RustChannelState = 'empty' | 'clean' | 'diagnostics' | 'invalid';

export interface RustCapture {
  complete: boolean;
  stdout: RustChannelState;
  stderr: RustChannelState;
}

export interface RunCommandError extends Error {
  rustCapture?: RustCapture;
  nativeOutput?: string;
  nativeExitCode?: number | null;
}

export interface RunCommandOptions {
  cwd?: string;
  input?: string | Buffer;
  environment?: NodeJS.ProcessEnv;
  timeoutMs?: number;
  outputLimit?: number;
  signal?: AbortSignal;
  nativeProbe?: boolean;
  rustDiagnostics?: boolean;
}

function hasErrorCode(error: unknown, code: string): boolean {
  return typeof error === 'object' && error !== null && 'code' in error && error.code === code;
}

const incompleteRustCapture = (): RustCapture => ({ complete: false, stdout: 'empty', stderr: 'empty' });
const rustChannel = (bytes: Buffer): RustChannelState => {
  if (!bytes.length) return 'empty';
  let text: string;
  try { text = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes); }
  catch { return 'invalid'; }
  const result = classifyRustDiagnostics(text);
  return !result.valid ? 'invalid' : result.ok ? 'clean' : 'diagnostics';
};

/** Own one POSIX process group; detached sessions and blocked OS calls remain outside containment. */
export function runCommand(
  executable: string,
  args: readonly string[],
  { cwd, input, environment = process.env, timeoutMs = 300000, outputLimit = 4 * 1024 * 1024, signal, nativeProbe = false, rustDiagnostics = false }: RunCommandOptions = {},
): Promise<string> {
  const earlyFailure = (code: string): Promise<never> =>
    Promise.reject(Object.assign(new Error(code) as RunCommandError, rustDiagnostics === true ? { rustCapture: incompleteRustCapture() } : {}));
  if (!['darwin', 'linux'].includes(process.platform)) return earlyFailure('NATIVE_COMMAND_PLATFORM_UNSUPPORTED');
  if (typeof nativeProbe !== 'boolean' || typeof rustDiagnostics !== 'boolean' || (nativeProbe && rustDiagnostics) || !Number.isSafeInteger(timeoutMs) || timeoutMs <= 0 || timeoutMs > 300000 || !Number.isSafeInteger(outputLimit) || outputLimit <= 0 || outputLimit > 4 * 1024 * 1024 || (input !== undefined && Buffer.byteLength(input) > 64 * 1024)) return earlyFailure('NATIVE_COMMAND_OPTIONS_INVALID');
  if (signal?.aborted) return earlyFailure('NATIVE_COMMAND_ABORTED');
  return new Promise<string>((resolve, reject) => {
    let child: ChildProcessWithoutNullStreams | undefined;
    let finished = false;
    let exited = false;
    let exitCode: number | null | undefined;
    let closed = false;
    let failure: string | undefined;
    let size = 0;
    let cleanupTimer: NodeJS.Timeout | undefined;
    let cleanupDeadline: number | undefined;
    let terminationRequested = false;
    let captureInterrupted = false;
    const stdout: Buffer[] = [];
    const stderr: Buffer[] = [];
    const group = (): 'gone' | 'alive' | 'unknown' => {
      if (child?.pid === undefined) return 'gone';
      try { process.kill(-child.pid, 0); return 'alive'; } catch (error: unknown) { return hasErrorCode(error, 'ESRCH') ? 'gone' : 'unknown'; }
    };
    const finish = (code?: string): void => {
      if (finished) return;
      finished = true;
      clearTimeout(timer);
      clearTimeout(cleanupTimer);
      signal?.removeEventListener('abort', abort);
      child?.stdin?.destroy(); child?.stdout?.destroy(); child?.stderr?.destroy();
      let rustCapture: RustCapture | undefined;
      if (rustDiagnostics) {
        const complete = child?.pid !== undefined && exited && closed && Number.isInteger(exitCode) && !captureInterrupted && (code === undefined || code === 'NATIVE_COMMAND_FAILED');
        // Classify observed bytes even on failure; only drained, uninterrupted streams certify complete capture.
        rustCapture = { complete, stdout: rustChannel(Buffer.concat(stdout)), stderr: rustChannel(Buffer.concat(stderr)) };
        if (!code) {
          if (!complete || [rustCapture.stdout, rustCapture.stderr].includes('invalid')) code = 'NATIVE_RUST_CAPTURE_INVALID';
          else if ([rustCapture.stdout, rustCapture.stderr].includes('diagnostics')) code = 'NATIVE_RUST_DIAGNOSTICS';
          else if (rustCapture.stdout === 'empty' && rustCapture.stderr === 'empty') code = 'NATIVE_RUST_CAPTURE_EMPTY';
        }
      }
      if (code) {
        const safeCode = nativeProbe && code === 'NATIVE_COMMAND_FAILED' ? classifyNativeFailure(Buffer.concat(stderr).toString('utf8')) : code;
        const error: RunCommandError = new Error(safeCode);
        if (rustDiagnostics) error.rustCapture = rustCapture;
        // Private bounded stdout is consumed only by the rejection verifier; raw stderr never leaves this helper.
        if (nativeProbe && code === 'NATIVE_COMMAND_FAILED' && safeCode !== 'NATIVE_PROBE_FAILED') {
          error.nativeOutput = Buffer.concat(stdout).toString('utf8');
          error.nativeExitCode = exitCode;
        }
        reject(error);
      } else resolve(Buffer.concat(stdout).toString('utf8'));
    };
    const reconcile = (): void => {
      if (finished) return;
      if (exited && closed && group() === 'gone') { finish(failure); return; }
      if (cleanupDeadline !== undefined && performance.now() >= cleanupDeadline) { child?.unref(); finish('NATIVE_COMMAND_CLEANUP_UNKNOWN'); return; }
      cleanupTimer = setTimeout(reconcile, 20);
    };
    const stop = (code: string): void => {
      if (finished) return;
      failure ??= code;
      if (!exited || !closed) captureInterrupted = true;
      if (!terminationRequested && child?.pid !== undefined) {
        terminationRequested = true;
        // NOTE: repeated group kills can race with reaping (Darwin EPERM). Observed exit/closure/group state decides cleanup.
        try { process.kill(-child.pid, 'SIGKILL'); } catch { /* Cleanup remains unknown unless observation proves the group gone. */ }
      }
      child?.stdin?.destroy(); child?.stdout?.destroy(); child?.stderr?.destroy();
      if (cleanupDeadline === undefined) { cleanupDeadline = performance.now() + 1500; reconcile(); }
    };
    const abort = (): void => stop('NATIVE_COMMAND_ABORTED');
    const timer = setTimeout(() => stop('NATIVE_COMMAND_TIMEOUT'), timeoutMs);
    try { child = spawn(executable, args, { cwd, env: environment, detached: true, stdio: ['pipe', 'pipe', 'pipe'] }); }
    catch { exited = true; closed = true; stop('NATIVE_COMMAND_FAILED'); return; }
    signal?.addEventListener('abort', abort, { once: true });
    if (signal?.aborted) abort();
    const consume = (chunk: Buffer, keep: boolean): void => {
      if (finished || (failure && failure !== 'NATIVE_COMMAND_FAILED')) return;
      size += chunk.length;
      if (size > outputLimit) { failure = 'NATIVE_COMMAND_OUTPUT_LIMIT'; stop(failure); return; }
      if (keep) stdout.push(chunk);
      else if (nativeProbe || rustDiagnostics) stderr.push(chunk);
    };
    child.stdout.on('data', (chunk: Buffer) => consume(chunk, true));
    child.stderr.on('data', (chunk: Buffer) => consume(chunk, false));
    child.stdin.on('error', () => stop('NATIVE_COMMAND_FAILED'));
    child.once('error', () => { exited = true; closed = true; stop('NATIVE_COMMAND_FAILED'); });
    child.once('exit', (code) => {
      exited = true;
      exitCode = code;
      if (code !== 0 && !failure) failure = 'NATIVE_COMMAND_FAILED';
      if (group() !== 'gone') stop(failure ?? 'NATIVE_COMMAND_DESCENDANTS');
    });
    child.once('close', (code) => {
      closed = true;
      if (code !== 0 && !failure) failure = 'NATIVE_COMMAND_FAILED';
      if (failure || group() !== 'gone') stop(failure ?? 'NATIVE_COMMAND_DESCENDANTS');
      else finish();
    });
    child.stdin.end(input);
  });
}
