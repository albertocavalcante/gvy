// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { spawn, spawnSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { createWriteStream, mkdirSync, realpathSync, writeFileSync } from 'node:fs';
import { constants } from 'node:os';
import { dirname, isAbsolute, join, relative, resolve, sep } from 'node:path';
import { finished } from 'node:stream/promises';
import { publicSummary, writePublicManifest, type PublicInvocationStatus, type PublicSummary } from './audit-public-bazel-evidence.mts';
import { evaluateEvidence } from './check-bazel-evidence.mts';
import { bazelChildEnvironment, MAX_BEP_BYTES, MAX_COMPRESSED_PROFILE_BYTES, projectBep, projectProfile, type BazelEvidenceContext } from './public-bazel-evidence.mts';
import { readEvidenceBytes, readEvidenceText } from './read-evidence.mts';

interface ParsedArgs {
  '--report-root': string;
  '--private-report-root'?: string;
  '--producer': string;
  startup: string[];
  command: 'build' | 'test';
  bazelArgs: string[];
}

function parseArgs(args: string[]): ParsedArgs {
  const options: {
    '--report-root'?: string;
    '--private-report-root'?: string;
    '--producer'?: string;
    startup: string[];
  } = { startup: [] };
  let index = 0;
  for (; index < args.length && !['build', 'test'].includes(args[index]); index += 2) {
    const name = args[index];
    const value = args[index + 1];
    if (!['--report-root', '--private-report-root', '--producer', '--startup-arg'].includes(name) || !value) {
      throw new Error('Usage: run-bazel.mts --report-root PUBLIC_DIR [--private-report-root PRIVATE_DIR] --producer NAME [--startup-arg FLAG] build|test [BAZEL_ARGS...]');
    }
    if (name === '--startup-arg') options.startup.push(value);
    else {
      const optionKey = name as '--report-root' | '--private-report-root' | '--producer';
      if (Object.hasOwn(options, optionKey)) throw new Error('Duplicate wrapper option');
      options[optionKey] = value;
    }
  }
  const reportRoot = options['--report-root'];
  const producer = options['--producer'];
  const command = args[index];
  if (!reportRoot || !/^[a-z0-9][a-z0-9-]{0,79}$/.test(producer ?? '') || (command !== 'build' && command !== 'test')) {
    throw new Error('Report root, producer name and build/test command are required');
  }
  return {
    '--report-root': reportRoot,
    '--private-report-root': options['--private-report-root'],
    '--producer': producer ?? '',
    startup: options.startup,
    command,
    bazelArgs: args.slice(index + 1),
  };
}

function validateStartup(args: string[]): void {
  for (const value of args) {
    if (value === '--batch') continue;
    const xmx = /^--host_jvm_args=-Xmx([1-9][0-9]*)([mMgG])$/.exec(value);
    if (xmx) {
      const mib = Number(xmx[1]) * (xmx[2].toLowerCase() === 'g' ? 1024 : 1);
      if (mib <= 4096) continue;
    }
    const path = value.match(/^--(?:output_user_root|output_base)=(.+)$/)?.[1];
    if (path && isAbsolute(path) && !/[\r\n\0]/.test(path)) continue;
    throw new Error('Unsupported startup argument (allowed: --batch, bounded -Xmx, absolute output root/base)');
  }
}

function git(args: string[]): string {
  const result = spawnSync('git', args, { encoding: 'utf8' });
  if (result.status !== 0) throw new Error('Cannot determine checkout identity');
  return result.stdout.trim();
}

function createContext(command: 'build' | 'test', invocationId: string): BazelEvidenceContext {
  const testedSha = git(['rev-parse', 'HEAD']);
  if (process.env.GITHUB_ACTIONS === 'true') {
    for (const field of ['GITHUB_SHA', 'GITHUB_EVENT_PATH', 'GITHUB_RUN_ID', 'GITHUB_RUN_ATTEMPT']) {
      if (!process.env[field]) throw new Error(`Missing ${field} for GitHub invocation`);
    }
  }
  if (process.env.GITHUB_SHA && process.env.GITHUB_SHA !== testedSha) throw new Error('GitHub tested SHA does not match checkout HEAD');
  let headSha = testedSha;
  if (process.env.GITHUB_EVENT_PATH) {
    let event: { pull_request?: { head?: { sha?: string } } };
    try {
      event = JSON.parse(readEvidenceText(process.env.GITHUB_EVENT_PATH, 4 * 1024 * 1024)) as { pull_request?: { head?: { sha?: string } } };
    } catch { throw new Error('Cannot read GitHub event JSON'); }
    if (event.pull_request) headSha = event.pull_request.head?.sha ?? '';
  }
  return {
    schemaVersion: 1, headSha, testedSha, command, invocationId,
    runId: process.env.GITHUB_RUN_ID ?? `local-${invocationId}`,
    runAttempt: Number(process.env.GITHUB_RUN_ATTEMPT ?? '1'),
  };
}

async function capture(args: string[], dir: string): Promise<PublicInvocationStatus> {
  let captureExitCode = 0;
  const streams = ['stdout.log', 'stderr.log', 'console.log'].map(name => createWriteStream(join(dir, name), { flags: 'wx', mode: 0o600 }));
  const settled = streams.map(stream => finished(stream).catch(() => { captureExitCode = 1; }));
  const child = spawn('bazel', args, { env: bazelChildEnvironment(process.env), stdio: ['ignore', 'pipe', 'pipe'] });
  // pipe() applies backpressure across all sinks, keeping large output bounded.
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
  const status = await new Promise<{ code: number | null; signal: NodeJS.Signals | null }>(resolveClose => {
    child.on('close', (code, signal) => resolveClose({ code, signal }));
  });
  process.off('SIGINT', interrupt);
  process.off('SIGTERM', terminate);
  streams[2].end();
  await Promise.all(settled);
  const signalNumber = status.signal ? (constants.signals[status.signal] ?? 0) : 0;
  return {
    commandExitCode: spawnFailed ? 127 : status.code ?? 128 + signalNumber,
    captureExitCode, commandSignal: status.signal ?? null,
  };
}

