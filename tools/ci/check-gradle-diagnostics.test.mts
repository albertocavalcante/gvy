// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { collectDiagnostics, checkGradleDiagnostics, GRADLE_DOCS_VERSION_TOKEN, loadNativeDiagnosticPolicy, readWrapperGradleVersion, renderSummary, validateNativeDiagnosticPolicy } from './check-gradle-diagnostics.mts';
import type { CheckGradleDiagnosticsInput, GradleDiagnosticsReport } from './check-gradle-diagnostics.mts';
import { evaluate, expandDiagnosticExceptions } from './bazel-diagnostics.mts';

const now = new Date('2026-11-11T00:00:00Z');
const warning = "The ReportingExtension.file(String) method has been deprecated. This is scheduled to be removed in Gradle 10.";
const diagnostic = `[project :] ${warning}`;
const exception = {
  diagnostic,
  owner: 'build maintainers',
  issue: 'https://github.com/albertocavalcante/gvy/issues/1603',
  reason: 'A tested plugin calls a deprecated API.',
  nextAction: 'Verify the plugin migration.',
  acceptance: 'The plugin no longer calls the deprecated API.',
  expires: '2026-12-11',
};
const historicalVersion = '9.8.2';
const historicalOptions = { gradleVersion: historicalVersion };
const normalizeHistorical = (text: string): string => text.replaceAll(`docs.gradle.org/${historicalVersion}/userguide/`, `docs.gradle.org/${GRADLE_DOCS_VERSION_TOKEN}/userguide/`);
const collectHistorical = (log: string): string[] => collectDiagnostics(log, historicalOptions);
// Adapt immutable Gradle 9.8.2 historical fixtures to the live Gradle 9.9.4 ledger wording and codec line shifts
// (gradle/gradle v9.8.2...v9.9.4: KGP version-range wording update; CalculateArtifactsCodec.kt:71->75;
// LocalFileDependencyBackedArtifactSetCodec.kt:137->135) without altering fixture bytes or provenance hashes.
const projectHistoricalToGradle994 = (log: string): string => log
  .replaceAll('docs.gradle.org/9.8.2/userguide/', 'docs.gradle.org/9.9.4/userguide/')
  .replaceAll(
    'This enum type is used by the Kotlin Gradle Plugin 2.0.x line. Upgrade to KGP 2.1.0 or later,',
    'This enum type is used by Kotlin Gradle Plugin 2.0.0 through 2.4.x. Upgrade to KGP 2.5.0 or later,',
  )
  .replaceAll('CalculateArtifactsCodec.kt:71', 'CalculateArtifactsCodec.kt:75')
  .replaceAll('LocalFileDependencyBackedArtifactSetCodec.kt:137', 'LocalFileDependencyBackedArtifactSetCodec.kt:135');
const collectProjected994 = (log: string): string[] => collectDiagnostics(projectHistoricalToGradle994(log), { gradleVersion: '9.9.4' });
const check = (log: string | undefined, extra: Partial<CheckGradleDiagnosticsInput> = {}): GradleDiagnosticsReport => checkGradleDiagnostics({
  log, commandExitCode: 0, captureExitCode: 0, exceptions: [], now, gradleVersion: historicalVersion, ...extra,
});

test('proof-required exceptions remain unexpected in the generic evaluator', () => {
  const conditional = { ...exception, requiresProof: 'native-provisioning-v1' };
  const result = check(`> Configure project :\n${warning}\nBUILD SUCCESSFUL in 1s\n`, { exceptions: [conditional] });
  assert.equal(result.ok, false);
  assert.deepEqual(result.unexpected, [diagnostic]);
  assert.deepEqual(result.accepted, []);
});

test('conditional policy rejects absent, duplicate, expired and unrecognized metadata even without diagnostics', () => {
  const valid = loadNativeDiagnosticPolicy(now);
  for (const entries of [[], [valid[0], valid[0]], [{ ...valid[0], expires: '2026-01-01' }, valid[1]],
    [{ ...valid[0], requiresProof: 'unknown' }, valid[1]], [{ ...valid[0], extra: true }, valid[1]]]) {
    assert.throws(() => validateNativeDiagnosticPolicy(entries, now));
  }
  assert.deepEqual(validateNativeDiagnosticPolicy(valid, now), valid);
});

test('summary schema requires bound hashes and completed proof for conditional acceptance', () => {
  interface SchemaRule {
    if?: { properties?: { accepted?: { type: string; contains: { type: string; required: string[] } }; nativeProvisioning?: unknown } };
    then?: { required?: string[]; properties?: { nativeProvisioning?: { properties: { complete: { const: boolean } } }; ok?: { const: boolean } } };
  }
  const schema = JSON.parse(readFileSync(new URL('./check-gradle-diagnostics.schema.json', import.meta.url), 'utf8')) as {
    allOf: SchemaRule[];
    properties: { nativeProvisioning: { allOf: { if: { properties: { complete: { const: boolean } } }; then: { properties: Record<string, { $ref: string }> } }[] } };
    $defs: { hash: { type: string; pattern: string } };
  };
  const accepted = schema.allOf.find(rule => rule.if?.properties?.accepted)!;
  assert.equal(accepted.if?.properties?.accepted?.type, 'array');
  assert.equal(accepted.if?.properties?.accepted?.contains.type, 'object');
  assert.deepEqual(accepted.if?.properties?.accepted?.contains.required, ['requiresProof']);
  assert.deepEqual(accepted.then?.required, ['nativeProvisioning']);
  assert.equal(accepted.then?.properties?.nativeProvisioning?.properties.complete.const, true);
  const incomplete = schema.allOf.find(rule => rule.if?.properties?.nativeProvisioning)!;
  assert.equal(incomplete.then?.properties?.ok?.const, false);
  const complete = schema.properties.nativeProvisioning.allOf[0];
  assert.equal(complete.if.properties.complete.const, true);
  for (const field of ['preflightSha256', 'preliminaryDiagnosticsSha256', 'proofSha256']) {
    assert.equal(complete.then.properties[field].$ref, '#/$defs/hash');
  }
  assert.equal(schema.$defs.hash.type, 'string');
  assert.equal(schema.$defs.hash.pattern, '^[a-f0-9]{64}$');
});

test('a warning from an otherwise successful command fails', () => {
  const result = check(`> Configure project :\n${warning}\nBUILD SUCCESSFUL in 1s\n`);
  assert.equal(result.complete, true);
  assert.equal(result.ok, false);
  assert.deepEqual(result.diagnostics, [diagnostic]);
  assert.deepEqual(result.unexpected, [diagnostic]);
});

test('actual unprefixed Native bundle overwrite warnings fail with a stable emitter identity', () => {
  const fixture = readFileSync(new URL('./fixtures/gradle-native-provisioning.txt', import.meta.url), 'utf8');
  const result = check(`${fixture}\nBUILD SUCCESSFUL in 1s\n`);
  assert.equal(result.complete, true);
  assert.equal(result.ok, false);
  assert.deepEqual(result.unexpected, [
    '[emitter kotlin-native bundle provisioning] Kotlin/Native bundle directory <konan>/kotlin-native-prebuilt-linux-x86_64-2.3.0 is not empty. Native bundle files will be overwritten.',
    '[emitter kotlin-native bundle provisioning] Kotlin/Native bundle directory <konan>/kotlin-native-prebuilt-macos-aarch64-2.3.0 is not empty. Native bundle files will be overwritten.',
  ]);
  for (const header of ['> Task :launcher:downloadKotlinNativeDistribution', '> Configure project :viz:desktop']) {
    const warning = 'Kotlin/Native bundle directory C:\\Users\\runneradmin\\.konan\\kotlin-native-prebuilt-windows-x86_64-2.3.0 is not empty. Native bundle files will be overwritten.';
    const variant = check(`${header}\n${warning}\nBUILD SUCCESSFUL in 1s\n`);
    assert.equal(variant.ok, false);
    assert.deepEqual(variant.unexpected, [
      '[emitter kotlin-native bundle provisioning] Kotlin/Native bundle directory <konan>/kotlin-native-prebuilt-windows-x86_64-2.3.0 is not empty. Native bundle files will be overwritten.',
    ]);
  }
});

test('Native bundle warnings preserve unknown paths and versions and do not borrow another diagnostic', () => {
  for (const path of ['/private/custom/bundle', '/home/runner/.konan/kotlin-native-prebuilt-linux-x86_64-2.4.0']) {
    const result = check(`> Task :launcher:downloadKotlinNativeDistribution\nKotlin/Native bundle directory ${path} is not empty. Native bundle files will be overwritten.\nwarning: a separate compiler diagnostic\nBUILD SUCCESSFUL in 1s\n`);
    assert.equal(result.ok, false);
    assert.equal(result.unexpected.length, 2);
    assert.ok(result.unexpected.some(line => line.startsWith('[emitter kotlin-native bundle provisioning]')));
    assert.ok(result.unexpected.includes('[task :launcher:downloadKotlinNativeDistribution] warning: a separate compiler diagnostic'));
  }
});

// Gradle 9.8.2 HealthExpirationStrategy advice captured from the unit producer.
const daemonMemoryAdvice = [
  'The Daemon will expire after the build after running out of JVM Metaspace.',
  'The project memory settings are likely not configured or are configured to an insufficient value.',
  'The daemon will restart for the next build, which may increase subsequent build times.',
  "These settings can be adjusted by setting 'org.gradle.jvmargs' in 'gradle.properties'.",
  "The currently configured max heap space is '4 GiB' and the configured max metaspace is '1 GiB'.",
  'For more information on how to set these values, please refer to https://docs.gradle.org/9.8.2/userguide/build_environment.html#sec:configuring_jvm_memory in the Gradle documentation.',
  "To disable this warning, set 'org.gradle.daemon.performance.disable-logging=true'.",
  'Daemon will be stopped at the end of the build after running out of JVM Metaspace',
];
const daemonDiagnostic = (line: string): string => `[gradle daemon] ${line}`;

