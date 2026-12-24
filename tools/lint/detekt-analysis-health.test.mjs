// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { fork, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { once } from 'node:events';
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, unlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { delimiter, join } from 'node:path';
import test from 'node:test';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { assessDetektAnalysis } from './detekt-analysis-health.mjs';

const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');
const root = '/repo';
const moduleRoot = `${root}/tools/lint/analysis-health`;
const source = name => `${moduleRoot}/src/main/kotlin/health/${name}.kt`;
const sourceRecord = name => ({ path: source(name), sha256: sha256(name) });
const configFiles = [{ path: `${root}/tools/lint/detekt.yml`, sha256: sha256('root policy') }];
const message = 'Calling !! on a nullable type will throw a NullPointerException at runtime in case the value is null. It should be avoided.';
const compilerOptions = { jvmTarget: '17', languageVersion: '2.3', apiVersion: '2.3' };
const compilerArguments = '--jvm-target 17 --language-version 2.3 --api-version 2.3';
const reportLimit = 1024 * 1024;
const qualifiedRule = 'detekt.potential-bugs.UnsafeCallOnNullableType';
const relativeUnsafe = 'tools/lint/analysis-health/src/violations/kotlin/health/Unsafe.kt';

function sarif(finding) {
  return {
    $schema: 'https://docs.oasis-open.org/sarif/sarif/v2.1.0/errata01/os/schemas/sarif-schema-2.1.0.json',
    version: '2.1.0',
    runs: [{
      tool: { driver: {
        name: 'detekt',
        rules: [{
          id: qualifiedRule, name: 'UnsafeCallOnNullableType',
          defaultConfiguration: { enabled: true, level: finding?.severity ?? 'error' },
        }],
      } },
      results: finding ? [{
        ruleId: qualifiedRule, message: { text: finding.message },
        locations: [{ physicalLocation: {
          artifactLocation: { uri: relativeUnsafe, uriBaseId: '%SRCROOT%' },
          region: { startLine: finding.line, startColumn: finding.column },
        } }],
      }] : [],
    }],
  };
}

function withReportBytes(input, reportBytes) {
  input.reportBytes = reportBytes;
  input.observation.report.sha256 = sha256(reportBytes);
  input.observation.report.bytes = reportBytes.length;
  return input;
}

function withSarif(input, document) {
  return withReportBytes(input, Buffer.from(JSON.stringify(document) + '\n'));
}

function changeSarif(input, change) {
  const document = JSON.parse(input.reportBytes);
  change(document, document.runs[0]);
  return withSarif(input, document);
}

function withLog(input, log) {
  input.log = log;
  input.summary.log = { bytes: Buffer.byteLength(log), sha256: sha256(log) };
  return input;
}

function healthy() {
  const reportBytes = Buffer.from(JSON.stringify(sarif()) + '\n');
  const expected = {
    kind: 'positive', invocationId: 'health-positive-token',
    taskPath: ':tools:lint:analysis-health:detektMain',
    basePath: root,
    reportPath: '/evidence/positive/report.sarif',
    toolVersion: '2.0.0-alpha.6',
    compilerOptions,
    sourceFiles: [sourceRecord('Clean'), sourceRecord('Regex'), sourceRecord('CommaFormatting')], configFiles,
  };
  const input = {
    expected,
    summary: {
      complete: true, ok: true, commandExitCode: 0, captureExitCode: 0,
      errors: [], unexpected: [],
      context: { headSha: 'a'.repeat(40), testedSha: 'b'.repeat(40) },
    },
    observation: {
      schemaVersion: 1, invocationId: expected.invocationId,
      taskPath: expected.taskPath, taskClass: 'dev.detekt.gradle.Detekt_Decorated',
      taskType: 'dev.detekt.gradle.Detekt', toolVersion: expected.toolVersion,
      ...compilerOptions, friendPaths: [`${moduleRoot}/build/classes/kotlin/main`],
      analysisMode: 'full', analysisClasspath: ['/deps/kotlin-stdlib-2.3.0.jar'],
      toolClasspath: [{ path: '/deps/detekt-cli-2.0.0-alpha.6.jar', sha256: sha256('analyzer') }],
      pluginClasspath: [{ path: '/deps/detekt-rules-ktlint-wrapper-2.0.0-alpha.6.jar', sha256: sha256('rules') }],
      basePath: root, ignoreFailures: false, failOnSeverity: 'Info', buildUponDefaultConfig: true, baselineEnabled: false,
      sourceFiles: expected.sourceFiles, configFiles,
      report: { path: expected.reportPath, sha256: sha256(reportBytes), bytes: reportBytes.length, error: null },
    },
    reportBytes,
  };
  return withLog(input, [
    `> Task ${expected.taskPath}`,
    `java -jar detekt-cli-2.0.0-alpha.6-all.jar --analysis-mode full ${compilerArguments} --fail-on-severity info --report sarif:${expected.reportPath}`,
    'Phase ValidateClasspath took 1ms',
    'BUILD SUCCESSFUL in 1s', '',
  ].join('\n'));
}