function canonicalRoot(path: string): string {
  let parent = resolve(path);
  const suffix: string[] = [];
  while (true) {
    try { return join(realpathSync(parent), ...suffix.reverse()); }
    catch (error) {
      if ((error as NodeJS.ErrnoException).code !== 'ENOENT' || parent === dirname(parent) || suffix.length > 128) throw new Error('Invalid evidence root');
      suffix.push(parent.slice(dirname(parent).length + (dirname(parent) === sep ? 0 : 1)));
      parent = dirname(parent);
    }
  }
}

function roots(options: ParsedArgs): { publicRoot: string; privateRoot: string } {
  const publicRoot = canonicalRoot(options['--report-root']);
  if (process.env.GITHUB_ACTIONS === 'true' && !options['--private-report-root']) throw new Error('CI requires an explicit private evidence root');
  const privateRoot = canonicalRoot(options['--private-report-root'] ?? publicRoot + '-private');
  const contains = (outer: string, inner: string): boolean => {
    const path = relative(outer, inner);
    return path === '' || (!path.startsWith('..' + sep) && path !== '..' && !isAbsolute(path));
  };
  if (contains(publicRoot, privateRoot) || contains(privateRoot, publicRoot)) throw new Error('Public and private evidence roots must be disjoint');
  return { publicRoot, privateRoot };
}

async function main(args: string[]): Promise<void> {
  const options = parseArgs(args);
  const location = roots(options);
  const invocationId = randomUUID();
  const name = options['--producer'] + '-' + options.command + '-' + invocationId;
  const dir = join(location.publicRoot, name);
  const privateDir = join(location.privateRoot, name);
  mkdirSync(dir, { recursive: true, mode: 0o700 });
  mkdirSync(privateDir, { recursive: true, mode: 0o700 });
  let result: PublicSummary;
  let status: PublicInvocationStatus = { commandExitCode: 2, captureExitCode: 0, commandSignal: null };
  let dirty: boolean | null = null;
  let context: BazelEvidenceContext | undefined;
  let stage = 'Invocation preflight';
  try {
    validateStartup(options.startup);
    context = createContext(options.command, invocationId);
    if (!evaluateEvidence('', context, 0).context) throw new Error('Invalid invocation context');
    writeFileSync(join(dir, 'context.json'), JSON.stringify(context, null, 2) + '\n', { flag: 'wx', mode: 0o600 });
    dirty = Boolean(git(['status', '--porcelain', '--untracked-files=normal']));
    const separator = options.bazelArgs.indexOf('--');
    const userFlags = separator < 0 ? options.bazelArgs : options.bazelArgs.slice(0, separator);
    const targetSuffix = separator < 0 ? [] : options.bazelArgs.slice(separator);
    const telemetry = [
      '--config=bep', '--config=profile', '--bes_backend=', '--remote_cache=', '--remote_executor=', '--noremote_upload_local_results',
      '--invocation_id=' + invocationId, '--build_event_json_file=' + join(privateDir, 'bep.json'), '--profile=' + join(privateDir, 'profile.json.gz'),
      ...Object.entries({ HEAD_SHA: context.headSha, TESTED_SHA: context.testedSha, RUN_ID: context.runId, RUN_ATTEMPT: String(context.runAttempt) }).map(([key, value]) => '--build_metadata=' + key + '=' + value),
    ];
    stage = 'Bazel capture';
    status = await capture(['--nohome_rc', ...options.startup, options.command, '--config=ci', ...userFlags, ...telemetry, ...targetSuffix], privateDir);
    stage = 'Public evidence projection';
    const bep = projectBep(readEvidenceText(join(privateDir, 'bep.json'), MAX_BEP_BYTES), context);
    const profile = projectProfile(readEvidenceBytes(join(privateDir, 'profile.json.gz'), MAX_COMPRESSED_PROFILE_BYTES));
    writeFileSync(join(dir, 'bep.json'), bep, { flag: 'wx', mode: 0o600 });
    writeFileSync(join(dir, 'profile.json'), profile, { flag: 'wx', mode: 0o600 });
    result = publicSummary(bep, context, status, options['--producer'], dirty);
    stage = 'Public evidence manifest';
    writeFileSync(join(dir, 'summary.json'), JSON.stringify(result, null, 2) + '\n', { flag: 'wx', mode: 0o600 });
    writePublicManifest(dir, context);
  } catch {
    // Exception text can contain raw JSON, command arguments or private paths.
    // Public failures use only controlled stage names; raw inputs stay private.
    result = publicSummary('', context, status, options['--producer'], dirty);
    result.errors.push(stage + ' failed; raw evidence was not published');
    result.ok = false;
    writeFileSync(join(dir, 'summary.json'), JSON.stringify(result, null, 2) + '\n', { mode: 0o600 });
  }
  console.log('Bazel evidence ' + (result.ok ? 'passed' : 'failed') + ': ' + dir);
  process.exitCode = status.commandExitCode !== 0 ? status.commandExitCode : result.ok ? 0 : 1;
}

try { await main(process.argv.slice(2)); } catch { console.error('Bazel evidence configuration failed'); process.exitCode = 2; }