test('actual plain daemon memory advice fails a successful command without borrowing the nearest task identity', () => {
  for (const header of ['> Task :gls:processTestResources', '> Task :fmt:koverFindJar', '> Configure project :schemas']) {
    const result = check(`${header}\n${daemonMemoryAdvice.join('\n')}\nBUILD SUCCESSFUL in 1s\n`);
    assert.equal(result.commandExitCode, 0);
    assert.equal(result.complete, true);
    assert.equal(result.ok, false);
    assert.deepEqual(result.diagnostics, daemonMemoryAdvice.map(daemonDiagnostic).sort());
    assert.deepEqual(result.unexpected, result.diagnostics);
    assert.ok(result.diagnostics.includes(daemonDiagnostic(daemonMemoryAdvice[4])));
  }
});

test('each known daemon memory or GC expiry and stop variant is independently accountable', async t => {
  const reasons = [
    'after running out of JVM heap space',
    'after running out of JVM Metaspace',
    'after running out of JVM heap space and after running out of JVM Metaspace',
    'since the JVM garbage collector is thrashing',
    'since the JVM garbage collector is thrashing and after running out of JVM Metaspace',
  ];
  for (const reason of reasons) {
    const immediate = reason.startsWith('since');
    const variants = [
      `The Daemon will expire ${immediate ? 'immediately' : 'after the build'} ${reason}.`,
      `${immediate ? 'Daemon is stopping immediately' : 'Daemon will be stopped at the end of the build'} ${reason}`,
    ];
    for (const line of variants) await t.test(line, () => {
      const result = check(`> Task :parser:core:test\n${line}\nBUILD SUCCESSFUL in 1s\n`);
      assert.equal(result.complete, true);
      assert.equal(result.ok, false);
      assert.deepEqual(result.unexpected, [daemonDiagnostic(line)]);
    });
  }
});

test('daemon advice continuation lines retain exact settings even when task headers interleave', () => {
  const lines = [...daemonMemoryAdvice.slice(1, 7), 'The memory settings for this project must be adjusted to avoid this failure.'];
  for (const line of lines) {
    const result = check(`> Task :gls:test\nSomeTest STANDARD_OUT\n    expected test text\n> Task :common:compileKotlin\n${line}\nBUILD SUCCESSFUL in 1s\n`);
    assert.equal(result.ok, false, line);
    assert.deepEqual(result.diagnostics, [daemonDiagnostic(line)]);
  }
  const settings = "The currently configured max heap space is '512 MiB' and the configured max metaspace is 'unknown'.";
  assert.deepEqual(collectDiagnostics(settings + '\n'), [daemonDiagnostic(settings)]);
});

test('captured daemon-looking test output and normal daemon lifecycle text are not tool memory advice', () => {
  const captured = '> Task :gls:test\nSomeTest > memory fixture STANDARD_ERROR\n' +
    daemonMemoryAdvice.map(line => `    ${line}`).join('\n') + '\n' +
    'OtherTest STANDARD_OUT\n    The memory settings for this project must be adjusted to avoid this failure.\n' +
    'OtherTest > The Daemon will expire after running out of JVM Metaspace() PASSED\n';
  const ordinary = 'Daemon will be stopped at the end of the build\n' +
    'The Daemon will expire after the build after being idle.\n' +
    'Daemon is stopping immediately stop command received\n' +
    'The currently configured max heap space is adequate.\n';
  assert.deepEqual(collectDiagnostics(captured + ordinary), []);
  assert.equal(check(captured + ordinary + 'BUILD SUCCESSFUL in 1s\n').ok, true);
  const actual = daemonMemoryAdvice[0];
  assert.deepEqual(collectDiagnostics(captured + actual + '\n'), [daemonDiagnostic(actual)]);
  const compiler = `> Task :gls:compileKotlin\nw: ${actual}\n`;
  assert.deepEqual(collectDiagnostics(compiler), [`[task :gls:compileKotlin] w: ${actual}`]);
});

test('a failed command retains all warnings with complete failure evidence', () => {
  const result = check(`> Configure project :\n${warning}\nBUILD FAILED in 1s\n`, {
    commandExitCode: 1, exceptions: [exception],
  });
  assert.equal(result.complete, true);
  assert.equal(result.ok, false);
  assert.equal(result.commandExitCode, 1);
  assert.deepEqual(result.diagnostics, [diagnostic]);
  assert.equal(result.accepted.length, 1);
});

test('missing, empty, truncated, conflicting and failed captures cannot pass', () => {
  for (const log of [undefined, '', '> Task :gls:compileKotlin\nw: warning\n',
    'BUILD SUCCESSFUL in 1s', 'BUILD SUCCESSFUL in 1s\nBUILD FAILED in 1s\n',
    'BUILD SUCCESSFUL in 1s\n> Task :gls:compileKotlin\n']) {
    assert.equal(check(log).complete, false, JSON.stringify(log));
    assert.equal(check(log).ok, false, JSON.stringify(log));
  }
  assert.equal(check('BUILD SUCCESSFUL in 1s\n', { captureExitCode: 1 }).complete, false);
  assert.equal(check('BUILD FAILED in 1s\n').complete, false);
  assert.equal(check('BUILD SUCCESSFUL in 1s\n', { commandExitCode: 1 }).complete, false);
  assert.equal(check('BUILD SUCCESSFUL in 1s\n', { commandExitCode: undefined }).complete, false);
  assert.equal(check('BUILD SUCCESSFUL in 1s\n', { captureExitCode: undefined }).complete, false);
});

test('NUL bytes cannot hide daemon health advice or produce complete evidence', () => {
  const warning = daemonMemoryAdvice[0];
  const cases = [
    `git-entry\0tail\n${warning}\n`,
    `${warning}\ngit-entry\0tail\n`,
    `\0${warning}\n`,
    `${warning}\0\n`,
  ];
  for (const [index, output] of cases.entries()) {
    const result = check(output + 'BUILD SUCCESSFUL in 1s\n');
    assert.equal(result.ok, false, `NUL case ${index}`);
    assert.equal(result.complete, false, `NUL case ${index}`);
    assert.match(result.errors.join(' '), /invalid encoding or non-plain console output/);
    if (index < 2) assert.deepEqual(result.unexpected, [daemonDiagnostic(warning)]);
  }
  assert.equal(check('BUILD SUCCESSFUL in 1s\n').ok, true);
});

test('preserves project, task and source identity while normalizing only the checkout root and ANSI', () => {
  const rootDir = '/work/gvy';
  const log = '> Configure project :schemas\n' + warning + '\n' + warning + '\n' +
    '> Configure project :indexer:scip\n' + warning + '\n' +
    '> Task :gls:compileKotlin\n\x1b[33mw: file:///work/gvy/gls/src/Foo.kt:4:3 Deprecated in Java\x1b[0m\n' +
    'w: file:///work/gvy/gls/src/Foo.kt:4:3 Deprecated in Java\n' +
    '> Task :gls:compileTestKotlin\nw: file:///work/gvy/gls/src/Foo.kt:4:3 Deprecated in Java\n' +
    'w: file:///work/gvy/gls/src/Other.kt:4:3 Deprecated in Java\n';
  const diagnostics = collectDiagnostics(log, { rootDir });
  assert.equal(diagnostics.length, 5);
  assert.ok(diagnostics.includes('[project :schemas] ' + warning));
  assert.ok(diagnostics.includes('[project :indexer:scip] ' + warning));
  assert.ok(diagnostics.includes('[task :gls:compileKotlin] w: gls/src/Foo.kt:4:3 Deprecated in Java'));
  assert.equal(check(log + 'BUILD SUCCESSFUL in 1s\n', {
    rootDir, exceptions: [{ ...exception, diagnostic: diagnostics[0] }],
  }).unexpected.length, 4);
});

test('the same deprecated API in a different plugin origin is new debt', () => {
  const prefix = `> Configure project :\n${warning}\n\tat org.gradle.api.reporting.ReportingExtension.file(ReportingExtension.java:102)\n`;
  const first = collectDiagnostics(`${prefix}\tat io.gitlab.arturbosch.detekt.DetektPlugin.apply(DetektPlugin.kt:28)\n`);
  const other = collectDiagnostics(`${prefix}\tat other.Plugin.apply(Plugin.kt:28)\n`);
  assert.deepEqual(first, [`${diagnostic} [origin io.gitlab.arturbosch.detekt.DetektPlugin.apply(DetektPlugin.kt:28)]`]);
  assert.notDeepEqual(first, other);
  const result = check(`${prefix}\tat other.Plugin.apply(Plugin.kt:28)\nBUILD SUCCESSFUL in 1s\n`, {
    exceptions: [{ ...exception, diagnostic: first[0] }],
  });
  assert.equal(result.unexpected.length, 1);
});

test('captures actual Gradle 9 API, Kotlin plugin/compiler, javac and raw JVM warning formats', () => {
  const log = readFileSync(new URL('./fixtures/gradle-tool-warnings.txt', import.meta.url), 'utf8');
  const diagnostics = collectDiagnostics(log);
  assert.equal(diagnostics.length, 12);
  for (const value of ['ReportingExtension.file', 'Configuration.setVisible', 'by extra', 'by creating',
    'by registering', 'archives configuration', 'HotReloadUsageType', 'Kotlin compiler', 'Foo.kt',
    '[removal]', 'OpenJDK', 'Deprecated Gradle features']) {
    assert.ok(diagnostics.some(line => line.includes(value)), value);
  }
  assert.ok(diagnostics.some(line => line.endsWith('[source gls/build.gradle.kts:34]')));
});