function violation(overrides = {}) {
  const input = healthy();
  const file = `${moduleRoot}/src/violations/kotlin/health/Unsafe.kt`;
  const expectedFinding = { file, line: 6, column: 41, rule: 'UnsafeCallOnNullableType', severity: 'error', message };
  const finding = { ...expectedFinding, ...overrides };
  input.expected = {
    ...input.expected, kind: 'negative', invocationId: 'health-negative-token',
    taskPath: ':tools:lint:analysis-health:detektViolations',
    reportPath: '/evidence/negative/report.sarif',
    sourceFiles: [{ path: file, sha256: sha256('unsafe source') }],
    finding: expectedFinding,
  };
  input.reportBytes = Buffer.from(JSON.stringify(sarif(finding)) + '\n');
  input.observation = {
    ...input.observation,
    invocationId: input.expected.invocationId, taskPath: input.expected.taskPath,
    sourceFiles: input.expected.sourceFiles,
    report: {
      path: input.expected.reportPath, sha256: sha256(input.reportBytes), bytes: input.reportBytes.length, error: null,
    },
  };
  input.summary = {
    ...input.summary, ok: false, commandExitCode: 1, errors: ['Gradle command failed with exit 1'],
  };
  return withLog(input, [
    `> Task ${input.expected.taskPath} FAILED`,
    `java -jar detekt-cli-2.0.0-alpha.6-all.jar --analysis-mode full ${compilerArguments} --fail-on-severity info --report sarif:${input.expected.reportPath}`,
    'potential-bugs',
    `\t\u001b[33me: ${finding.rule} - [${finding.message.slice(0, 29)}(...)] at ${file}:${finding.line}:${finding.column}\u001b[0m`,
    `e: ${file}:${finding.line}:${finding.column} ${finding.message} [${finding.rule}]`,
    'Phase ValidateClasspath took 1ms',
    'Analysis failed with 1 issues.',
    'BUILD FAILED in 1s', '',
  ].join('\n'));
}

function healthyCli(t) {
  const directory = realpathSync(mkdtempSync(join(tmpdir(), 'gvy-detekt-finalization-')));
  t.after(() => rmSync(directory, { recursive: true, force: true }));
  for (const path of ['tools/ci', 'tools/lint/analysis-health/src/main/kotlin/health',
    'tools/lint/analysis-health/src/violations/kotlin/health', 'gradle', 'report']) mkdirSync(join(directory, path), { recursive: true });
  const cli = join(directory, 'tools/lint/detekt-analysis-health.mjs');
  copyFileSync(new URL('./detekt-analysis-health.mjs', import.meta.url), cli);
  copyFileSync(new URL('../ci/gradle-arguments.mjs', import.meta.url), join(directory, 'tools/ci/gradle-arguments.mjs'));
  writeFileSync(join(directory, 'tools/lint/detekt.yml'), 'config: {}\n');
  writeFileSync(join(directory, 'gradle/libs.versions.toml'), 'detekt = "2.0.0-alpha.6"\nkotlin = "2.3.0"\n');
  for (const path of ['main/kotlin/health/Clean.kt', 'main/kotlin/health/Regex.kt', 'main/kotlin/health/CommaFormatting.kt',
    'violations/kotlin/health/Unsafe.kt']) writeFileSync(join(directory, 'tools/lint/analysis-health/src', path), 'package health\n');
  writeFileSync(join(directory, 'tools/ci/read-evidence.mjs'), `
import { readFileSync } from 'node:fs';
export const readEvidenceBytes = path => readFileSync(path);
export const readEvidenceText = path => readFileSync(path, 'utf8');
`);
  writeFileSync(join(directory, 'tools/ci/run-gradle.mjs'), `
import { createHash } from 'node:crypto';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
const value = flag => process.argv[process.argv.indexOf(flag) + 1];
const output = dirname(value('--report-root'));
const expected = JSON.parse(readFileSync(join(dirname(output), 'analysis-health.json'))).activeRun.expected;
const negative = expected.kind === 'negative';
const qualifiedRule = ${JSON.stringify(qualifiedRule)};
const relativeUnsafe = ${JSON.stringify(relativeUnsafe)};
${sarif.toString()}
const bytes = Buffer.from(JSON.stringify(sarif(expected.finding)) + '\\n');
const hash = data => createHash('sha256').update(data).digest('hex');
const model = { ...${JSON.stringify(healthy().observation)}, invocationId: expected.invocationId,
  taskPath: expected.taskPath, basePath: expected.basePath, sourceFiles: expected.sourceFiles, configFiles: expected.configFiles,
  report: { path: expected.reportPath, sha256: hash(bytes), bytes: bytes.length, error: null } };
const lines = ['> Task ' + expected.taskPath + (negative ? ' FAILED' : ''),
  'java -jar detekt-cli-' + expected.toolVersion + '-all.jar --analysis-mode full --jvm-target 17 --language-version 2.3 --api-version 2.3 --fail-on-severity info --report sarif:' + expected.reportPath,
  ...(negative ? ['e: ' + expected.finding.file + ':' + expected.finding.line + ':' + expected.finding.column + ' ' + expected.finding.message + ' [UnsafeCallOnNullableType]'] : []),
  'Phase ValidateClasspath took 1ms', ...(negative ? ['Analysis failed with 1 issues.'] : []),
  'BUILD ' + (negative ? 'FAILED' : 'SUCCESSFUL') + ' in 1s', ''];
const log = lines.join('\\n');
const receipt = join(value('--report-root'), 'invocation'); mkdirSync(receipt, { recursive: true });
writeFileSync(expected.reportPath, bytes); writeFileSync(join(output, 'observation.json'), JSON.stringify(model));
writeFileSync(join(receipt, 'raw.log'), log);
writeFileSync(join(receipt, 'summary.json'), JSON.stringify({ complete: true, ok: !negative,
  commandExitCode: Number(negative), captureExitCode: 0, unexpected: [], errors: negative ? ['Gradle command failed with exit 1'] : [],
  context: { headSha: 'a'.repeat(40), testedSha: 'b'.repeat(40) }, log: { bytes: Buffer.byteLength(log), sha256: hash(log) } }));
process.exitCode = Number(negative);
`);
  return { directory, cli, report: join(directory, 'report') };
}

test('healthy Detekt CLI preserves the genuine negative producer exit while accepting both controls', t => {
  const fixture = healthyCli(t);
  const result = spawnSync(process.execPath, ['--max-old-space-size=128', fixture.cli, '--report-root', fixture.report], {
    cwd: fixture.directory, timeout: 10000, encoding: 'utf8', maxBuffer: 1024 * 1024,
  });
  assert.ifError(result.error); assert.equal(result.status, 0, result.stderr);
  const receipt = JSON.parse(readFileSync(join(fixture.report, 'analysis-health.json')));
  assert.equal(receipt.complete, true); assert.equal(receipt.ok, true);
  assert.deepEqual(receipt.runs.map(run => run.originalCommandExitCode), [0, 1]);
});

