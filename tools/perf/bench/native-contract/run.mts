// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { runCommand } from './command.mts';
import type { RunCommandOptions } from './command.mts';
import { verifyNativeRejection } from './attempt.mts';
import { probeSourceFiles } from './probe-sources.mts';
import type { NativeEngine } from './probe-sources.mts';
import { readRegularBytes, sha256, sourcePaths, verifyFiles, verifyFixtureBytes } from './source-files.mts';

interface EnginePin {
  cargoLockSha256: string;
  grammarPackage: string;
  grammarRepository: string;
  grammarRevision: string;
  queryDirectory: string;
  runtimeVersion: string;
  runtimeRevision: string;
  files: Record<string, string>;
}

interface SourceLock {
  schemaVersion: number;
  engines: Record<NativeEngine, EnginePin>;
}

interface CargoPackage {
  id: string;
  name: string;
  version: string;
  source: string | null;
  manifest_path: string;
}

interface CargoMetadata {
  packages: CargoPackage[];
  resolve: { root: string };
  target_directory: string;
}

interface CargoVcsInfo {
  git: { sha1: string };
}

interface QueryDigest {
  rawSha256: string;
  effectiveSha256: string;
  policy: 'upstream-unchanged';
}

interface NativeProbeResult {
  schemaVersion: number;
  scope: string;
  engine: string;
  runtimeVersion: string;
  controlCount: number;
  fixtureBytes?: unknown;
  [key: string]: unknown;
}

const root = path.dirname(fileURLToPath(import.meta.url));
function fail(code: string): never { throw new Error(code); }
const controller = new AbortController();
const cancel = (): void => controller.abort();
process.once('SIGINT', cancel); process.once('SIGTERM', cancel);
const command = (executable: string, args: readonly string[], options: RunCommandOptions = {}): Promise<string> => runCommand(executable, args, {
  cwd: root, environment: { ...process.env, CARGO_BUILD_JOBS: '1' }, signal: controller.signal, ...options,
});
const rustCommand = (executable: string, args: readonly string[], timeoutMs = 300000): Promise<string> => command(executable, args, { timeoutMs, rustDiagnostics: true });