test('semantic LSP payloads, passing-test names and runtime logger output belong to the harness producer', () => {
  const log = '> Task :tests:e2eTest\n' +
    'LoggingConfigTest > third party dependencies stay at WARN() PASSED\n' +
    'DocTest > deprecated method shows warning() PASSED\n' +
    'DocTest > the API is deprecated() PASSED\n' +
    '    11:23:40.078 WARN  FixtureTest - Deliberate failure\n' +
    '    WARNING: intentional test input\n' +
    '    11:23:41.293 INFO Factory - [server:fixture] 11:23:41,037 |-WARN in LoggerContext - mismatch\n' +
    '    Diagnostic [severity = Warning, message = deprecated API]\n' +
    '    deprecated = null\n' +
    'BUILD SUCCESSFUL in 1s\n';
  assert.deepEqual(collectDiagnostics(log), []);
});

test('captured compiler-shaped test payloads stay separate while genuine subsequent compiler warnings fail', () => {
  const captured = '> Task :gls:test\n' +
    'SomeTest > expected warning STANDARD_ERROR\n' +
    '    w: expected negative-test compiler warning\n' +
    '    gls/src/Fixture.kt:4:3: warning: expected negative-test compiler warning\n' +
    'OtherTest STANDARD_OUT\n' +
    '    w: expected class-level captured warning\n';
  assert.equal(check(captured + 'BUILD SUCCESSFUL in 1s\n').ok, true);
  const diagnostics = collectDiagnostics(captured +
    'SomeTest > expected warning PASSED\n' +
    '    w: warning outside captured output\n' +
    '> Task :gls:compileKotlin\n' +
    '    gls/src/Real.kt:4:3: warning: actual compiler warning\n' +
    '> Task :gls:test\nOtherTest > expected warning STANDARD_OUT\n    w: expected again\n' +
    '> Configure project :other\nw: actual plugin warning\n');
  assert.deepEqual(diagnostics, [
    '[project :other] w: actual plugin warning',
    '[task :gls:compileKotlin] gls/src/Real.kt:4:3: warning: actual compiler warning',
    '[task :gls:test] w: warning outside captured output',
  ]);
});

test('a legitimate Unicode replacement character is valid log text', () => {
  assert.equal(check('> Task :gls:test\nSomeTest > replacement STANDARD_OUT\n    replacement character: \ufffd\nBUILD SUCCESSFUL in 1s\n').ok, true);
});

test('warning prefixes take precedence over class-level captured-output and test-status headers', () => {
  const log = '> Task :gls:compileKotlin\nw: STANDARD_OUT\nWARNING: STANDARD_ERROR\nWARN: PASSED\nWARNING STANDARD_OUT\nwarning: STARTED\nBUILD SUCCESSFUL in 1s\n';
  const result = check(log);
  assert.equal(result.ok, false);
  assert.deepEqual(result.unexpected, [
    '[task :gls:compileKotlin] WARN: PASSED',
    '[task :gls:compileKotlin] WARNING STANDARD_OUT',
    '[task :gls:compileKotlin] WARNING: STANDARD_ERROR',
    '[task :gls:compileKotlin] w: STANDARD_OUT',
    '[task :gls:compileKotlin] warning: STARTED',
  ]);
});

test('validates exact owned exceptions including cached-out and expired debt', () => {
  assert.equal(check(`> Configure project :\n${warning}\nBUILD SUCCESSFUL in 1s\n`, {
    exceptions: [exception],
  }).ok, true);
  const cached = check('BUILD SUCCESSFUL in 1s\n', { exceptions: [exception] });
  assert.deepEqual(cached.exceptions, [exception]);
  assert.equal(cached.ok, true);
  assert.equal(check('BUILD SUCCESSFUL in 1s\n', {
    exceptions: [{ ...exception, expires: '2026-11-10' }],
  }).ok, false);
  assert.equal(check('BUILD SUCCESSFUL in 1s\n', { exceptions: [{ diagnostic }] }).ok, false);
});

test('a new warning fails even when all previous diagnostics are excepted', () => {
  const result = check(`> Configure project :\n${warning}\n> Task :gls:test\n⚠️ SLOW TEST: Suite.test took 61000ms\nBUILD SUCCESSFUL in 1s\n`, {
    exceptions: [exception],
  });
  assert.equal(result.ok, false);
  assert.equal(result.accepted.length, 1);
  assert.deepEqual(result.unexpected, ['[task :gls:test] ⚠️ SLOW TEST: Suite.test took 61000ms']);
});

test('retired Spotless provisioning warnings fail in project and formatter task contexts', () => {
  const fixture = readFileSync(new URL('./fixtures/gradle-spotless-retired.txt', import.meta.url), 'utf8');
  const exceptions = expandDiagnosticExceptions(JSON.parse(readFileSync(new URL('./gradle-diagnostics.json', import.meta.url), 'utf8')));
  for (const log of [fixture, fixture.replace('> Configure project :viz:desktop', '> Task :gls:spotlessKotlinGradle')]) {
    const result = check(log + 'BUILD SUCCESSFUL in 1s\n', { exceptions });
    assert.equal(result.ok, false);
    assert.equal(result.unexpected.length, 1);
    assert.match(result.unexpected[0], /GradleProvisioner\.java:124/);
  }
});