test('a missing shared argument dependency retires an earlier successful Detekt receipt', t => {
  const fixture = healthyCli(t);
  const receiptPath = join(fixture.report, 'analysis-health.json');
  writeFileSync(receiptPath, JSON.stringify({ schemaVersion: 1, complete: true, ok: true }));
  unlinkSync(join(fixture.directory, 'tools/ci/gradle-arguments.mjs'));
  const result = spawnSync(process.execPath, ['--max-old-space-size=128', fixture.cli, '--report-root', fixture.report], {
    cwd: fixture.directory, timeout: 10000, encoding: 'utf8', maxBuffer: 1024 * 1024,
  });
  assert.ifError(result.error);
  assert.equal(result.status, 1);
  const receipt = JSON.parse(readFileSync(receiptPath));
  assert.equal(receipt.complete, false);
  assert.equal(receipt.ok, false);
});

for (const signal of ['SIGINT', 'SIGTERM']) test(`queued ${signal} during the final Detekt receipt write retains original runs and fails cancellation`, t => {
  if (process.platform === 'win32') return t.skip('POSIX self-signal delivery required');
  const fixture = healthyCli(t);
  const receipt = join(fixture.report, 'analysis-health.json');
  const proofPath = join(fixture.directory, 'queued-proof.json');
  const driver = join(fixture.directory, 'queued-driver.mjs');
  writeFileSync(driver, `
import fs from 'node:fs'; import { syncBuiltinESMExports } from 'node:module'; import { setImmediate as turn } from 'node:timers/promises';
const original = fs.writeFileSync; let sent = false, delivered = 0, handlersAtWrite = 0;
const sentinel = () => { delivered++; }; process.on(${JSON.stringify(signal)}, sentinel);
fs.writeFileSync = (path, bytes, ...rest) => {
  const result = original(path, bytes, ...rest);
  if (path === ${JSON.stringify(receipt)} && !sent) {
    const model = JSON.parse(bytes); if (model.complete === true && model.ok === true) {
      sent = true; handlersAtWrite = process.listenerCount(${JSON.stringify(signal)}); process.kill(process.pid, ${JSON.stringify(signal)});
    }
  } return result;
}; syncBuiltinESMExports();
process.argv = [process.execPath, ${JSON.stringify(fixture.cli)}, '--report-root', ${JSON.stringify(fixture.report)}];
await import(${JSON.stringify(pathToFileURL(fixture.cli).href)});
const until = performance.now() + 1000; while (!delivered && performance.now() < until) await turn();
const receipt = JSON.parse(fs.readFileSync(${JSON.stringify(receipt)}));
original(${JSON.stringify(proofPath)}, JSON.stringify({ sent, delivered, handlersAtWrite, exitCode: process.exitCode ?? 0, receipt }));
process.off(${JSON.stringify(signal)}, sentinel);
`);
  const result = spawnSync(process.execPath, ['--max-old-space-size=128', driver], { cwd: fixture.directory,
    timeout: 10000, encoding: 'utf8', maxBuffer: 1024 * 1024 });
  assert.ifError(result.error);
  const proof = JSON.parse(readFileSync(proofPath));
  t.diagnostic(JSON.stringify({ signal, sent: proof.sent, delivered: proof.delivered, handlersAtWrite: proof.handlersAtWrite,
    exitCode: proof.exitCode, complete: proof.receipt.complete, ok: proof.receipt.ok, originalExits: proof.receipt.runs.map(run => run.originalCommandExitCode) }));
  assert.equal(proof.sent, true); assert(proof.delivered >= 1); assert(proof.handlersAtWrite >= 2);
  assert.equal(result.status, signal === 'SIGINT' ? 130 : 143, result.stderr);
  assert.equal(proof.receipt.complete, false); assert.equal(proof.receipt.ok, false);
  assert.deepEqual(proof.receipt.runs.map(run => run.originalCommandExitCode), [0, 1]);
});

test('accepts a complete clean typed run with matching source, policy and report evidence', () => {
  assert.equal(assessDetektAnalysis(healthy()).ok, true);
});

test('rejects the recorded old analyzer metadata failure even with exit zero and an empty report', () => {
  const input = healthy();
  const oldDiagnostics = [
    '/deps/kotlin-stdlib-2.3.0.jar!/META-INF/kotlin-stdlib.kotlin_module: error: module was compiled with an incompatible version of Kotlin. The binary version of its metadata is 2.3.0, expected version is 2.0.0.',
    '//repo/Regex.kt:4:17: error: class \'kotlin.text.Regex\' was compiled with an incompatible version of Kotlin. The actual metadata version is 2.3.0, but the compiler version 2.0.0 can read versions up to 2.1.0.',
  ].join('\n');
  withLog(input, input.log.replace('BUILD SUCCESSFUL', `${oldDiagnostics}\nBUILD SUCCESSFUL`));
  assert.equal(input.summary.commandExitCode, 0);
  assert.equal(assessDetektAnalysis(input).ok, false);
});

test('accepts an expected genuine typed-rule failure without calling its e lines compiler errors', () => {
  const result = assessDetektAnalysis(violation());
  assert.equal(result.ok, true);
  assert.deepEqual(result.compilerErrors, []);
});

test('rejects compiler e lines even beside a genuine lint finding', () => {
  const input = violation();
  withLog(input, input.log.replace('BUILD FAILED', 'e: /repo/Broken.kt:1:1 Unresolved reference: absent\nBUILD FAILED'));
  assert.equal(assessDetektAnalysis(input).ok, false);
});