try {
  const [engineArg, ...extra] = process.argv.slice(2);
  const verifyOnly = extra.length === 1 && extra[0] === '--verify-only';
  const attempt = engineArg === 'secondary' && extra.length === 1 && extra[0] === '--attempt';
  if ((engineArg !== 'primary' && engineArg !== 'secondary') || (extra.length && !verifyOnly && !attempt)) fail('NATIVE_CONTRACT_ARGUMENTS');
  const engine: NativeEngine = engineArg as NativeEngine;
  const pins = JSON.parse(readRegularBytes(path.join(root, 'source-lock.json'), 64 * 1024).toString('utf8')) as SourceLock;
  if (pins.schemaVersion !== 1) fail('SOURCE_PIN_INVALID');
  const pin = pins.engines[engine];
  const manifest = path.join(root, engine, 'Cargo.toml');
  const lockBytes = readRegularBytes(path.join(root, engine, 'Cargo.lock'), 128 * 1024);
  if (sha256(lockBytes) !== pin.cargoLockSha256) fail('CARGO_LOCK_MISMATCH');
  const metadata = JSON.parse(await rustCommand('cargo', ['metadata', '--locked', '--format-version', '1', '--manifest-path', manifest], 90000)) as CargoMetadata;
  const grammar = metadata.packages.find(candidate => candidate.name === pin.grammarPackage);
  if (!grammar || grammar.source !== `git+${pin.grammarRepository}?rev=${pin.grammarRevision}#${pin.grammarRevision}`) fail('GRAMMAR_IDENTITY_MISMATCH');
  const grammarRoot = path.dirname(grammar.manifest_path);
  if (JSON.stringify(sourcePaths(grammarRoot)) !== JSON.stringify(Object.keys(pin.files).sort())) fail('SOURCE_INVENTORY_MISMATCH');
  const files = verifyFiles(grammarRoot, pin.files);
  const runtime = ['tree-sitter', 'tree-sitter-highlight'].map(name => {
    const candidate = metadata.packages.find(item => item.name === name);
    if (!candidate || candidate.version !== pin.runtimeVersion || !candidate.source?.startsWith('registry+')) fail('RUNTIME_IDENTITY_MISMATCH');
    const verifiedCandidate = candidate as CargoPackage;
    const vcs = JSON.parse(readRegularBytes(path.join(path.dirname(verifiedCandidate.manifest_path), '.cargo_vcs_info.json'), 4096).toString('utf8')) as CargoVcsInfo;
    if (vcs.git.sha1 !== pin.runtimeRevision) fail('RUNTIME_REVISION_MISMATCH');
    return { package: name, version: verifiedCandidate.version, revision: vcs.git.sha1 };
  });
  const queries: Record<string, string> = {};
  const queryDigests: Record<string, QueryDigest> = {};
  for (const kind of ['highlights', 'locals', 'injections'] as const) {
    const relative = `${pin.queryDirectory}/${kind}.scm`;
    queries[kind] = readRegularBytes(path.join(grammarRoot, relative), 64 * 1024).toString('utf8');
    queryDigests[kind] = { rawSha256: pin.files[relative], effectiveSha256: sha256(Buffer.from(queries[kind])), policy: 'upstream-unchanged' };
    if (queryDigests[kind].effectiveSha256 !== queryDigests[kind].rawSha256) fail('QUERY_ENCODING_MISMATCH');
  }
  const input = JSON.stringify(queries);
  if (Buffer.byteLength(input) > 64 * 1024) fail('QUERY_INPUT_LIMIT');
  if (verifyOnly) {
    console.log(JSON.stringify({ schemaVersion: 1, scope: 'source-pin-verification-only', engine, files, runtime, queryDigests }));
  } else {
    const fixtureBytes: Record<string, Buffer> = Object.fromEntries(['valid', 'malformed'].map(name => [name, readRegularBytes(path.join(root, 'fixtures', `${name}.groovy`), 1024)]));
    try { await rustCommand('cargo', ['build', '--release', '--locked', '--manifest-path', manifest]); }
    catch (error: unknown) {
      if (error instanceof Error && error.message === 'NATIVE_COMMAND_FAILED') fail('NATIVE_RELEASE_BUILD_FAILED');
      throw error;
    }
    const rootPackage = metadata.packages.find(candidate => candidate.id === metadata.resolve.root);
    if (!rootPackage) fail('NATIVE_CONTRACT_INVALID');
    const packageName = (rootPackage as CargoPackage).name;
    const binary = path.join(metadata.target_directory, 'release', `${packageName}${process.platform === 'win32' ? '.exe' : ''}`);
    const binarySha256 = sha256(readRegularBytes(binary, 64 * 1024 * 1024));
    const identity = {
      schemaVersion: 1, scope: 'native-feasibility-only', engine,
      grammar: { repository: pin.grammarRepository, revision: pin.grammarRevision, files }, runtime,
      compiler: (await rustCommand('rustc', ['--version'], 10000)).trim(),
      cargo: (await rustCommand('cargo', ['--version'], 10000)).trim(),
      os: process.platform, arch: process.arch,
      cargoLockSha256: pin.cargoLockSha256, manifestSha256: sha256(readRegularBytes(manifest, 64 * 1024)),
      binarySha256, queryDigests,
      fixtureDigests: Object.fromEntries(Object.entries(fixtureBytes).map(([name, bytes]) => [name, sha256(bytes)])),
      probeSourceDigests: Object.fromEntries(Object.entries(probeSourceFiles(engine)).map(([name, file]) => [name, sha256(readRegularBytes(file, 64 * 1024))])),
    };
    let output = '';
    try { output = await command(binary, [], { input, timeoutMs: 10000, nativeProbe: true }); }
    catch (error: unknown) {
      if (!attempt || !(error instanceof Error) || error.message !== 'NATIVE_PROBE_IDENTIFIER_BOUNDARY_FAILED_SECONDARY_VARIABLE') throw error;
      const rejection = verifyNativeRejection(error, engine, pin.runtimeVersion, fixtureBytes);
      console.log(JSON.stringify({
        ...identity, scope: 'native-feasibility-attempt', outcome: 'rejected-candidate', ...rejection,
        completedControls: ['unknown-predicate-rejected', 'valid-parse'], failedControl: 'exact-variable-identifier-boundary',
        notRunAfterRejection: ['malformed-error-location', 'complete-highlight-event-stream', 'regex-positive-negative', 'embedded-injection-explicitly-unsupported'],
      }));
      throw new Error(rejection.failureCode);
    }
    const native = JSON.parse(output) as NativeProbeResult;
    if (native.schemaVersion !== 1 || native.scope !== 'native-feasibility-only' || native.engine !== engine || native.runtimeVersion !== pin.runtimeVersion || native.controlCount !== 7) fail('NATIVE_RESULT_IDENTITY_MISMATCH');
    verifyFixtureBytes(native.fixtureBytes, fixtureBytes);
    delete native.fixtureBytes;
    console.log(JSON.stringify({ ...identity, native }));
  }
} catch (error: unknown) {
  const code = error instanceof Error && /^[A-Z_]+$/.test(error.message) ? error.message : 'NATIVE_CONTRACT_INVALID';
  console.error(code);
  process.exitCode = 1;
} finally {
  process.removeListener('SIGINT', cancel); process.removeListener('SIGTERM', cancel);
}