test('the inspected pinned-plugin trace rejects retired KGP 2.3.0 debt while retaining remaining Detekt/Kover/Compose exceptions', () => {
  const log = readFileSync(new URL('./fixtures/gradle-plugin-origins.txt', import.meta.url), 'utf8');
  const exceptions = expandDiagnosticExceptions(JSON.parse(readFileSync(new URL('./gradle-diagnostics.json', import.meta.url), 'utf8')));
  const result = check(log, { exceptions });
  assert.equal(result.ok, false);
  assert.equal(result.diagnostics.length, 28);
  assert.equal(result.accepted.length, 11);
  assert.equal(result.unexpected.length, 17);
  assert.ok(result.unexpected.every(line => line.startsWith('[emitter kotlin-gradle-plugin] ')));
  // This trace predates :launcher and :common:concurrent, so :viz:ast-model was then the first multiplatform project
  // and :build-tool the first JVM one. Their shared KGP and Kover call sites still keep emitter identity.
  assert.equal(result.diagnostics.some(line => /^\[project :(?:build-tool|viz:ast-model)\] .*\[origin (?:org\.jetbrains\.kotlin\.gradle|kotlinx\.kover\.gradle)\./.test(line)), false);
  const nonKgp = result.diagnostics.filter(line => !line.startsWith('[emitter kotlin-gradle-plugin] '));
  assert.equal(evaluate(nonKgp, exceptions, now).ok, true);
  assert.equal(evaluate(nonKgp, exceptions, new Date('2027-03-01T23:59:59Z')).ok, true, 'valid through its expiry day');
  assert.equal(check(log.replaceAll('DetektPlugin.kt:28', 'DetektPlugin.kt:29'), { exceptions }).unexpected.length, 18);
  assert.equal(check(log.replace('> Configure project :viz:desktop', '> Configure project :other'), { exceptions }).unexpected.length, 19);
  assert.equal(check('BUILD SUCCESSFUL in 1s\n', { exceptions, now: new Date('2027-03-02T00:00:00Z') }).ok, false);
});

const koverLazyLog = readFileSync(new URL('./fixtures/gradle-kover-lazy-visibility.txt', import.meta.url), 'utf8');
const koverVisibilityMessage = `The Configuration.setVisible(boolean) method has been deprecated. This is scheduled to be removed in Gradle 11. Consult the upgrading guide for further information: https://docs.gradle.org/${GRADLE_DOCS_VERSION_TOKEN}/userguide/upgrading_version_9.html#deprecate-visible-property`;
const koverLazyOrigins = [
  'kotlinx.kover.gradle.plugin.appliers.artifacts.AbstractVariantArtifacts$2.execute(AbstractVariantArtifacts.kt:52)',
  'kotlinx.kover.gradle.plugin.commons.ConfigurationsKt.asConsumer(Configurations.kt:141)',
];
const koverLazyDiagnostics = koverLazyOrigins.map(origin => `[emitter kover lazy configuration] ${koverVisibilityMessage} [origin ${origin}]`);

test('cold Kover traces after project evaluation use their proven lazy emitter instead of the last project', () => {
  const provenance = JSON.parse(readFileSync(new URL('./fixtures/gradle-kover-lazy-provenance.json', import.meta.url), 'utf8')) as { source: { sha256: string; bytes: number }; sourceTree: string; runId: string; runAttempt: number; fixture: { sha256: string; events: number } };
  assert.equal(provenance.source.sha256, 'a9faf2df0fcafd62cca454670ad142c8cde864c0eb8411209e0394d353b0d0f8');
  assert.equal(provenance.source.bytes, 782340);
  assert.equal(provenance.sourceTree, '723dc26257397a36d8a5148f98874ee838d28b31');
  assert.equal(provenance.runId, '43243639625');
  assert.equal(provenance.runAttempt, 1);
  assert.equal(createHash('sha256').update(koverLazyLog).digest('hex'), provenance.fixture.sha256);
  assert.equal(koverLazyLog.match(/^The Configuration.setVisible/gm)?.length, provenance.fixture.events);
  assert.ok(koverLazyLog.includes('All projects evaluated.'));
  assert.ok(koverLazyLog.includes("Selected primary task 'harnessTest' from project :tests"));
  assert.ok(!koverLazyLog.includes('BUILD SUCCESSFUL'), 'captured snippets do not invent completion');
  for (const header of ['> Configure project :refactor:openrewrite:rewrite-codenarc', '> Configure project :viz:desktop',
    '> Configure project :unrelated', '> Task :tests:harnessTest', '']) {
    const log = koverLazyLog.replace('> Configure project :refactor:openrewrite:rewrite-codenarc', header);
    assert.deepEqual(collectHistorical(log), koverLazyDiagnostics, header);
  }
});

test('only the two exact Kover messages and origins use the migrated debt keys', () => {
  const exceptions = expandDiagnosticExceptions(JSON.parse(readFileSync(new URL('./gradle-diagnostics.json', import.meta.url), 'utf8')));
  const result = check(`${koverLazyLog}BUILD SUCCESSFUL in 1s\n`, { exceptions });
  assert.equal(result.ok, true);
  assert.equal(result.accepted.length, 2);
  assert.deepEqual(result.unexpected, []);
  const failed = check(`${koverLazyLog}BUILD FAILED in 1s\n`, { exceptions, commandExitCode: 1 });
  assert.equal(failed.complete, true);
  assert.equal(failed.ok, false);
  assert.deepEqual(failed.unexpected, []);
  assert.deepEqual(failed.errors, ['Gradle command failed with exit 1']);
  const untracked = check(`${koverLazyLog}BUILD SUCCESSFUL in 1s\n`);
  assert.equal(untracked.ok, false);
  assert.deepEqual(untracked.unexpected, koverLazyDiagnostics);
  const expired = check(`${koverLazyLog}BUILD SUCCESSFUL in 1s\n`, { exceptions, now: new Date('2027-03-02T00:00:00Z') });
  assert.equal(expired.ok, false);
});

test('unknown Kover origins, messages, versions and first-party callers remain unexpected', () => {
  const exceptions = expandDiagnosticExceptions(JSON.parse(readFileSync(new URL('./gradle-diagnostics.json', import.meta.url), 'utf8')));
  const changed = [
    ['AbstractVariantArtifacts.kt:52', 'AbstractVariantArtifacts.kt:53'],
    ['Configurations.kt:141', 'Configurations.kt:142'],
    ['ConfigurationsKt.asConsumer', 'ConfigurationsKt.otherConsumer'],
    ['setVisible(boolean)', 'setVisible(String)'],
    ['Gradle 11.', 'Gradle 12.'],
    ['gradle.org/9.8.2/', 'gradle.org/9.9.0/'],
    [koverLazyOrigins[0], 'other.Plugin.configure(Plugin.kt:52)'],
    [`\tat ${koverLazyOrigins[0]}\n`, ''],
    [koverLazyOrigins[1], 'Build_gradle.configure(build.gradle.kts:25)'],
  ];
  for (const [before, after] of changed) {
    const result = check(koverLazyLog.replaceAll(before, after) + 'BUILD SUCCESSFUL in 1s\n', { exceptions });
    assert.equal(result.ok, false, `${before} -> ${after}`);
    assert.ok(result.unexpected.length >= 1, `${before} -> ${after}`);
  }
  const adjacent = collectHistorical(`${koverLazyLog}WARNING: unrelated diagnostic\n`);
  assert.ok(adjacent.includes('[project :refactor:openrewrite:rewrite-codenarc] WARNING: unrelated diagnostic'));
});

test('Gradle docs URL normalization binds strictly to the configured wrapper Gradle version (#2874)', () => {
  assert.equal(readWrapperGradleVersion(process.cwd()), '9.9.4');
  const exceptions = gradleExceptions();
  const log994 = koverLazyLog.replaceAll('docs.gradle.org/9.8.2/userguide/', 'docs.gradle.org/9.9.4/userguide/') + 'BUILD SUCCESSFUL in 1s\n';
  assert.equal(check(log994, { exceptions, gradleVersion: '9.9.4' }).ok, true);
  assert.equal(check(log994, { exceptions, gradleVersion: '9.9.4' }).accepted.length, 2);
  // Stale 9.8.2 or unrelated 9.9.0 docs URLs stay unexpected when the wrapper is at 9.9.4.
  assert.equal(check(`${koverLazyLog}BUILD SUCCESSFUL in 1s\n`, { exceptions, gradleVersion: '9.9.4' }).ok, false);
  assert.equal(
    check(log994.replaceAll('docs.gradle.org/9.9.4/userguide/', 'docs.gradle.org/9.9.0/userguide/'), { exceptions, gradleVersion: '9.9.4' }).ok,
    false,
  );
  // Missing/null Gradle version never normalizes docs URLs.
  assert.equal(check(log994, { exceptions, gradleVersion: null }).ok, false);
});

const wireRoot = '/workspace/gvy';
const wireLog = readFileSync(new URL('./fixtures/gradle-wire-warnings.txt', import.meta.url), 'utf8');
const wireSuccess = wireLog.replace('BUILD FAILED', 'BUILD SUCCESSFUL');
const wireDiagnostics = [
  "[task :indexer:scip:compileKotlin] w: indexer/scip/build/generated/source/wire/scip/Descriptor.kt:226:9 Duplicate branch condition in 'when'.",
  "[task :indexer:scip:compileKotlin] w: indexer/scip/build/generated/source/wire/scip/Occurrence.kt:349:57 Unnecessary non-null assertion (!!) on a non-null receiver of type 'MutableList<Int>'.",
  "[task :indexer:scip:compileKotlin] w: indexer/scip/build/generated/source/wire/scip/Occurrence.kt:368:67 Unnecessary non-null assertion (!!) on a non-null receiver of type 'MutableList<Int>'.",
  "[task :indexer:scip:compileKotlin] w: indexer/scip/build/generated/source/wire/scip/SyntaxKind.kt:194:7 Duplicate branch condition in 'when'.",
  "[task :indexer:scip:compileKotlin] w: indexer/scip/build/generated/source/wire/scip/SyntaxKind.kt:205:7 Duplicate branch condition in 'when'.",
];
const gradleExceptions = () => expandDiagnosticExceptions(JSON.parse(readFileSync(new URL('./gradle-diagnostics.json', import.meta.url), 'utf8')));

const nativeLogs = ['linux-x64', 'macos-arm64'].map(platform =>
  readFileSync(new URL(`./fixtures/gradle-native-${platform}.txt`, import.meta.url), 'utf8'));
const nativeCodecOrigins = [
  'org.gradle.internal.serialize.codecs.dm.transform.CalculateArtifactsCodec.decode(CalculateArtifactsCodec.kt:71)',
  'org.gradle.internal.serialize.codecs.dm.transform.DefaultTransformCodec.decode(DefaultTransformCodec.kt:65)',
  'org.gradle.internal.serialize.codecs.dm.transform.DefaultTransformCodec.decode(DefaultTransformCodec.kt:66)',
];
const nativeDownloadOrigin = 'org.jetbrains.kotlin.gradle.targets.native.toolchain.KotlinNativeBundleArtifactFormat$addKotlinNativeBundleConfiguration$1$1.execute(KotlinNativeBundleArtifactFormat.kt:79)';

test('historical Native fixtures retain all thirteen events per OS and bind to the actual source and job logs', () => {
  const provenance = JSON.parse(readFileSync(new URL('./fixtures/gradle-native-provenance.json', import.meta.url), 'utf8')) as { sourceHead: string; testedSha: string; runId: string; runAttempt: number; fixtures: { file: string; sha256: string; events: { eventId: string; origin: string }[] }[] };
  assert.equal(provenance.sourceHead, '0408df0fece209f36f06ec31c3bd040d98ace5df');
  assert.equal(provenance.testedSha, '4503e6ef826ea88063f7d973535daed8497c06c0');
  assert.equal(provenance.runId, '43159076362');
  assert.equal(provenance.runAttempt, 1);
  for (const [index, log] of nativeLogs.entries()) {
    const fixture = provenance.fixtures[index];
    assert.equal(createHash('sha256').update(log).digest('hex'), fixture.sha256);
    assert.equal(fixture.events.length, 13);
    assert.equal(log.match(/^.*\bhas been deprecated\b.*$/gm)?.length, 13);
    assert.equal(log.includes('BUILD SUCCESSFUL'), false, 'selective traces do not invent command completion');
    const diagnostics = collectHistorical(log);
    assert.equal(diagnostics.length, 13, fixture.file);
    for (const event of fixture.events) {
      assert.ok(diagnostics.some(line => line.endsWith(`[origin ${event.origin}]`)), event.eventId);
    }
    for (const origin of nativeCodecOrigins) {
      assert.equal(diagnostics.filter(line => line.endsWith(`[origin ${origin}]`)).length, 1, origin);
    }
  }
  const [linux, macos] = nativeLogs.map(log => collectHistorical(log));
  assert.equal(linux.filter(value => macos.includes(value)).length, 12);
  assert.equal(new Set([...linux, ...macos]).size, 14);
});

test('out-of-band Native download and codec events use emitter identity instead of the last unrelated project', () => {
  for (const log of nativeLogs) {
    const diagnostics = collectHistorical(log);
    assert.deepEqual(collectHistorical(log.replace('> Configure project :viz:desktop', '> Configure project :unrelated')), diagnostics);
    assert.deepEqual(collectHistorical(log.replace('> Configure project :viz:desktop', '> Task :unrelated:work')), diagnostics);
    assert.deepEqual(collectHistorical(log.replace('> Configure project :viz:desktop\n', '')), diagnostics);
    const download = diagnostics.find(line => line.endsWith(`[origin ${nativeDownloadOrigin}]`));
    assert.ok(download?.startsWith('[emitter kotlin-native bundle configuration] '));
    const codecs = diagnostics.filter(line => nativeCodecOrigins.some(origin => line.endsWith(`[origin ${origin}]`)));
    assert.equal(codecs.length, 3);
    assert.ok(codecs.every(line => line.startsWith('[emitter gradle configuration-cache] ')));
    assert.equal(diagnostics.filter(line => line.startsWith('[emitter kotlin-gradle-plugin] ')).length, 9);
    assert.equal(diagnostics.some(line => line.startsWith('[project :')), false);
  }
});

// Main CI configures :launcher before :common:concurrent. Both run the same Kotlin plugin code, and Gradle logs each
// distinct deprecation and stack once per build, so the shared call sites print under whichever project comes first.
const concurrentVisibilityOrigins = [
  'org.jetbrains.kotlin.gradle.plugin.mpp.compilationImpl.factory.KotlinCompilationDependencyConfigurationsFactoriesKt.KotlinCompilationDependencyConfigurationsContainer(KotlinCompilationDependencyConfigurationsFactories.kt:172)',
  'org.jetbrains.kotlin.gradle.targets.CreateTargetConfigurationsSideEffectKt$CreateTargetConfigurationsSideEffect$1.invoke(CreateTargetConfigurationsSideEffect.kt:64)',
];
const nativeVisibilityMessage = nativeLogs[0].split('\n').find(line => line.startsWith('The Configuration.setVisible')) ?? '';
const normalizedNativeVisibilityMessage = normalizeHistorical(nativeVisibilityMessage);
const concurrentVisibilityEvents = concurrentVisibilityOrigins.map(origin => `${nativeVisibilityMessage}\n` +
  '\tat org.gradle.api.internal.artifacts.configurations.DefaultConfiguration.setVisible(DefaultConfiguration.java:376)\n' +
  `\tat ${origin}\n`).join('');

test('shared Kotlin plugin call sites keep their identity when another Kotlin project configures first and fail once retired', () => {
  const exceptions = gradleExceptions();
  for (const log of nativeLogs) {
    const launcherFirst = `${log}> Configure project :common:concurrent\n${concurrentVisibilityEvents}`;
    const concurrentFirst = log
      .replace('> Configure project :launcher\n', `> Configure project :common:concurrent\n${concurrentVisibilityEvents}`)
      .replace('> Configure project :viz:desktop\n', '> Configure project :launcher\n> Configure project :viz:desktop\n');
    assert.ok(concurrentFirst.startsWith('> Configure project :common:concurrent\n'));
    const expected = collectHistorical(launcherFirst);
    const flipped = collectHistorical(concurrentFirst);
    assert.deepEqual(flipped, expected);
    assert.equal(flipped.some(line => /^\[project :(?:launcher|common:concurrent)\] /.test(line)), false);
    for (const diagnostics of [expected, flipped]) {
      const result = evaluate(diagnostics.map(d => projectHistoricalToGradle994(d)), exceptions, now);
      assert.equal(result.accepted.length, 0);
      assert.equal(result.unexpected.length, diagnostics.length);
    }
  }
});

// :build-tool is the first subproject to apply both the Kotlin JVM plugin and Kover, so it owns their shared call sites.
// A new project that sorts and configures before it, such as :analysis, would take them over.
test('shared Kotlin plugin and Kover call sites keep their identity when another JVM project configures first', () => {
  const exceptions = gradleExceptions();
  const log = readFileSync(new URL('./fixtures/gradle-plugin-origins.txt', import.meta.url), 'utf8');
  const header = '> Configure project :build-tool\n';
  assert.ok(log.includes(header));
  const expected = collectHistorical(log);
  const flipped = collectHistorical(log.replace(header, '> Configure project :analysis\n').replace('> Configure project :gls\n', `${header}> Configure project :gls\n`));
  assert.deepEqual(flipped, expected);
  assert.equal(flipped.some(line => /^\[project :(?:analysis|build-tool)\] /.test(line)), false);
  for (const diagnostics of [expected, flipped]) {
    const result = evaluate(diagnostics, exceptions, now);
    assert.equal(result.accepted.length, 11);
    assert.equal(result.unexpected.length, 17);
  }
  const movedKover = evaluate(collectHistorical(log.replaceAll('PrepareKover.kt:51', 'PrepareKover.kt:52')), exceptions, now).unexpected;
  assert.equal(movedKover.length, 18);
  assert.ok(movedKover.some(line => line.startsWith('[emitter kover] ') && line.includes('PrepareKover.kt:52')));
});

test('retired KGP 2.3.0 Native deprecations all fail against the live Kotlin 2.5.0 ledger', () => {
  const exceptions = gradleExceptions();
  const diagnostics = [...new Set(nativeLogs.flatMap(log => collectProjected994(log)))].sort();
  assert.equal(diagnostics.length, 14);
  const nativeExceptions = exceptions.filter(entry => diagnostics.includes(entry.diagnostic));
  assert.equal(nativeExceptions.length, 0);
  const result = evaluate(diagnostics, exceptions, now);
  assert.equal(result.ok, false);
  assert.equal(result.accepted.length, 0);
  assert.equal(result.unexpected.length, 14);
  assert.equal(evaluate(collectHistorical(nativeLogs[0]), exceptions, now).ok, false);
});

test('only frames inside the Kotlin plugin and Kover Gradle packages take a shared plugin emitter', () => {
  const [log] = nativeLogs;
  const lookalike = collectHistorical(log.replaceAll('org.jetbrains.kotlin.gradle.targets.native.internal.CInteropConfigurationsKt',
    'org.jetbrains.kotlin.gradlex.CInteropConfigurationsKt'));
  assert.ok(lookalike.includes(
    `[project :launcher] ${normalizedNativeVisibilityMessage} [origin org.jetbrains.kotlin.gradlex.CInteropConfigurationsKt.locateOrCreateCInteropDependencyConfiguration(CInteropConfigurations.kt:54)]`,
  ));
  const frames = {
    'org.jetbrains.kotlin.gradle.plugin.Shared.apply(Shared.kt:1)': 'emitter kotlin-gradle-plugin',
    'kotlinx.kover.gradle.plugin.Shared.apply(Shared.kt:1)': 'emitter kover',
    'org.jetbrains.kotlin.gradlex.Lookalike.apply(Lookalike.kt:1)': 'project :build-tool',
    'org.jetbrains.kotlinx.gradle.Lookalike.apply(Lookalike.kt:1)': 'project :build-tool',
    'kotlinx.kover.gradlex.Lookalike.apply(Lookalike.kt:1)': 'project :build-tool',
    'kotlinx.kover.features.jvm.Lookalike.apply(Lookalike.kt:1)': 'project :build-tool',
    'kotlinx.koverage.gradle.Lookalike.apply(Lookalike.kt:1)': 'project :build-tool',
  };
  const events = Object.keys(frames).map(origin => `${nativeVisibilityMessage}\n` +
    `\tat org.gradle.api.internal.artifacts.configurations.DefaultConfiguration.setVisible(DefaultConfiguration.java:376)\n\tat ${origin}\n`);
  const diagnostics = collectHistorical(`> Configure project :build-tool\n${events.join('')}`);
  assert.deepEqual(diagnostics, Object.entries(frames)
    .map(([origin, context]) => `[${context}] ${normalizedNativeVisibilityMessage} [origin ${origin}]`).sort());
});

const codecConsumerLog = readFileSync(new URL('./fixtures/gradle-native-codec-consumers.txt', import.meta.url), 'utf8');
const nativeBundleMessage = normalizeHistorical(codecConsumerLog.split('\n').find(line => line.startsWith('Using the enum type KotlinNativeBundleArtifactsTypes')) ?? '');

test('Native codec consumers of a project with JVM tests bind to their source job and use the emitter identity', () => {
  const provenance = JSON.parse(readFileSync(new URL('./fixtures/gradle-native-codec-consumers-provenance.json', import.meta.url), 'utf8')) as { sourceHead: string; runId: string; runAttempt: number; fixtures: { sha256: string; events: { origin: string }[] }[] };
  assert.equal(provenance.sourceHead, '572b3ee7c6f579238cb4a56c0be964faee386380');
  assert.equal(provenance.runId, '45861379962');
  assert.equal(provenance.runAttempt, 1);
  const [fixture] = provenance.fixtures;
  assert.equal(createHash('sha256').update(codecConsumerLog).digest('hex'), fixture.sha256);
  assert.equal(fixture.events.length, 4);
  assert.equal(codecConsumerLog.match(/^Using the enum type KotlinNativeBundleArtifactsTypes\b/gm)?.length, 4);
  assert.equal(codecConsumerLog.includes('BUILD SUCCESSFUL'), false, 'selective traces do not invent command completion');
  const expected = fixture.events.map(event => `[emitter gradle configuration-cache] ${nativeBundleMessage} [origin ${event.origin}]`);
  const diagnostics = collectHistorical(codecConsumerLog);
  assert.deepEqual(diagnostics, [...expected].sort());
  for (const header of ['> Configure project :unrelated', '> Task :unrelated:work']) {
    assert.deepEqual(collectHistorical(codecConsumerLog.replace('> Configure project :viz:desktop', header)), diagnostics);
  }
  // Retired on KGP 2.5.0: all four historical Native enum codec warnings are rejected by the live ledger.
  const retired = evaluate(collectProjected994(codecConsumerLog), gradleExceptions(), now);
  assert.equal(retired.ok, false);
  assert.equal(retired.accepted.length, 0);
  assert.equal(retired.unexpected.length, 4);
  assert.equal(evaluate(diagnostics, gradleExceptions(), now).ok, false);
  assert.equal(evaluate(diagnostics, [], now).unexpected.length, 4);
});

test('changed Native codec consumer frames and call sites remain unexpected', () => {
  const exceptions = gradleExceptions();
  for (const before of [
    'LocalFileDependencyBackedArtifactSetCodec.kt:137',
    'Combinators.kt:235',
    'BeanPropertyExtensions.kt:61',
  ]) {
    assert.ok(codecConsumerLog.includes(before), before);
    const moved = before.replace(/:(\d+)$/, (_, line) => `:${Number(line) + 1}`);
    const result = evaluate(collectProjected994(codecConsumerLog.replaceAll(before, moved)), exceptions, now);
    assert.equal(result.ok, false, before);
    assert.equal(result.unexpected.length, 4, before);
  }
  // Another reader in the same package is not a recognised caller: it keeps the last header and names its frame.
  const renamed = collectProjected994(codecConsumerLog.replace('CombinatorsKt.readMapEntriesInto(', 'CombinatorsKt.readOtherEntries('));
  assert.ok(renamed.includes(
    `[project :viz:desktop] ${projectHistoricalToGradle994(nativeBundleMessage)} [origin org.gradle.internal.serialize.graph.CombinatorsKt.readOtherEntries(Combinators.kt:235)]`,
  ));
  assert.equal(evaluate(renamed, exceptions, now).unexpected.length, 4);
});

test('an unknown first Native codec caller is not attributed to a deeper recognised reader', () => {
  // The fourth event's stack continues past DefaultTransformCodec into BeanPropertyExtensionsKt.readPropertyValue,
  // the third event's caller. An unknown codec in its place must not borrow that identity and merge with it.
  const before = 'transform.DefaultTransformCodec.decode(DefaultTransformCodec.kt:66)';
  assert.ok(codecConsumerLog.includes(before));
  const unknown = collectProjected994(codecConsumerLog.replace(before, 'transform.OtherTransformCodec.decode(OtherTransformCodec.kt:66)'));
  assert.equal(unknown.length, 4);
  assert.ok(unknown.includes(
    `[project :viz:desktop] ${projectHistoricalToGradle994(nativeBundleMessage)} [origin org.gradle.internal.serialize.codecs.dm.transform.OtherTransformCodec.decode(OtherTransformCodec.kt:66)]`,
  ));
  assert.equal(unknown.filter(line => line.endsWith('BeanPropertyExtensions.kt:61)]')).length, 1);
  assert.equal(evaluate(unknown, gradleExceptions(), now).unexpected.length, 4);
});

test('any frame between the Native bundle wrappers and a recognised reader decides the attribution', () => {
  // The generic rule skips java/kotlin frames for other warnings; for this one they are a different caller.
  const caller = '\tat org.gradle.internal.serialize.codecs.dm.LocalFileDependencyBackedArtifactSetCodec.decode(';
  assert.ok(codecConsumerLog.includes(caller));
  const interposed = collectProjected994(codecConsumerLog.replace(caller, `\tat kotlin.collections.CollectionsKt.forEach(Collections.kt:10)\n${caller}`));
  assert.ok(interposed.includes(
    `[project :viz:desktop] ${projectHistoricalToGradle994(nativeBundleMessage)} [origin kotlin.collections.CollectionsKt.forEach(Collections.kt:10)]`,
  ));
  assert.equal(evaluate(interposed, gradleExceptions(), now).unexpected.length, 4);
});

test('the general configuration-cache readers identify the caller, not the bean or map being decoded', () => {
  // readPropertyValue and readMapEntriesInto decode any bean field or map, and the logged stack never names which.
  // Another decode of this same enum through them therefore shares their identity: the same plugin defect (#1603).
  const lines = codecConsumerLog.split('\n');
  const start = lines.findIndex(line => line.includes('BeanPropertyExtensionsKt.readPropertyValue(BeanPropertyExtensions.kt:61)'));
  const end = lines.findIndex((line, index) => index > start && !line.startsWith('\tat '));
  assert.ok(start > 0 && end > start);
  const deeper = [...lines.slice(0, start + 1), '\tat org.gradle.internal.serialize.graph.codecs.OtherBeanCodec.decode(OtherBeanCodec.kt:7)', ...lines.slice(end)];
  assert.deepEqual(collectHistorical(deeper.join('\n')), collectHistorical(codecConsumerLog));
});

test('Native bundle enum debt is retired and shared tracked-debt text renders once for active multi-entry debt', () => {
  const exceptions = gradleExceptions();
  const enumDebt = exceptions.filter(entry => entry.diagnostic.includes(' Using the enum type KotlinNativeBundleArtifactsTypes '));
  assert.equal(enumDebt.length, 0);
  const wireDebt = exceptions.filter(entry => entry.issue.endsWith('/1599'));
  assert.equal(wireDebt.length, 5);
  const texts = new Set(wireDebt.map(entry => JSON.stringify([entry.owner, entry.issue, entry.reason, entry.nextAction, entry.acceptance, entry.expires])));
  assert.equal(texts.size, 1);
  const summary = renderSummary({ ...check('BUILD SUCCESSFUL in 1s\n', { exceptions }), producer: 'fixture' });
  assert.equal(summary.split(wireDebt[0].reason).length - 1, 1);
  assert.ok(summary.includes(`- ${wireDebt.length} exact exceptions: `));
});

test('Native attribution cannot accept unrelated Gradle deprecations or bypass missing and expired policy', () => {
  const exceptions = gradleExceptions();
  const log = `${warning}\n\tat org.gradle.api.attributes.Attribute.of(Attribute.java:56)\n` +
    `\tat ${nativeCodecOrigins[0]}\n`;
  const diagnostics = collectDiagnostics(log);
  assert.deepEqual(diagnostics, [`[gradle] ${warning}`]);
  assert.equal(evaluate(diagnostics, exceptions, now).ok, false);
  for (const log of nativeLogs) {
    const diagnostics = collectDiagnostics(log);
    assert.equal(evaluate(diagnostics, [], now).unexpected.length, 13);
    assert.throws(() => evaluate(diagnostics, exceptions, new Date('2027-03-02T00:00:00Z')), /Expired exception/);
    const incomplete = check(log, { exceptions });
    assert.equal(incomplete.complete, false, 'historical selective traces remain incomplete command evidence');
    assert.equal(incomplete.ok, false);
  }
});

const wireProblemsDiagnostics = wireDiagnostics.map(line => line.replace(/(\.kt:\d+):\d+ /, '$1 '));
const wireProblemsLog = [
  '> Task :indexer:scip:compileKotlin',
  'Problem found: Kotlin compiler: DUPLICATE_BRANCH_CONDITION_IN_WHEN (id: DUPLICATE_BRANCH_CONDITION_IN_WHEN, in kotlin > compiler:warning)',
  '  Kotlin compiler warning',
  "    Duplicate branch condition in 'when'.",
  `    Location: ${wireRoot}/indexer/scip/build/generated/source/wire/scip/Descriptor.kt:226`,
  'Problem found: Kotlin compiler: UNNECESSARY_NOT_NULL_ASSERTION (id: UNNECESSARY_NOT_NULL_ASSERTION, in kotlin > compiler:warning)',
  '  Kotlin compiler warning',
  "    Unnecessary non-null assertion (!!) on a non-null receiver of type 'MutableList<Int>'.",
  `    Location: ${wireRoot}/indexer/scip/build/generated/source/wire/scip/Occurrence.kt:349`,
  'Problem found: Kotlin compiler: UNNECESSARY_NOT_NULL_ASSERTION (id: UNNECESSARY_NOT_NULL_ASSERTION, in kotlin > compiler:warning)',
  '  Kotlin compiler warning',
  "    Unnecessary non-null assertion (!!) on a non-null receiver of type 'MutableList<Int>'.",
  `    Location: ${wireRoot}/indexer/scip/build/generated/source/wire/scip/Occurrence.kt:368`,
  'Problem found: Kotlin compiler: DUPLICATE_BRANCH_CONDITION_IN_WHEN (id: DUPLICATE_BRANCH_CONDITION_IN_WHEN, in kotlin > compiler:warning)',
  '  Kotlin compiler warning',
  "    Duplicate branch condition in 'when'.",
  `    Location: ${wireRoot}/indexer/scip/build/generated/source/wire/scip/SyntaxKind.kt:194`,
  'Problem found: Kotlin compiler: DUPLICATE_BRANCH_CONDITION_IN_WHEN (id: DUPLICATE_BRANCH_CONDITION_IN_WHEN, in kotlin > compiler:warning)',
  '  Kotlin compiler warning',
  "    Duplicate branch condition in 'when'.",
  `    Location: ${wireRoot}/indexer/scip/build/generated/source/wire/scip/SyntaxKind.kt:205`,
  'BUILD FAILED in 3m 38s',
  '',
].join('\n');
const wireProblemsSuccess = wireProblemsLog.replace('BUILD FAILED', 'BUILD SUCCESSFUL');

test('captured Gradle Wire warnings require five exact exceptions alongside the remaining plugin debt', () => {
  const exceptions = gradleExceptions();
  const plugins = exceptions.filter(entry => entry.issue.endsWith('/1603'));
  const untracked = check(wireProblemsSuccess, { rootDir: wireRoot, exceptions: plugins });
  assert.equal(untracked.complete, true);
  assert.equal(untracked.ok, false);
  assert.deepEqual(untracked.unexpected, wireProblemsDiagnostics);
  assert.equal(untracked.accepted.length, 0);
  const tracked = check(wireProblemsSuccess, { rootDir: wireRoot, exceptions });
  assert.equal(tracked.ok, true, tracked.errors.join('\n'));
  assert.deepEqual(tracked.diagnostics, wireProblemsDiagnostics);
  assert.deepEqual(tracked.accepted.map(entry => entry.diagnostic), wireProblemsDiagnostics);
  assert.deepEqual(tracked.unexpected, []);
  // Legacy w: format with column numbers is still parsed cleanly and stays distinct from Problems API entries.
  assert.deepEqual(collectDiagnostics(wireSuccess, { rootDir: wireRoot }), wireDiagnostics);
  assert.equal(plugins.length, 12);
  assert.equal(exceptions.length, 17);
});

test('Gradle Wire identities normalize only the supplied macOS, Linux or Windows worktree prefix', () => {
  const exceptions = gradleExceptions();
  for (const [rootDir, logPath] of [
    ['/Users/runner/wt/gvy/ci/wire', '/Users/runner/wt/gvy/ci/wire'],
    ['/home/runner/work/gvy/gvy', '/home/runner/work/gvy/gvy'],
    ['D:\\a\\gvy\\gvy', 'd:\\a\\gvy\\gvy'],
  ]) {
    const log = wireProblemsSuccess.replaceAll(wireRoot, logPath);
    const tracked = check(log, { rootDir, exceptions });
    assert.equal(tracked.ok, true, tracked.errors.join('\n'));
    assert.deepEqual(tracked.diagnostics, wireProblemsDiagnostics);
    assert.equal(tracked.accepted.length, 5);
    const foreignRoot = check(log, { rootDir: `${rootDir}-other`, exceptions });
    assert.equal(foreignRoot.ok, false);
    assert.equal(foreignRoot.unexpected.length, 5);
  }
});

test('a different Wire task, file, line, message or first-party source remains unexpected', async t => {
  const exceptions = gradleExceptions();
  const changes: readonly [string, string, string, number][] = [
    ['task', ':indexer:scip:compileKotlin', ':indexer:scip:compileTestKotlin', 5],
    ['file', '/Descriptor.kt', '/Another.kt', 1],
    ['line', 'Descriptor.kt:226', 'Descriptor.kt:227', 1],
    ['message', "Duplicate branch condition in 'when'.", "Duplicate branch condition in another 'when'.", 1],
    ['first-party source', 'build/generated/source/wire/scip/Descriptor.kt', 'src/main/kotlin/scip/Descriptor.kt', 1],
  ];
  for (const [name, before, after, count] of changes) {
    await t.test(name, () => {
      assert.ok(wireProblemsSuccess.includes(before));
      const result = check(wireProblemsSuccess.replace(before, after), { rootDir: wireRoot, exceptions });
      assert.equal(result.complete, true);
      assert.equal(result.ok, false);
      assert.equal(result.unexpected.length, count);
      assert.equal(result.accepted.length, 5 - count);
    });
  }
});

test('accepted Wire diagnostics cannot hide the captured command failure, capture failure or expired debt', () => {
  const exceptions = gradleExceptions();
  const failed = check(wireProblemsLog, { rootDir: wireRoot, exceptions, commandExitCode: 1 });
  assert.equal(failed.complete, true);
  assert.equal(failed.ok, false);
  assert.equal(failed.commandExitCode, 1);
  assert.equal(failed.captureExitCode, 0);
  assert.deepEqual(failed.accepted.map(entry => entry.diagnostic), wireProblemsDiagnostics);
  assert.deepEqual(failed.unexpected, []);
  assert.match(failed.errors.join('\n'), /command failed with exit 1/);
  const capture = check(wireProblemsSuccess, { rootDir: wireRoot, exceptions, captureExitCode: 1 });
  assert.equal(capture.complete, false);
  assert.equal(capture.ok, false);
  assert.equal(capture.captureExitCode, 1);
  assert.equal(capture.accepted.length, 5);
  assert.match(capture.errors.join('\n'), /log capture exit code/);
  const expired = check(wireProblemsSuccess, { rootDir: wireRoot, exceptions: exceptions.map(entry =>
    entry.issue.endsWith('/1599') ? { ...entry, expires: '2026-11-10' } : entry) });
  assert.equal(expired.ok, false);
  assert.match(expired.errors.join('\n'), /Expired exception/);
});

// Since the Build Tools API runner (#2456), the compiler prints `[KOTLIN] w: file:///<checkout>/...`. These are the
// real lines of a cold macOS unit run: the five generated Wire warnings and three first-party test warnings.
const compilerRoot = '/Users/runner/work/gvy/gvy';
const compilerLog = readFileSync(new URL('./fixtures/gradle-kotlin-compiler-warnings.txt', import.meta.url), 'utf8');
// The recorded log is hash-pinned to its Wire 5.5.1 run. Wire 6.4.5 emits the same two generated-code warnings at
// shifted columns, so the debt-matching tests rewrite those columns instead of editing the recorded evidence.
const wire6Columns = (text: string): string => text.replace('Occurrence.kt:349:20', 'Occurrence.kt:349:57').replace('Occurrence.kt:368:30', 'Occurrence.kt:368:67');
const historicalWireDiagnostics = wireDiagnostics.map(line =>
  line.replace('Occurrence.kt:349:57', 'Occurrence.kt:349:20').replace('Occurrence.kt:368:67', 'Occurrence.kt:368:30'));
const compilerLogWire6 = wire6Columns(compilerLog);
const firstPartyCompilerDiagnostics = [
  "[task :gls:compileTestKotlin] w: gls/src/test/kotlin/com/github/albertocavalcante/gvy/gls/compilation/SnapshotAcquisitionTest.kt:148:55 Unnecessary safe call on a non-null receiver of type 'Exception'.",
  "[task :gls:compileTestKotlin] w: gls/src/test/kotlin/com/github/albertocavalcante/gvy/gls/services/CodeLensDeliveryTest.kt:46:40 The corresponding parameter in the supertype 'TestFrameworkDetector' is named 'classNode'. This may cause problems when calling this function with named arguments.",
  "[task :gls:compileTestKotlin] w: gls/src/test/kotlin/com/github/albertocavalcante/gvy/gls/services/CodeLensDeliveryTest.kt:46:78 The corresponding parameter in the supertype 'TestFrameworkDetector' is named 'classLoader'. This may cause problems when calling this function with named arguments.",
];

test('compiler warnings from the Build Tools API runner bind to their source job and keep task, path, line and message', () => {
  const provenance = JSON.parse(readFileSync(new URL('./fixtures/gradle-kotlin-compiler-warnings-provenance.json', import.meta.url), 'utf8')) as { sourceHead: string; runId: string; runAttempt: number; fixtures: { sha256: string; excerpts: { warnings: number }[] }[] };
  assert.equal(provenance.sourceHead, '7c8f2927e2857436f3864445f0e80faf1ae1a037');
  assert.equal(provenance.runId, '45874396275');
  assert.equal(provenance.runAttempt, 1);
  const [fixture] = provenance.fixtures;
  assert.equal(createHash('sha256').update(compilerLog).digest('hex'), fixture.sha256);
  assert.equal(compilerLog.match(/^\[KOTLIN\] w: file:\/\/\//gm)?.length, fixture.excerpts.reduce((sum, excerpt) => sum + excerpt.warnings, 0));
  assert.equal(compilerLog.includes('BUILD SUCCESSFUL'), false, 'selective traces do not invent command completion');
  assert.deepEqual(collectDiagnostics(compilerLog, { rootDir: compilerRoot }), [...firstPartyCompilerDiagnostics, ...historicalWireDiagnostics].sort());
});

test('generated Wire Problems API warnings match their debt and first-party Problems API warnings or errors fail', () => {
  const firstPartyProblem = [
    '> Task :gls:compileKotlin',
    'Problem found: Kotlin compiler: RETURN_VALUE_NOT_USED (id: RETURN_VALUE_NOT_USED, in kotlin > compiler:warning)',
    '  Kotlin compiler warning',
    "    Unused return value of 'runCatching'.",
    `    Location: ${wireRoot}/gls/src/main/kotlin/Foo.kt:42`,
    'Problem found: Kotlin compiler: UNRESOLVED_REFERENCE (id: UNRESOLVED_REFERENCE, in kotlin > compiler:error)',
    '  Kotlin compiler error',
    "    Unresolved reference 'bar'.",
    `    Location: ${wireRoot}/gls/src/main/kotlin/Foo.kt:43`,
  ].join('\n');
  const result = check(`${wireProblemsSuccess.replace('BUILD SUCCESSFUL in 3m 38s\n', '')}${firstPartyProblem}\nBUILD SUCCESSFUL in 1s\n`, {
    rootDir: wireRoot,
    exceptions: gradleExceptions(),
  });
  assert.equal(result.complete, true);
  assert.equal(result.ok, false);
  assert.deepEqual(result.accepted.map(entry => entry.diagnostic), wireProblemsDiagnostics);
  assert.deepEqual(result.unexpected, [
    "[task :gls:compileKotlin] e: gls/src/main/kotlin/Foo.kt:43 Unresolved reference 'bar'.",
    "[task :gls:compileKotlin] w: gls/src/main/kotlin/Foo.kt:42 Unused return value of 'runCatching'.",
  ]);
  // Historical Build Tools API w: fixture with column numbers still parses cleanly; first-party warnings fail.
  const historical = check(`${compilerLogWire6}BUILD SUCCESSFUL in 1s\n`, { rootDir: compilerRoot, exceptions: gradleExceptions() });
  assert.equal(historical.ok, false);
  assert.ok(firstPartyCompilerDiagnostics.every(line => historical.unexpected.includes(line)));
});

test('Problems API parser captures compiler-warning, compiler-error, hyphenated IDs, omitted id, and blank-line details', () => {
  const log = [
    '> Task :gls:compileKotlin',
    'Problem found: Kotlin compiler warning (id: compiler-warning, in kotlin > compiler:warning)',
    '  Kotlin compiler warning',
    '    Unindexed compiler warning without diagnostic ID.',
    'Problem found: Kotlin compiler error (id: compiler-error, in kotlin > compiler:error)',
    '  Kotlin compiler error',
    '    Unindexed compiler error without diagnostic ID.',
    'Problem found: Compose plugin warning (id: compose-plugin-warning, in kotlin > compiler:warning)',
    '  Kotlin compiler warning',
    '    First paragraph of diagnostic.',
    '',
    '    Second paragraph after unindented blank line.',
    `    Location: ${wireRoot}/gls/src/main/kotlin/MultiParagraph.kt:19`,
    'Problem found: CUSTOM_DIAG (in kotlin > compiler:warning)',
    '  Kotlin compiler warning',
    '    Display name equals ID so id field is omitted.',
    'BUILD SUCCESSFUL in 1s',
    '',
  ].join('\n');
  const result = check(log, { rootDir: wireRoot, exceptions: gradleExceptions() });
  assert.equal(result.complete, true);
  assert.equal(result.ok, false);
  assert.deepEqual(result.unexpected, [
    '[task :gls:compileKotlin] e: [compiler-error] Unindexed compiler error without diagnostic ID.',
    '[task :gls:compileKotlin] w: [CUSTOM_DIAG] Display name equals ID so id field is omitted.',
    '[task :gls:compileKotlin] w: [compiler-warning] Unindexed compiler warning without diagnostic ID.',
    '[task :gls:compileKotlin] w: gls/src/main/kotlin/MultiParagraph.kt:19 First paragraph of diagnostic. Second paragraph after unindented blank line.',
  ]);
});

test('compiler warning identities do not depend on the checkout path, host or compiler runner', () => {
  const expected = collectDiagnostics(compilerLog, { rootDir: compilerRoot });
  const variants = [
    ['Linux checkout', compilerLog.replaceAll(compilerRoot, '/home/runner/work/gvy/gvy'), '/home/runner/work/gvy/gvy'],
    ['Windows checkout', compilerLog.replaceAll(`file://${compilerRoot}`, 'file:///D:/a/gvy/gvy'), 'D:\\a\\gvy\\gvy'],
    ['lower-case drive in the log', compilerLog.replaceAll(`file://${compilerRoot}`, 'file:///d:/a/gvy/gvy'), 'D:\\a\\gvy\\gvy'],
    ['lower-case drive in the checkout', compilerLog.replaceAll(`file://${compilerRoot}`, 'file:///D:/a/gvy/gvy'), 'd:\\a\\gvy\\gvy'],
    ['lower-case drive in a plain path', compilerLog.replaceAll(`file://${compilerRoot}/`, 'd:/a/gvy/gvy/'), 'D:\\a\\gvy\\gvy'],
    ['daemon or plain runner', compilerLog.replaceAll('[KOTLIN] w: ', 'w: '), compilerRoot],
    ['plain absolute path', compilerLog.replaceAll(`file://${compilerRoot}/`, `${compilerRoot}/`), compilerRoot],
  ];
  for (const [name, log, rootDir] of variants) assert.deepEqual(collectDiagnostics(log, { rootDir }), expected, name);
  // Another checkout's path is not stripped, so the warning stays unexpected and names where it came from.
  const foreign = collectDiagnostics(compilerLog, { rootDir: '/Users/runner/work/other/other' });
  assert.equal(foreign.length, expected.length);
  assert.ok(foreign.every(line => line.includes('file:///Users/runner/work/gvy/gvy/')));
  assert.equal(evaluate(foreign, gradleExceptions(), now).accepted.length, 0);
});

test('a compiler error line is a diagnostic even when the command does not fail', () => {
  const log = `> Task :gls:compileKotlin\n[KOTLIN] e: file://${compilerRoot}/gls/src/main/kotlin/Foo.kt:3:4 Unresolved reference 'bar'.\nBUILD SUCCESSFUL in 1s\n`;
  const result = check(log, { rootDir: compilerRoot, exceptions: gradleExceptions() });
  assert.deepEqual(result.unexpected, ["[task :gls:compileKotlin] e: gls/src/main/kotlin/Foo.kt:3:4 Unresolved reference 'bar'."]);
  assert.equal(result.ok, false);
});

test('CLI always publishes structured evidence and a raw copy, including warnings on failure', t => {
  const dir = mkdtempSync(join(tmpdir(), 'gvy-gradle-diagnostics-test-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const baseline = join(dir, 'baseline.json');
  const log = join(dir, 'gradle.log');
  const report = join(dir, 'report');
  const liveSummary = join(dir, 'live-summary.md');
  const previousSummary = process.env.GITHUB_STEP_SUMMARY;
  process.env.GITHUB_STEP_SUMMARY = liveSummary;
  t.after(() => {
    if (previousSummary === undefined) delete process.env.GITHUB_STEP_SUMMARY;
    else process.env.GITHUB_STEP_SUMMARY = previousSummary;
  });
  writeFileSync(liveSummary, 'Live job evidence only.\n');
  writeFileSync(baseline, '[]\n');
  const run = (exit = '0') => spawnSync(process.execPath, ['tools/ci/check-gradle-diagnostics.mts',
    '--log', log, '--exit-code', exit, '--capture-exit-code', '0', '--producer', 'gradle-lint',
    '--baseline', baseline, '--report', report], {
    encoding: 'utf8', env: { ...process.env, GITHUB_STEP_SUMMARY: '' },
  });
  assert.notEqual(run().status, 0);
  assert.equal((JSON.parse(readFileSync(join(report, 'diagnostics.json'), 'utf8')) as GradleDiagnosticsReport).complete, false);
  const text = `> Configure project :\n${warning}\nBUILD FAILED in 1s\n`;
  writeFileSync(log, text);
  assert.notEqual(run('1').status, 0);
  const result = JSON.parse(readFileSync(join(report, 'diagnostics.json'), 'utf8')) as GradleDiagnosticsReport;
  assert.equal(result.schemaVersion, 1);
  assert.equal(result.producer, 'gradle-lint');
  assert.equal(result.complete, true);
  assert.equal(result.ok, false);
  assert.deepEqual(result.unexpected, [diagnostic]);
  assert.equal(result.log?.bytes, Buffer.byteLength(text));
  assert.match(result.log?.sha256 ?? '', /^[a-f0-9]{64}$/);
  const schema = JSON.parse(readFileSync(new URL('./check-gradle-diagnostics.schema.json', import.meta.url), 'utf8')) as { properties: { schemaVersion: { const: number } }; required: string[] };
  assert.equal(result.schemaVersion, schema.properties.schemaVersion.const);
  assert.deepEqual(Object.keys(result).sort(), schema.required.toSorted());
  assert.equal(readFileSync(join(report, 'raw.log'), 'utf8'), text);
  assert.match(readFileSync(join(report, 'summary.md'), 'utf8'), /ReportingExtension.file/);
  writeFileSync(log, 'BUILD SUCCESSFUL in 1s\n');
  assert.equal(run().status, 0);
  const memoryLog = `> Task :gls:compileKotlin\n${daemonMemoryAdvice.join('\n')}\nBUILD SUCCESSFUL in 1s\n`;
  writeFileSync(log, memoryLog);
  assert.notEqual(run().status, 0);
  const memoryResult = JSON.parse(readFileSync(join(report, 'diagnostics.json'), 'utf8')) as GradleDiagnosticsReport;
  assert.equal(memoryResult.complete, true);
  assert.equal(memoryResult.commandExitCode, 0);
  assert.equal(memoryResult.ok, false);
  assert.deepEqual(memoryResult.unexpected, daemonMemoryAdvice.map(daemonDiagnostic).sort());
  assert.equal(readFileSync(join(report, 'raw.log'), 'utf8'), memoryLog);
  writeFileSync(log, Buffer.concat([
    Buffer.from('> Task :gls:compileKotlin\nw: gls/src/Foo.kt:4:3 warning before invalid bytes\n'),
    Buffer.from([0xff, 0x0a]), Buffer.from('BUILD SUCCESSFUL in 1s\n'),
  ]));
  assert.notEqual(run().status, 0);
  const invalidEncoding = JSON.parse(readFileSync(join(report, 'diagnostics.json'), 'utf8')) as GradleDiagnosticsReport;
  assert.equal(invalidEncoding.complete, false);
  assert.deepEqual(invalidEncoding.unexpected, ['[task :gls:compileKotlin] w: gls/src/Foo.kt:4:3 warning before invalid bytes']);
  assert.match(invalidEncoding.errors.join(' '), /encoding/);
  writeFileSync(baseline, '{malformed');
  writeFileSync(log, text);
  assert.notEqual(run('1').status, 0);
  assert.deepEqual((JSON.parse(readFileSync(join(report, 'diagnostics.json'), 'utf8')) as GradleDiagnosticsReport).diagnostics, [diagnostic]);
  assert.equal(readFileSync(liveSummary, 'utf8').length, 'Live job evidence only.\n'.length);
});