test('a bracket suffix cannot disguise a compiler error as the expected lint rule', () => {
  const input = violation();
  withLog(input, input.log.replace(message, `Unresolved reference: absent`));
  assert.equal(assessDetektAnalysis(input).ok, false);
});

test('unrelated file positions cannot borrow a report finding to excuse an e line', () => {
  const input = violation();
  withLog(input, input.log.replace(`e: ${input.expected.sourceFiles[0].path}:6:41`, 'e: /repo/Other.kt:6:41'));
  assert.equal(assessDetektAnalysis(input).ok, false);
});

test('missing, malformed and stale report evidence cannot pass', () => {
  for (const change of [
    input => { input.reportBytes = undefined; },
    input => { input.observation.report.error = 'Invalid native report'; },
    input => { input.observation.report.sha256 = 'c'.repeat(64); },
    input => { input.observation.report.path = '/old/report.xml'; },
    input => {
      changeSarif(input, (_document, run) => { delete run.results; });
    },
  ]) {
    const input = healthy();
    change(input);
    assert.equal(assessDetektAnalysis(input).ok, false);
  }
});

test('requires both actual full-mode arguments and the classpath-validation phase', () => {
  for (const evidence of ['--analysis-mode full', 'Phase ValidateClasspath took 1ms']) {
    const input = healthy();
    withLog(input, input.log.replace(evidence, ''));
    assert.equal(assessDetektAnalysis(input).ok, false);
  }
  const light = healthy();
  light.observation.analysisMode = 'light';
  assert.equal(assessDetektAnalysis(light).ok, false);
  const empty = healthy();
  empty.observation.analysisClasspath = [];
  assert.equal(assessDetektAnalysis(empty).ok, false);
  const cached = healthy();
  withLog(cached, cached.log.replace(`> Task ${cached.expected.taskPath}`, `> Task ${cached.expected.taskPath} FROM-CACHE`));
  assert.equal(assessDetektAnalysis(cached).ok, false);
});

test('rejects skipped typed rules even when the producer otherwise succeeds', () => {
  const input = healthy();
  withLog(input, input.log.replace('BUILD SUCCESSFUL',
    "The rule 'UnsafeCallOnNullableType' requires type resolution but it was run without it.\nBUILD SUCCESSFUL"));
  assert.equal(assessDetektAnalysis(input).ok, false);
});

test('expected positive and negative outcomes require exact command/report agreement', () => {
  const positive = healthy();
  withReportBytes(positive, violation().reportBytes);
  assert.equal(assessDetektAnalysis(positive).ok, false);
  const noViolation = violation();
  changeSarif(noViolation, (_document, run) => { run.results = []; });
  assert.equal(assessDetektAnalysis(noViolation).ok, false);
  const failedPositive = healthy();
  failedPositive.summary.commandExitCode = 1;
  assert.equal(assessDetektAnalysis(failedPositive).ok, false);
  const successfulNegative = violation();
  successfulNegative.summary.commandExitCode = 0;
  assert.equal(assessDetektAnalysis(successfulNegative).ok, false);
  const wrongRule = violation();
  changeSarif(wrongRule, (_document, run) => {
    run.results[0].ruleId = 'detekt.potential-bugs.UnreachableCode';
    run.tool.driver.rules[0].id = run.results[0].ruleId;
    run.tool.driver.rules[0].name = 'UnreachableCode';
  });
  assert.equal(assessDetektAnalysis(wrongRule).ok, false);
});

test('rejects incomplete capture and unexpected existing diagnostic debt', () => {
  for (const change of [
    input => { input.summary.complete = false; },
    input => { input.summary.captureExitCode = 1; },
    input => { input.summary.unexpected = ['new warning']; },
    input => { input.summary.errors = ['Incomplete log']; },
    input => { input.summary.log.sha256 = 'd'.repeat(64); },
    input => { input.summary.context = null; },
  ]) {
    const input = healthy();
    change(input);
    assert.equal(assessDetektAnalysis(input).ok, false);
  }
});

test('rejects stale invocation, source/config hashes, wrong consumer and unsafe failure policy', () => {
  for (const change of [
    input => { input.observation.invocationId = 'previous-invocation'; },
    input => { input.observation.taskPath = ':other:detektMain'; },
    input => { input.observation.taskType = 'io.gitlab.arturbosch.detekt.Detekt'; },
    input => { input.observation.taskClass = 'example.ManualCliTask'; },
    input => { input.observation.basePath = '/different-checkout'; },
    input => { input.observation.toolVersion = '1.23.8'; },
    input => { input.observation.sourceFiles = []; },
    input => { input.observation.sourceFiles = [{ ...sourceRecord('Regex'), sha256: 'e'.repeat(64) }]; },
    input => { input.observation.configFiles = [{ ...configFiles[0], sha256: 'f'.repeat(64) }]; },
    input => { input.observation.ignoreFailures = true; },
    input => { input.observation.failOnSeverity = 'Never'; },
    input => { input.observation.buildUponDefaultConfig = false; },
    input => { input.observation.baselineEnabled = true; },
    input => { input.observation.baselineEnabled = undefined; },
  ]) {
    const input = healthy();
    change(input);
    assert.equal(assessDetektAnalysis(input).ok, false);
  }
});

for (const [field, changed] of [
  ['line', 4], ['column', 42], ['severity', 'warning'], ['message', 'Some other unsafe-call diagnostic'],
]) {
  test(`rejects a different negative-control ${field} even when its report, hash and raw e lines agree`, () => {
    assert.equal(assessDetektAnalysis(violation({ [field]: changed })).ok, false);
  });
}

