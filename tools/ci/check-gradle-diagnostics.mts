// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { isUtf8 } from 'node:buffer';
import { createHash } from 'node:crypto';
import { appendFileSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { evaluate, expandDiagnosticExceptions } from './bazel-diagnostics.mts';
import type { DiagnosticEvaluation, DiagnosticException } from './bazel-diagnostics.mts';

export const schemaVersion = 1 as const;
export const GRADLE_DOCS_VERSION_TOKEN = '<gradle-version>';

export interface CollectGradleDiagnosticsOptions {
  rootDir?: string;
  gradleVersion?: string | null;
}

export interface CheckGradleDiagnosticsInput {
  log?: string;
  commandExitCode?: number;
  captureExitCode?: number;
  exceptions: unknown;
  now?: Date;
  rootDir?: string;
  gradleVersion?: string | null;
  encodingValid?: boolean;
}

export interface GradleLogMetadata {
  bytes: number;
  sha256: string;
}

export interface GradleInvocationContext {
  schemaVersion: 1;
  headSha: string;
  testedSha: string;
  runId: string;
  runAttempt: number;
  invocationId: string;
  command: 'gradle';
}

export interface GradleMemoryProbeSummary {
  schemaVersion: 1;
  required: boolean;
  complete: boolean;
  report: GradleLogMetadata | null;
}

export interface NativeProvisioningSummary {
  schemaVersion: 1;
  required: boolean;
  complete: boolean;
  preflightSha256: string | null;
  preliminaryDiagnosticsSha256: string | null;
  proofSha256: string | null;
}

export interface GradleDiagnosticsReport extends DiagnosticEvaluation {
  schemaVersion: 1;
  complete: boolean;
  commandExitCode: number | null;
  captureExitCode: number | null;
  diagnostics: string[];
  errors: string[];
  producer?: string;
  context?: GradleInvocationContext | null;
  worktreeDirty?: boolean | null;
  commandSignal?: NodeJS.Signals | null;
  log?: GradleLogMetadata | null;
  memoryProbe?: GradleMemoryProbeSummary;
  nativeProvisioning?: NativeProvisioningSummary;
}

const errorMessage = (error: unknown): string => (error instanceof Error ? error.message : String(error));
const errorCodeOrMessage = (error: unknown): string => {
  if (error instanceof Error && 'code' in error && typeof error.code === 'string') return error.code;
  return errorMessage(error);
};

export function readWrapperGradleVersion(rootDir: string = process.cwd()): string | null {
  try {
    const text = readFileSync(join(rootDir, 'gradle/wrapper/gradle-wrapper.properties'), 'utf8');
    const matches = [...text.matchAll(/^distributionUrl=[^\r\n]*\/gradle-([0-9]+(?:\.[0-9]+)*(?:-[A-Za-z0-9.]+)?)-(?:bin|all)\.zip\r?$/gm)];
    return matches.length === 1 ? matches[0][1] : null;
  } catch {
    return null;
  }
}

export function validateNativeDiagnosticPolicy(entries: unknown, now: Date = new Date()): DiagnosticException[] {
  const expanded = expandDiagnosticExceptions(entries);
  evaluate([], expanded, now);
  const expected = ['linux-x86_64', 'macos-aarch64', 'windows-x86_64'].map(platform =>
    `[emitter kotlin-native bundle provisioning] Kotlin/Native bundle directory <konan>/kotlin-native-prebuilt-${platform}-2.5.0 is not empty. Native bundle files will be overwritten.`);
  const fields = ['diagnostic', 'owner', 'issue', 'reason', 'nextAction', 'acceptance', 'expires', 'requiresProof'];
  if (expanded.length !== 3 || expanded.some(entry => entry.requiresProof !== 'native-provisioning-v1' ||
      Object.keys(entry).some(key => !fields.includes(key))) ||
      !expected.every(diagnostic => expanded.some(entry => entry.diagnostic === diagnostic))) {
    throw new Error('Invalid Native conditional diagnostic policy');
  }
  return expanded;
}

export function loadNativeDiagnosticPolicy(now: Date = new Date()): DiagnosticException[] {
  return validateNativeDiagnosticPolicy(JSON.parse(readFileSync(new URL('./native-provisioning-diagnostics.json', import.meta.url), 'utf8')), now);
}

function plain(log: string): string {
  return log.replace(/\x1b\[[0-9;]*m/g, '').replaceAll('\r\n', '\n');
}

// Gradle 9.8.2 HealthExpirationStrategy and DaemonStateCoordinator emit these
// operational warnings without a warning prefix or a reliable parallel task.
// https://github.com/gradle/gradle/blob/v9.8.2/platforms/core-runtime/launcher/src/main/java/org/gradle/launcher/daemon/server/health/HealthExpirationStrategy.java#L102
const memoryReason = '(?:(?:after running out of JVM heap space|since the JVM garbage collector is thrashing)(?: and after running out of JVM Metaspace)?|after running out of JVM Metaspace)';
const daemonMemoryExpiry = new RegExp(`^(?:The Daemon will expire (?:after the build|immediately) ${memoryReason}\\.|Daemon (?:will be stopped at the end of the build|is stopping immediately) ${memoryReason})$`);
const memorySize = "(?:unknown(?: size)?|-?[0-9]+(?:\\.[0-9]+)? (?:B|[KMGTPE]iB))";
const daemonMemorySettings = new RegExp(`^The currently configured max heap space is '${memorySize}' and the configured max metaspace is '${memorySize}'\\.$`);
const daemonMemoryAdvice = new Set([
  'The project memory settings are likely not configured or are configured to an insufficient value.',
  'The daemon will restart for the next build, which may increase subsequent build times.',
  'The memory settings for this project must be adjusted to avoid this failure.',
  "These settings can be adjusted by setting 'org.gradle.jvmargs' in 'gradle.properties'.",
  "To disable this warning, set 'org.gradle.daemon.performance.disable-logging=true'.",
]);
function isDaemonMemoryAdvice(line: string): boolean {
  return daemonMemoryExpiry.test(line) || daemonMemorySettings.test(line) || daemonMemoryAdvice.has(line) ||
    /^For more information on how to set these values, please refer to https:\/\/docs\.gradle\.org\/[^\s/]+\/userguide\/build_environment\.html#sec:configuring_jvm_memory in the Gradle documentation\.$/.test(line);
}

const koverLazyVisibilityMessage = `The Configuration.setVisible(boolean) method has been deprecated. This is scheduled to be removed in Gradle 11. Consult the upgrading guide for further information: https://docs.gradle.org/${GRADLE_DOCS_VERSION_TOKEN}/userguide/upgrading_version_9.html#deprecate-visible-property`;
const koverLazyVisibilityOrigins = new Set([
  'kotlinx.kover.gradle.plugin.appliers.artifacts.AbstractVariantArtifacts$2.execute(AbstractVariantArtifacts.kt:52)',
  'kotlinx.kover.gradle.plugin.commons.ConfigurationsKt.asConsumer(Configurations.kt:141)',
]);

// KGP and Kover run the same code in every project that applies them, and Gradle logs each distinct deprecation and
// stack once per build, so a shared call site prints under whichever such project configures first. Adding, renaming
// or reordering a project moves it. The exact message and plugin frame identify the debt (#1603); the last project
// header does not. Kover's lazy actions above keep their own emitter.
const kotlinGradlePluginFrame = /^org\.jetbrains\.kotlin\.gradle\./;
const kotlinGradlePluginEmitter = 'emitter kotlin-gradle-plugin';
const koverFrame = /^kotlinx\.kover\.gradle\./;
const koverEmitter = 'emitter kover';

// Frames shared by every decode of KGP's Native bundle attribute, from the Attribute.of validation down to the read
// that dispatches to the real caller. The first frame below them is the caller.
const nativeBundleWrapperFrame = new RegExp('^org\\.gradle\\.(?:' + [
  'api\\.attributes\\.Attribute\\.(?:validateSupportedType|of)',
  'internal\\.serialize\\.codecs\\.dm\\.AttributeContainerCodecsKt\\.(?:readAttribute|readAttributesUsing|access\\$readAttributesUsing)',
  'internal\\.serialize\\.codecs\\.dm\\.ImmutableAttributesCodec\\.decode',
  'internal\\.serialize\\.graph\\.codecs\\.BindingsBackedCodec\\.decode',
  'internal\\.serialize\\.graph\\.DefaultReadContext\\.read',
  'internal\\.serialize\\.graph\\.CodecKt\\.readNonNull',
].join('|') + ')\\(');
// The configuration-cache readers that decode KGP's Native bundle attribute, by first real caller frame.
const nativeBundleCodecCaller = new RegExp('^org\\.gradle\\.internal\\.serialize\\.(?:' + [
  'codecs\\.dm\\.transform\\.(?:CalculateArtifactsCodec|DefaultTransformCodec)\\.decode',
  'codecs\\.dm\\.LocalFileDependencyBackedArtifactSetCodec\\.decode',
  'graph\\.CombinatorsKt\\.readMapEntriesInto',
  'graph\\.BeanPropertyExtensionsKt\\.readPropertyValue',
].join('|') + ')\\([^()]+:\\d+\\)$');

interface DeprecationAttribution {
  origin: string;
  context?: string;
}

function deprecationOrigin(message: string, origin: string): DeprecationAttribution | undefined {
  // Kover 0.9.11 registers these actions lazily; they can run after all projects
  // are evaluated. The last displayed project does not identify their owner.
  // Pinned sources and the cold trace: fixtures/gradle-kover-lazy-provenance.json.
  if (message === koverLazyVisibilityMessage && koverLazyVisibilityOrigins.has(origin)) {
    return { origin, context: 'emitter kover lazy configuration' };
  }
  // NOTE: These Native consumers run outside reliable project/task output. Keep
  // the first real codec caller, not the common Attribute.of validation frame or
  // a deeper codec caller. Exact messages and origins are still policy keys.
  // Historical traces and their source/job hashes are in fixtures/gradle-native-*;
  // the artifact-set, map and bean-property readers appear once a project with
  // both JVM tests and Native targets is in the task graph (#2474).
  if (message.startsWith('Using the enum type KotlinNativeBundleArtifactsTypes as an attribute value type has been deprecated.')) {
    if (nativeBundleWrapperFrame.test(origin)) return undefined;
    // Decide at the first frame below the wrappers, whatever its package: a deeper recognised reader must not
    // stand in for an unknown caller. A KGP frame, such as the plugin's own initializer (which runs once, in the
    // first Kotlin project that loads it), takes the KGP emitter. Any other caller keeps the last header and names
    // its frame, so it stays unexpected and identifiable.
    if (nativeBundleCodecCaller.test(origin)) return { origin, context: 'emitter gradle configuration-cache' };
    if (kotlinGradlePluginFrame.test(origin)) return { origin, context: kotlinGradlePluginEmitter };
    return { origin };
  }
  if (/^(?:org\.gradle\.|java\.|java\.base\/|jdk\.|kotlin\.|Program\.)/.test(origin)) return undefined;
  if (message.startsWith('Declaring dependencies using multi-string notation has been deprecated.') &&
      /^org\.jetbrains\.kotlin\.gradle\.targets\.native\.toolchain\.KotlinNativeBundleArtifactFormat\$addKotlinNativeBundleConfiguration\$1\$1\.execute\(KotlinNativeBundleArtifactFormat\.kt:\d+\)$/.test(origin)) {
    return { origin, context: 'emitter kotlin-native bundle configuration' };
  }
  if (kotlinGradlePluginFrame.test(origin)) return { origin, context: kotlinGradlePluginEmitter };
  if (koverFrame.test(origin)) return { origin, context: koverEmitter };
  return { origin };
}

// The Kotlin Build Tools API runner (#2456) prefixes each compiler message with "[KOTLIN] ". The prefix names the
// runner, not the message, so it is dropped: the same warning has one identity whichever runner compiled it.
const kotlinRunnerPrefix = /^\[KOTLIN\] /;

const regExpLiteral = (value: string): string => value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

interface PendingDiagnostic {
  context: string;
  message: string;
  attribution?: string;
}

interface PendingProblem {
  context: string;
  id: string;
  severity: 'e' | 'w';
  location: string;
  messages: string[];
}

// Tool output is separate from test STANDARD_OUT/ERR. Runtime/server diagnostics
// require a harness producer with test/scenario identity and explicit assertions.
export function collectDiagnostics(
  log: string,
  { rootDir = process.cwd(), gradleVersion }: CollectGradleDiagnosticsOptions = {},
): string[] {
  const diagnostics = new Set<string>();
  let context = 'gradle';
  let capturedTestOutput = false;
  let pending: PendingDiagnostic | undefined;
  let pendingProblem: PendingProblem | undefined;
  const flushProblem = (): void => {
    if (!pendingProblem) return;
    const message = pendingProblem.messages.join(' ').trim();
    const detail = pendingProblem.location
      ? `${pendingProblem.location}${message ? ` ${message}` : ''}`
      : `[${pendingProblem.id}]${message ? ` ${message}` : ''}`;
    diagnostics.add(`[${pendingProblem.context}] ${pendingProblem.severity}: ${detail}`);
    pendingProblem = undefined;
  };
  const flush = (): void => {
    flushProblem();
    if (pending) diagnostics.add(`[${pending.context}] ${pending.message}${pending.attribution ?? ''}`);
    pending = undefined;
  };
  const docsVersion = gradleVersion === undefined ? readWrapperGradleVersion(rootDir) : gradleVersion;
  const docsVersionPrefix = typeof docsVersion === 'string' && docsVersion.length > 0
    ? `https://docs.gradle.org/${docsVersion}/userguide/`
    : null;
  const docsVersionNormalized = `https://docs.gradle.org/${GRADLE_DOCS_VERSION_TOKEN}/userguide/`;
  const root = rootDir.replaceAll('\\', '/').replace(/\/$/, '');
  // A file URI adds a slash before a drive-letter root (file:///D:/...) but not before a POSIX one (file:///Users/...).
  // Windows drive letters are case-insensitive, and tools differ in which case they print.
  const rootPattern = regExpLiteral(root).replace(/^([A-Za-z]):/, (_, drive: string) => `[${drive.toUpperCase()}${drive.toLowerCase()}]:`);
  const rootUri = new RegExp(`file:///?${rootPattern}/`, 'g');
  const rootPath = new RegExp(`${rootPattern}/`, 'g');
  for (const logged of plain(log).split('\n')) {
    const raw = logged.replace(kotlinRunnerPrefix, '');
    const header = raw.match(/^> (Configure project|Task) (:\S*)/);
    if (header) {
      flush();
      capturedTestOutput = false;
      context = `${header[1] === 'Task' ? 'task' : 'project'} ${header[2]}`;
      continue;
    }
    // A warning message can itself end in a test-output/status token.
    const warningPrefix = /^(?:w:|warn(?:ing)?(?:[\s:\[]|$)|\[warn(?:ing)?\]|⚠)/i.test(raw);
    const testHeader = warningPrefix ? null : raw.match(/^\S+(?: > .+)? (PASSED|FAILED|SKIPPED|STARTED|STANDARD_OUT|STANDARD_ERROR)$/);
    if (testHeader) {
      flush();
      capturedTestOutput = testHeader[1] === 'STANDARD_OUT' || testHeader[1] === 'STANDARD_ERROR';
      continue;
    }
    if (capturedTestOutput && /^\s/.test(raw)) continue;
    if (raw.trim()) capturedTestOutput = false;
    // KGP 2.5.0+ reports Kotlin compiler diagnostics via Gradle's Problems API.
    const kotlinProblem = raw.match(/^Problem found: (.+?) \((?:id: ([^,]+), )?in kotlin > compiler:(warning|error)\)$/);
    if (kotlinProblem) {
      flush();
      pendingProblem = {
        context,
        id: kotlinProblem[2] ?? kotlinProblem[1],
        severity: kotlinProblem[3] === 'error' ? 'e' : 'w',
        location: '',
        messages: [],
      };
      continue;
    }
    if (pendingProblem) {
      // ProblemBodyWriter emits unindented blank lines between paragraphs in multi-paragraph details.
      if (!raw.trim()) continue;
      if (/^\s+/.test(raw)) {
        const detail = raw.trim();
        if (detail === 'Kotlin compiler warning' || detail === 'Kotlin compiler error') continue;
        if (detail.startsWith('Location: ')) {
          pendingProblem.location = detail.slice('Location: '.length)
            .replaceAll('\\', '/')
            .replace(rootUri, '')
            .replace(rootPath, '');
          continue;
        }
        pendingProblem.messages.push(detail.replace(/\s+/g, ' '));
        continue;
      }
      flushProblem();
    }
    const line = raw.trim();
    const source = line.match(/^at Build_gradle[^\n]*\(([^():]+\.gradle\.kts:\d+)\)$/);
    if (pending && source) {
      const project = context.startsWith('project ') ? context.slice('project :'.length).replaceAll(':', '/') : '';
      pending.attribution = ` [source ${project ? `${project}/` : ''}${source[1]}]`;
      flush();
      continue;
    }
    const origin = line.match(/^at ([^ ]+\([^()]+\))$/);
    if (pending && /deprecated/.test(pending.message) && origin) {
      const attribution = deprecationOrigin(pending.message, origin[1]);
      if (attribution) {
        pending.context = attribution.context ?? pending.context;
        pending.attribution = ` [origin ${attribution.origin}]`;
        flush();
        continue;
      }
    }
    if (!line) flush();
    // Kotlin "e:" lines normally fail the command too; a non-fatal one must still be seen.
    const compiler = /^(?:[we]: |(?:file:\/\/\/)?\S+\.(?:kt|kts|java|groovy):\d+(?::\d+)?:?\s*(?:warning:|[Ww]arning\b))/.test(line);
    // KGP logs this warning without a severity prefix. Its own lock can make a
    // fresh distribution nonempty; retain the warning without guessing contents
    // or attributing an asynchronous emitter to the most recent task header.
    const nativeBundleOverwrite = /^Kotlin\/Native bundle directory .+ is not empty\. Native bundle files will be overwritten\.$/.test(line);
    // Gradle indents captured test output; compiler diagnostics sometimes indent.
    if (/^\s/.test(raw) && !compiler && !nativeBundleOverwrite) continue;
    if (nativeBundleOverwrite) {
      flush();
      const message = line.replaceAll('\\', '/')
        .replace(/^Kotlin\/Native bundle directory .*\/\.konan\/(kotlin-native-prebuilt-[^/]+) is not empty\./,
          'Kotlin/Native bundle directory <konan>/$1 is not empty.');
      diagnostics.add(`[emitter kotlin-native bundle provisioning] ${message}`);
      continue;
    }
    if (isDaemonMemoryAdvice(line)) {
      flush();
      diagnostics.add(`[gradle daemon] ${line}`);
      continue;
    }
    const warning = /\b(?:has been|have been|is|are) deprecated\b|^Deprecated Gradle features were used|\b(?:warning:|WARNING:|WARN:)|^WARN(?:ING)?(?:\s|:)|^\[WARN(?:ING)?\]|^⚠/.test(line);
    if (!compiler && !warning) continue;
    const normalized = line.replaceAll('\\', '/')
      .replace(rootUri, '')
      .replace(rootPath, '')
      .replace(/\s+/g, ' ');
    const versionNormalized = docsVersionPrefix
      ? normalized.replaceAll(docsVersionPrefix, docsVersionNormalized)
      : normalized;
    flush();
    pending = { context, message: versionNormalized };
  }
  flush();
  return [...diagnostics].sort();
}

function validExit(value: unknown): value is number {
  return typeof value === 'number' && Number.isInteger(value) && value >= 0 && value <= 255;
}

export function checkGradleDiagnostics({
  log,
  commandExitCode,
  captureExitCode,
  exceptions,
  now = new Date(),
  rootDir,
  gradleVersion,
  encodingValid = true,
}: CheckGradleDiagnosticsInput): GradleDiagnosticsReport {
  const errors: string[] = [];
  const text = typeof log === 'string' ? plain(log) : '';
  const diagnostics = collectDiagnostics(text, { rootDir, gradleVersion });
  if (!text.trim()) errors.push('Missing or empty Gradle log');
  if (text && !text.endsWith('\n')) errors.push('Gradle log is truncated (missing final newline)');
  if (!encodingValid || /[\x00\x1b\r]/.test(text)) errors.push('Gradle log contains invalid encoding or non-plain console output');
  if (!validExit(commandExitCode)) errors.push('Missing or invalid original command exit code');
  if (!validExit(captureExitCode) || captureExitCode !== 0) errors.push('Missing or failed log capture exit code');
  const markers = [...text.matchAll(/^BUILD (SUCCESSFUL|FAILED) in .+$/gm)];
  if (markers.length !== 1) errors.push('Expected exactly one final Gradle BUILD SUCCESSFUL/FAILED marker');
  else {
    if ((markers[0][1] === 'SUCCESSFUL') !== (commandExitCode === 0)) {
      errors.push('Gradle completion marker contradicts original command exit code');
    }
    if (/^> (?:Task|Configure project) /m.test(text.slice(markers[0].index + markers[0][0].length))) {
      errors.push('Gradle work appears after the final completion marker');
    }
  }
  const complete = errors.length === 0;
  let policy: DiagnosticEvaluation = { ok: false, unexpected: diagnostics, accepted: [], exceptions: [] };
  try {
    const expanded = expandDiagnosticExceptions(exceptions);
    evaluate([], expanded, now); // Validate all entries, including conditional debt.
    if (expanded.some(entry => entry.requiresProof !== undefined && entry.requiresProof !== 'native-provisioning-v1')) {
      throw new Error('Unknown conditional proof kind');
    }
    const unconditional = expanded.filter(entry => entry.requiresProof === undefined);
    policy = { ...evaluate(diagnostics, unconditional, now), exceptions: expanded };
  } catch (error) {
    errors.push(`Diagnostic policy: ${errorMessage(error)}`);
  }
  if (validExit(commandExitCode) && commandExitCode !== 0) errors.push(`Gradle command failed with exit ${commandExitCode}`);
  return {
    schemaVersion, complete,
    commandExitCode: commandExitCode ?? null, captureExitCode: captureExitCode ?? null,
    diagnostics, ...policy, errors,
    // Policy evaluates warning debt only; the producer also requires complete,
    // successful command evidence. Never let an accepted warning hide failure.
    ok: complete && policy.ok && commandExitCode === 0 && errors.length === 0,
  };
}

const escape = (value: unknown): string => String(value).replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;');

export function renderSummary(result: GradleDiagnosticsReport): string {
  const debts = new Map<string, DiagnosticException & { count: number }>();
  for (const entry of result.exceptions) {
    const key = JSON.stringify([entry.owner, entry.issue, entry.reason, entry.nextAction, entry.acceptance, entry.expires]);
    const debt = debts.get(key) ?? { ...entry, count: 0 };
    debt.count++;
    debts.set(key, debt);
  }
  return [
    '## Gradle diagnostic accountability', '',
    `**${result.ok ? 'PASS' : 'FAIL'}** (${escape(result.producer)}): ${result.diagnostics.length} diagnostics; ${result.unexpected.length} unexpected; ${result.accepted.filter(entry => entry.requiresProof).length} accepted with Native proof; evidence ${result.complete ? 'complete' : 'incomplete'}.`, '',
    ...(result.nativeProvisioning ? [`Native provisioning proof: ${result.nativeProvisioning.complete ? 'verified' : 'failed'}.`, ''] : []),
    `Original command exit: ${result.commandExitCode}; log capture exit: ${result.captureExitCode}.`, '',
    ...(result.memoryProbe ? [
      `Required numeric daemon memory observation: ${result.memoryProbe.complete ? 'complete' : 'incomplete'} (memory.json). Sampled maxima are observations, not guaranteed peaks.`, '',
    ] : []),
    ...result.errors.map(value => `- ${escape(value)}`), '',
    ...result.unexpected.map(value => `<pre>${escape(value)}</pre>`), '',
    '### Tracked debt (including exceptions absent from cached output)', '',
    ...[...debts.values()].map(entry => `- ${entry.count} exact exceptions: [${escape(entry.owner)}](${entry.issue}), expires ${entry.expires}: ${escape(entry.reason)} Next: ${escape(entry.nextAction)} Acceptance: ${escape(entry.acceptance)}`), '',
    '<details><summary>Exact exception fingerprints</summary>', '',
    ...result.exceptions.map(entry => `<pre>${escape(entry.diagnostic)}</pre>`), '', '</details>', '',
    'Raw tool logs are retained with this report. Passing-test runtime/server output requires its separate harness producer; see docs/ci-diagnostics.md.', '',
  ].join('\n');
}

interface ParsedCliArgs {
  log: string;
  'exit-code': string;
  'capture-exit-code': string;
  producer: string;
  baseline: string;
  report: string;
  root?: string;
  'gradle-version'?: string;
}

function parseArgs(args: readonly string[]): ParsedCliArgs {
  const allowed = new Set(['log', 'exit-code', 'capture-exit-code', 'producer', 'baseline', 'report', 'root', 'gradle-version']);
  const values: Record<string, string | undefined> = {};
  for (let index = 0; index < args.length; index += 2) {
    const key = args[index].replace(/^--/, '');
    if (!args[index].startsWith('--') || !allowed.has(key) || values[key] !== undefined || !args[index + 1]) {
      throw new Error(`Invalid or duplicate option: ${args[index]}`);
    }
    values[key] = args[index + 1];
  }
  for (const key of ['log', 'exit-code', 'capture-exit-code', 'producer', 'baseline', 'report'] as const) {
    if (!values[key]) throw new Error(`Required option: --${key}`);
  }
  if (!/^[a-z0-9][a-z0-9._/-]*$/.test(values.producer!)) throw new Error('Producer requires a stable lowercase identifier');
  return values as unknown as ParsedCliArgs;
}

function main(args: readonly string[]): void {
  const options = parseArgs(args);
  mkdirSync(options.report, { recursive: true });
  const errors: string[] = [];
  let log: string | undefined;
  let bytes: Buffer | undefined;
  let exceptions: DiagnosticException[] | undefined;
  try {
    bytes = readFileSync(options.log);
    log = bytes.toString('utf8');
  } catch (error) { errors.push(`Cannot read Gradle log: ${errorCodeOrMessage(error)}`); }
  try { exceptions = expandDiagnosticExceptions(JSON.parse(readFileSync(options.baseline, 'utf8'))); }
  catch (error) { errors.push(`Cannot read diagnostic policy: ${errorMessage(error)}`); }
  try {
    const nativeExceptions = loadNativeDiagnosticPolicy();
    if (exceptions) exceptions = [...exceptions, ...nativeExceptions];
  } catch (error) { errors.push(`Cannot read Native conditional diagnostic policy: ${errorMessage(error)}`); }
  const exitCode = (value: string): number | undefined => (/^\d+$/.test(value) ? Number(value) : undefined);
  const result = checkGradleDiagnostics({
    log, commandExitCode: exitCode(options['exit-code']), captureExitCode: exitCode(options['capture-exit-code']),
    exceptions, rootDir: options.root, gradleVersion: options['gradle-version'], encodingValid: bytes ? isUtf8(bytes) : false,
  });
  result.producer = options.producer;
  result.log = bytes ? { bytes: bytes.length, sha256: createHash('sha256').update(bytes).digest('hex') } : null;
  if (errors.length) {
    result.ok = false;
    result.errors.push(...errors);
  }
  // A failed/missing producer cannot leave stale successful evidence behind.
  writeFileSync(resolve(options.report, 'raw.log'), bytes ?? '');
  const summary = renderSummary(result);
  writeFileSync(resolve(options.report, 'summary.md'), summary);
  writeFileSync(resolve(options.report, 'diagnostics.json'), `${JSON.stringify(result, null, 2)}\n`);
  if (process.env.GITHUB_STEP_SUMMARY) appendFileSync(process.env.GITHUB_STEP_SUMMARY, summary);
  console.log(summary);
  if (!result.ok) process.exitCode = 1;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try { main(process.argv.slice(2)); }
  catch (error) { console.error(errorMessage(error)); process.exitCode = 1; }
}