test('an early CLI failure replaces a previous successful receipt with incomplete failed evidence', t => {
  const temporary = mkdtempSync(join(tmpdir(), 'gvy-analysis-health-'));
  t.after(() => rmSync(temporary, { recursive: true, force: true }));
  const output = join(temporary, 'report');
  mkdirSync(output);
  const receipt = join(output, 'analysis-health.json');
  writeFileSync(receipt, JSON.stringify({ schemaVersion: 1, complete: true, ok: true }));
  // An empty working directory fails before any Gradle producer can start.
  const result = spawnSync(process.execPath, [
    fileURLToPath(new URL('./detekt-analysis-health.mjs', import.meta.url)), '--report-root', output,
  ], { cwd: temporary, timeout: 10_000, maxBuffer: 1024 * 1024, encoding: 'utf8' });
  assert.ifError(result.error);
  assert.equal(result.status, 1);
  const observed = JSON.parse(readFileSync(receipt, 'utf8'));
  assert.equal(observed.ok, false);
  assert.equal(observed.complete, false);
});

const forwardedOptions = ['--offline', '--init-script', 'native profile.gradle', '-Dnative.token=profile-token',
  '-Dorg.gradle.java.installations.paths=/jdk17,/jdk21', '-Dorg.gradle.jvmargs=-Xmx512m -XX:MaxMetaspaceSize=512m',
  '-PdetektHealth.outputRoot=caller-output', '-PdetektHealth.invocationId=caller-token'];
for (const [name, forwarded, retained, tail] of [
  ['default', [], [], []],
  ['explicit', [...forwardedOptions, '--parallel', '--no-parallel', '--rerun-tasks', '--rerun-tasks'], forwardedOptions, []],
  ['properties paths and task tail', ['-P', '--parallel', '-D', '--rerun-tasks', '--project-dir', '--parallel', '--parallel', '--', '--parallel', '--rerun-tasks'],
    ['-P', '--parallel', '-D', '--rerun-tasks', '--project-dir', '--parallel'], ['--', '--parallel', '--rerun-tasks']],
  ['real capture wrapper', ['--init-script', 'native.gradle', '--console=rich', '--warning-mode', 'none',
    '--no-daemon', '--max-workers=1', '--rerun-tasks', '--no-parallel'],
    ['--init-script', 'native.gradle', '--console=rich', '--warning-mode', 'none', '--no-daemon', '--max-workers=1'], []],
  ['valued owned --parallel', ['--parallel=true'], [], []],
  ['valued owned --rerun-tasks', ['--rerun-tasks=false'], [], []],
]) {
  test(`records both actual Detekt producer commands with ${name} Gradle arguments and singleton owned invariants`, t => {
    const temporary = realpathSync(mkdtempSync(join(tmpdir(), 'gvy-analysis-health-args-')));
    t.after(() => rmSync(temporary, { recursive: true, force: true }));
    for (const directory of ['tools/ci', 'tools/lint', 'gradle',
      'tools/lint/analysis-health/src/main/kotlin/health', 'tools/lint/analysis-health/src/violations/kotlin/health']) {
      mkdirSync(join(temporary, directory), { recursive: true });
    }
    const guard = join(temporary, 'tools/lint/detekt-analysis-health.mjs');
    copyFileSync(new URL('./detekt-analysis-health.mjs', import.meta.url), guard);
    copyFileSync(new URL('../ci/gradle-arguments.mjs', import.meta.url), join(temporary, 'tools/ci/gradle-arguments.mjs'));
    writeFileSync(join(temporary, 'tools/lint/detekt.yml'), 'config: {}\n');
    writeFileSync(join(temporary, 'gradle/libs.versions.toml'), 'detekt = "2.0.0-alpha.6"\nkotlin = "2.3.0"\n');
    for (const source of ['main/kotlin/health/Clean.kt', 'main/kotlin/health/Regex.kt', 'main/kotlin/health/CommaFormatting.kt',
      'violations/kotlin/health/Unsafe.kt']) {
      writeFileSync(join(temporary, 'tools/lint/analysis-health/src', source), 'package health\n');
    }
    writeFileSync(join(temporary, 'tools/ci/read-evidence.mjs'), `
      import { readFileSync } from 'node:fs';
      export const readEvidenceBytes = path => readFileSync(path);
      export const readEvidenceText = path => readFileSync(path, 'utf8');
    `);
    // Capture arguments through the real CLI/orchestrator, then deliberately return failed fixture evidence.
    writeFileSync(join(temporary, 'tools/ci/run-gradle.mjs'), `
      import { appendFileSync, mkdirSync, writeFileSync } from 'node:fs';
      import { join } from 'node:path';
      const args = process.argv.slice(2);
      appendFileSync('calls.jsonl', JSON.stringify(args) + '\\n');
      const receipt = join(args[1], 'invocation');
      mkdirSync(receipt, { recursive: true });
      writeFileSync(join(receipt, 'summary.json'), JSON.stringify({ complete: false, ok: false,
        commandExitCode: 1, captureExitCode: 0, unexpected: [], errors: ['Controlled fixture failure'],
        context: { headSha: 'a'.repeat(40), testedSha: 'b'.repeat(40) } }));
      writeFileSync(join(receipt, 'raw.log'), 'Controlled fixture failure\\n');
      process.exitCode = 1;
    `);
    if (name === 'real capture wrapper') {
      for (const file of ['run-gradle.mjs', 'check-gradle-diagnostics.mjs', 'bazel-diagnostics.mjs', 'native-provisioning.mjs',
        'gradle-memory-options.mjs', 'gradle-memory-probe.mjs', 'gradle-launch.mjs', 'read-evidence.mjs',
        'windows-private-root.mjs', 'windows-evidence.mjs', 'gradle-diagnostics.json', 'native-provisioning-diagnostics.json']) {
        copyFileSync(new URL('../ci/' + file, import.meta.url), join(temporary, 'tools/ci', file));
      }
      writeFileSync(join(temporary, 'git'), `#!${process.execPath}
if (process.argv[2] === 'rev-parse') console.log('a'.repeat(40));
else if (process.argv[2] === 'status') console.log('');
else process.exitCode = 1;
`, { mode: 0o755 });
      writeFileSync(join(temporary, 'gradlew'), `#!${process.execPath}
import { appendFileSync } from 'node:fs';
appendFileSync('gradle-argv.jsonl', JSON.stringify(process.argv.slice(2)) + '\\n');
console.log('BUILD SUCCESSFUL in 1s');
`, { mode: 0o755 });
    }
    const output = join(temporary, 'report');
    const env = { ...process.env, PATH: temporary + delimiter + process.env.PATH };
    for (const key of Object.keys(env)) if (key.startsWith('GITHUB_') || key === 'GVY_GRADLE_MEMORY_PROBE' || key === 'GVY_GRADLE_MEMORY_PROFILE') delete env[key];
    const result = spawnSync(process.execPath, [guard, '--report-root', output, ...(forwarded.length ? ['--', ...forwarded] : [])], {
      cwd: temporary, env, timeout: 10_000, maxBuffer: 1024 * 1024, encoding: 'utf8',
    });
    assert.ifError(result.error);
    assert.equal(result.status, 1);
    if (name.startsWith('valued owned')) {
      assert.equal(existsSync(join(temporary, 'calls.jsonl')), false, 'Malformed owned booleans must refuse before any producer');
      assert.match(result.stderr, /Gradle option takes no argument/);
      return;
    }
    const receipt = JSON.parse(readFileSync(join(output, 'analysis-health.json'), 'utf8'));
    const calls = name === 'real capture wrapper' ? receipt.runs.map(run => run.command) :
      readFileSync(join(temporary, 'calls.jsonl'), 'utf8').trim().split('\n').map(JSON.parse);
    assert.equal(calls.length, 2);
    assert.equal(receipt.ok, false);
    for (const [index, call] of calls.entries()) {
      assert.equal(call[4], ':tools:lint:analysis-health:' + (index === 0 ? 'detektTyped' : 'detektViolations'));
      assert.deepEqual(call.slice(5), [...retained, '--rerun-tasks', '--no-parallel',
        `-PdetektHealth.outputRoot=${join(output, receipt.runs[index].kind + '-' + receipt.runs[index].expected.invocationId)}`,
        `-PdetektHealth.invocationId=${receipt.runs[index].expected.invocationId}`, ...tail]);
      assert.deepEqual(receipt.runs[index].command, call);
      assert.equal(receipt.runs[index].result.ok, false);
      if (index === 1) {
        const lines = readFileSync(new URL('./analysis-health/src/violations/kotlin/health/Unsafe.kt', import.meta.url), 'utf8').split('\n');
        const line = lines.findIndex(value => value.includes('value!!.length'));
        assert.ok(line >= 0, 'The negative control must retain its actual unsafe expression');
        assert.equal(receipt.runs[index].expected.finding.line, line + 1);
        assert.equal(receipt.runs[index].expected.finding.column, lines[line].indexOf('value!!') + 1);
      }
    }
    if (name === 'real capture wrapper') {
      const actual = readFileSync(join(temporary, 'gradle-argv.jsonl'), 'utf8').trim().split('\n').map(JSON.parse);
      assert.equal(actual.length, 2);
      for (const [index, args] of actual.entries()) {
        assert.deepEqual(args, [calls[index][4], '--init-script', 'native.gradle', '--no-daemon', '--max-workers=1',
          ...calls[index].slice(-4), '--console=plain', '--warning-mode=all', '-Dorg.gradle.deprecation.trace=true']);
        assert.equal(receipt.runs[index].originalCommandExitCode, 0);
      }
    }
  });
}

for (const args of [[], ['--report-root'], ['--report-root', ''], ['--report-root', '--offline'],
  ['--report-root', 'report', '--offline'], ['--report-root', 'report', 'unexpected'], ['--report-root', 'report', '--']]) {
  test(`rejects malformed Detekt CLI arguments ${JSON.stringify(args)} before launching a producer`, t => {
    const temporary = mkdtempSync(join(tmpdir(), 'gvy-analysis-health-usage-'));
    t.after(() => rmSync(temporary, { recursive: true, force: true }));
    const result = spawnSync(process.execPath, [fileURLToPath(new URL('./detekt-analysis-health.mjs', import.meta.url)), ...args], {
      cwd: temporary, timeout: 10_000, maxBuffer: 1024 * 1024, encoding: 'utf8',
    });
    assert.ifError(result.error);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /^Usage: detekt-analysis-health\.mjs --report-root DIR \[-- GRADLE_ARGS\.\.\.\]\s*$/);
    assert.equal(existsSync(join(temporary, 'calls.jsonl')), false);
  });
}

for (const [field, flag, changed] of [
  ['jvmTarget', 'jvm-target', '21'],
  ['languageVersion', 'language-version', '2.0'],
  ['apiVersion', 'api-version', '2.0'],
]) {
  test(`requires actual ${field} matching the project target in both consumer model and CLI arguments`, () => {
    const missing = healthy();
    delete missing.observation[field];
    assert.equal(assessDetektAnalysis(missing).ok, false);
    const wrong = healthy();
    wrong.observation[field] = changed;
    assert.equal(assessDetektAnalysis(wrong).ok, false);
    const wrongCli = healthy();
    withLog(wrongCli, wrongCli.log.replace(`--${flag} ${compilerOptions[field]}`, `--${flag} ${changed}`));
    assert.equal(assessDetektAnalysis(wrongCli).ok, false);
  });
}

test('requires explicit friend-path evidence while allowing a compilation with no friends', () => {
  const input = healthy();
  input.observation.friendPaths = [];
  assert.equal(assessDetektAnalysis(input).ok, true);
  delete input.observation.friendPaths;
  assert.equal(assessDetektAnalysis(input).ok, false);
});

for (const [description, change] of [
  ['a different SARIF version', document => { document.version = '2.0.0'; }],
  ['no run', document => { document.runs = []; }],
  ['a missing results array', (_document, run) => { delete run.results; }],
  ['multiple runs', document => { document.runs.push(document.runs[0]); }],
  ['a non-Detekt driver', (_document, run) => { run.tool.driver.name = 'other'; }],
  ['duplicate rule descriptors', (_document, run) => { run.tool.driver.rules.push(run.tool.driver.rules[0]); }],
  ['an unresolved rule ID', (_document, run) => { run.results[0].ruleId = 'detekt.potential-bugs.Unknown'; }],
  ['a different qualified rule with the same short name', (_document, run) => {
    run.results[0].ruleId = 'detekt.other.UnsafeCallOnNullableType';
    run.tool.driver.rules[0].id = run.results[0].ruleId;
  }],
  ['a mismatched descriptor name', (_document, run) => { run.tool.driver.rules[0].name = 'OtherRule'; }],
  ['missing effective severity', (_document, run) => { delete run.tool.driver.rules[0].defaultConfiguration.level; }],
  ['an explicit warning overriding an error default', (_document, run) => { run.results[0].level = 'warning'; }],
  ['an informational note instead of an error', (_document, run) => {
    run.tool.driver.rules[0].defaultConfiguration.level = 'note';
  }],
  ['multiple physical locations', (_document, run) => { run.results[0].locations.push(run.results[0].locations[0]); }],
  ['a missing physical location', (_document, run) => { delete run.results[0].locations[0].physicalLocation; }],
  ['a string instead of a numeric position', (_document, run) => {
    run.results[0].locations[0].physicalLocation.region.startColumn = '41';
  }],
  ['an unrecognized URI base', (_document, run) => {
    run.results[0].locations[0].physicalLocation.artifactLocation.uriBaseId = '%OTHER%';
  }],
  ['a supplied URI-base mapping instead of the known producer convention', (_document, run) => {
    run.originalUriBaseIds = { '%SRCROOT%': { uri: 'file:///other/' } };
  }],
  ['a path to a different source', (_document, run) => {
    run.results[0].locations[0].physicalLocation.artifactLocation.uri = relativeUnsafe.replace('Unsafe.kt', 'Other.kt');
  }],
  ['an encoded path that a generic URI decoder would alias to the fixture', (_document, run) => {
    run.results[0].locations[0].physicalLocation.artifactLocation.uri = relativeUnsafe.replaceAll('/', '%2F');
  }],
]) {
  test(`rejects SARIF containing ${description}, even when receipt hashes match`, () => {
    const input = changeSarif(violation(), change);
    assert.equal(assessDetektAnalysis(input).ok, false);
  });
}

test('uses explicit result severity before the matching descriptor default', () => {
  const input = changeSarif(violation(), (_document, run) => {
    run.results[0].level = 'error';
    run.tool.driver.rules[0].defaultConfiguration.level = 'warning';
  });
  assert.equal(assessDetektAnalysis(input).ok, true);
});

test('rejects findings misplaced outside the run instead of treating the run as clean', () => {
  const input = changeSarif(healthy(), document => {
    document.results = JSON.parse(violation().reportBytes).runs[0].results;
  });
  assert.equal(assessDetektAnalysis(input).ok, false);
});

test('rejects malformed native JSON even if an old reconstructed envelope claims no findings', () => {
  const input = withReportBytes(healthy(), Buffer.from('{"version":"2.1.0","runs":['));
  input.observation.report.findings = [];
  assert.equal(assessDetektAnalysis(input).ok, false);
});

test('rejects invalid UTF-8 rather than accepting replacement characters in report metadata', () => {
  const document = sarif();
  document.runs[0].tool.driver.informationUri = 'https://detekt.dev/ENCODING_MARKER';
  const [before, after] = JSON.stringify(document).split('ENCODING_MARKER');
  const input = withReportBytes(healthy(), Buffer.concat([Buffer.from(before), Buffer.from([0xff]), Buffer.from(after)]));
  assert.equal(assessDetektAnalysis(input).ok, false);
});

test('rejects a deeply nested invalid report without rendering its untrusted object tree', () => {
  const bytes = Buffer.from('{"version":"2.1.0","runs":' + '['.repeat(10_000) + '0' + ']'.repeat(10_000) + '}');
  assert.equal(assessDetektAnalysis(withReportBytes(healthy(), bytes)).ok, false);
});

test('accepts a wide legitimate descriptor table within the report byte budget', () => {
  const document = sarif();
  document.runs[0].tool.driver.rules.push(...Array.from({ length: 4_000 }, (_unused, index) => ({
    id: `detekt.probe.Rule${index}`, name: `Rule${index}`,
    defaultConfiguration: { enabled: true, level: 'error' },
    shortDescription: { text: 'A safe bounded descriptor description.' },
  })));
  const input = withSarif(healthy(), document);
  assert.ok(input.reportBytes.length > reportLimit / 2);
  assert.ok(input.reportBytes.length < reportLimit);
  assert.equal(assessDetektAnalysis(input).ok, true);
});

test('accepts a valid report exactly at the byte limit', () => {
  const input = healthy();
  withReportBytes(input, Buffer.from(input.reportBytes.toString().padEnd(reportLimit, ' ')));
  assert.equal(assessDetektAnalysis(input).ok, true);
});

test('rejects a valid JSON report exceeding the byte limit by one byte', () => {
  const input = healthy();
  withReportBytes(input, Buffer.from(input.reportBytes.toString().padEnd(reportLimit + 1, ' ')));
  assert.equal(assessDetektAnalysis(input).ok, false);
});

for (const bytes of [undefined, 1]) {
  test(`rejects report receipt byte count ${bytes} instead of accepting matching hashes alone`, () => {
    const input = healthy();
    input.observation.report.bytes = bytes;
    assert.equal(assessDetektAnalysis(input).ok, false);
  });
}

for (const [signal, exitCode] of [['SIGINT', 130], ['SIGTERM', 143]]) {
  test(`${signal} during the positive CLI producer stops before the negative control and retains incomplete failed evidence`,
    { timeout: 15_000 }, async t => {
      const temporary = mkdtempSync(join(tmpdir(), 'gvy-analysis-health-cancel-'));
      let driver;
      t.after(() => {
        driver?.stdin.destroy();
        if (driver?.connected) driver.disconnect();
        if (driver && driver.exitCode === null && driver.signalCode === null) driver.kill('SIGKILL');
        rmSync(temporary, { recursive: true, force: true });
      });
      const output = join(temporary, 'report');
      const guard = join(temporary, 'tools/lint/detekt-analysis-health.mjs');
      mkdirSync(join(temporary, 'tools/lint/analysis-health/src/main/kotlin/health'), { recursive: true });
      mkdirSync(join(temporary, 'tools/lint/analysis-health/src/violations/kotlin/health'), { recursive: true });
      mkdirSync(join(temporary, 'tools/ci'), { recursive: true });
      mkdirSync(join(temporary, 'gradle'));
      copyFileSync(new URL('./detekt-analysis-health.mjs', import.meta.url), guard);
      copyFileSync(new URL('../ci/gradle-arguments.mjs', import.meta.url), join(temporary, 'tools/ci/gradle-arguments.mjs'));
      writeFileSync(join(temporary, 'tools/lint/detekt.yml'), 'config: {}\n');
      writeFileSync(join(temporary, 'gradle/libs.versions.toml'), 'detekt = "2.0.0-alpha.6"\nkotlin = "2.3.0"\n');
      for (const source of [
        'main/kotlin/health/Clean.kt', 'main/kotlin/health/Regex.kt', 'main/kotlin/health/CommaFormatting.kt',
        'violations/kotlin/health/Unsafe.kt',
      ]) {
        writeFileSync(join(temporary, 'tools/lint/analysis-health/src', source), 'package health\n');
      }
      writeFileSync(join(temporary, 'tools/ci/read-evidence.mjs'), `
        import { readFileSync } from 'node:fs';
        export const readEvidenceBytes = path => readFileSync(path);
        export const readEvidenceText = path => readFileSync(path, 'utf8');
      `);
      writeFileSync(join(temporary, 'tools/ci/run-gradle.mjs'), `
        import { appendFileSync, mkdirSync, writeFileSync } from 'node:fs';
        import { join } from 'node:path';
        const value = flag => process.argv[process.argv.indexOf(flag) + 1];
        const kind = value('--producer').endsWith('-positive') ? 'positive' : 'negative';
        appendFileSync('launched.txt', kind + '\\n');
        const receipt = join(value('--report-root'), 'invocation');
        mkdirSync(receipt, { recursive: true });
        writeFileSync(join(receipt, 'summary.json'), JSON.stringify({
          complete: false, ok: false, commandExitCode: kind === 'positive' ? ${exitCode} : 1,
          captureExitCode: 0, unexpected: [], errors: ['Interrupted producer'],
          context: { headSha: 'a'.repeat(40), testedSha: 'b'.repeat(40) },
        }));
        writeFileSync(join(receipt, 'raw.log'), 'Interrupted producer\\n');
        if (kind === 'negative') process.exit(1);
        process.on('SIGINT', () => process.exit(130));
        process.on('SIGTERM', () => process.exit(143));
        // An open inherited stdin keeps the producer waiting and also gives cleanup an EOF exit.
        process.stdin.on('end', () => process.exit(1));
        process.stdin.resume();
        console.log('positive started');
      `);
      const driverPath = join(temporary, 'driver.mjs');
      // IPC invokes the CLI's actual signal listeners on every platform; its child.kill remains real.
      writeFileSync(driverPath, `
        import { realpathSync } from 'node:fs';
        const disconnected = () => process.exit(1);
        process.on('disconnect', disconnected);
        process.on('message', signal => process.emit(signal));
        process.argv = [process.execPath, realpathSync(${JSON.stringify(guard)}), '--report-root', ${JSON.stringify(output)}];
        await import(${JSON.stringify(pathToFileURL(guard).href)});
        process.off('disconnect', disconnected);
        process.disconnect();
      `);
      driver = fork(driverPath, [], { cwd: temporary, stdio: ['pipe', 'pipe', 'pipe', 'ipc'] });
      const cancellation = new AbortController();
      const timeout = setTimeout(() => cancellation.abort(new Error('CLI did not finish after cancellation')), 10_000);
      t.after(() => clearTimeout(timeout));
      let bytes = 0;
      let signalSent = false;
      const captured = { stdout: '', stderr: '' };
      const capture = (stream, chunk) => {
        bytes += chunk.length;
        if (bytes > 64 * 1024) cancellation.abort(new Error('CLI output exceeded the test byte limit'));
        else captured[stream] += chunk.toString('utf8');
      };
      driver.stderr.on('data', chunk => capture('stderr', chunk));
      driver.stdout.on('data', chunk => {
        capture('stdout', chunk);
        if (!signalSent && captured.stdout.includes('positive started\n')) {
          signalSent = true;
          driver.send(signal, error => { if (error) cancellation.abort(error); });
        }
      });
      const [status, terminatedBy] = await once(driver, 'exit', { signal: cancellation.signal });
      assert.equal(signalSent, true, captured.stdout + captured.stderr);
      const receipt = JSON.parse(readFileSync(join(output, 'analysis-health.json'), 'utf8'));
      assert.deepEqual({
        signalSent, status, terminatedBy,
        launched: readFileSync(join(temporary, 'launched.txt'), 'utf8').trim().split('\n'),
        complete: receipt.complete, ok: receipt.ok,
      }, {
        signalSent: true, status: exitCode, terminatedBy: null,
        launched: ['positive'], complete: false, ok: false,
      }, captured.stdout + captured.stderr);
    });
}
