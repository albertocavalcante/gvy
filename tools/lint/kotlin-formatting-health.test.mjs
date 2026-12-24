// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { fork, spawnSync } from 'node:child_process';
import { once } from 'node:events';
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { pathToFileURL } from 'node:url';

const source = new URL('./kotlin-formatting-health.mjs', import.meta.url);
const taskPrefix = ':tools:lint:analysis-health:';

function checkout(t, mode = 'healthy', reader = true) {
  const root = realpathSync(mkdtempSync(join(tmpdir(), 'gvy-formatting-health-')));
  const cleanup = [];
  t.after(() => {
    cleanup.forEach(close => close());
    rmSync(root, { recursive: true, force: true });
  });
  const module = join(root, 'tools/lint/analysis-health');
  mkdirSync(module, { recursive: true });
  mkdirSync(join(root, 'tools/ci'));
  mkdirSync(join(root, 'gradle'));
  const cli = join(root, 'tools/lint/kotlin-formatting-health.mjs');
  if (existsSync(source)) copyFileSync(source, cli);
  for (const file of ['build.gradle.kts', '.editorconfig', 'gradle/libs.versions.toml', 'tools/lint/analysis-health/build.gradle.kts']) {
    writeFileSync(join(root, file), 'fixture policy\n');
  }
  if (reader) writeFileSync(join(root, 'tools/ci/read-evidence.mjs'), `
    import { readFileSync } from 'node:fs';
    export const readEvidenceBytes = path => readFileSync(path);
    export const readEvidenceText = path => readFileSync(path, 'utf8');
  `);
  writeFileSync(join(root, 'tools/ci/run-gradle.mjs'), `
    import { createHash, randomUUID } from 'node:crypto';
    import { appendFileSync, existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
    import { dirname, join, relative } from 'node:path';
    const mode = ${JSON.stringify(mode)};
    const value = flag => process.argv[process.argv.lastIndexOf(flag) + 1];
    const control = JSON.parse(readFileSync(join(dirname(value('--init-script')), 'control.json'), 'utf8'));
    const before = readFileSync(control.fixture, 'utf8');
    const format = text => text.replaceAll('(1,2)', '(1, 2)').replaceAll('(1 , 2)', '(1, 2)')
      .replaceAll('/* item */ ,', '/* item */,').replace('1 // first\\n        , 2,', '1, // first\\n        2,');
    const formatted = mode === 'no-detection' ? before : format(before);
    const applying = control.taskPath.endsWith('Apply');
    const failed = !applying && formatted !== before;
    const exit = mode === 'setup-failure' ? 1 : Number(failed);
    const producer = value('--producer');
    appendFileSync('calls.jsonl', JSON.stringify({ command: process.argv.slice(2), task: control.taskPath, fixture: control.fixture, before }) + '\\n');
    const hash = text => createHash('sha256').update(text).digest('hex');
    const record = (path, text) => ({ path, bytes: Buffer.byteLength(text), sha256: hash(text) });
    const model = {
      schemaVersion: 1,
      sourceTask: { path: control.sourceTaskPath, className: 'com.diffplug.gradle.spotless.SpotlessTaskImpl_Decorated',
        inputs: [record(control.fixture, before)] },
      actionTask: { path: control.taskPath, className: 'com.diffplug.gradle.spotless.Spotless' + (applying ? 'Apply' : 'Check') + '_Decorated' },
      cleanFiles: formatted === before ? [] : [record(relative(join(process.cwd(), 'tools/lint/analysis-health'), control.fixture).replaceAll('\\\\', '/'), formatted)],
    };
    if (mode === 'wrong-target') model.sourceTask.inputs.push(record('/other/File.kt', 'unrelated'));
    if (mode === 'changed-input') model.sourceTask.inputs[0].sha256 = 'e'.repeat(64);
    if (mode === 'wrong-clean-output' && model.cleanFiles.length) model.cleanFiles[0].sha256 = 'e'.repeat(64);
    if (mode !== 'missing-model') writeFileSync(control.observation, JSON.stringify(model));
    if (applying) writeFileSync(control.fixture, mode === 'wrong-correction' ? formatted + '// changed\\n' : formatted);
    if (mode === 'mutated-check' && !applying) writeFileSync(control.fixture, before + '// changed\\n');
    if (mode === 'changed-policy') writeFileSync('build.gradle.kts', 'changed policy\\n');
    if (mode === 'changed-control') writeFileSync(value('--init-script'), '// changed\\n');
    const context = { schemaVersion: 1, headSha: 'a'.repeat(40), testedSha: 'b'.repeat(40),
      runId: 'local-fixture', runAttempt: 1, invocationId: randomUUID(), command: 'gradle' };
    if (mode === 'head-drift' && applying) context.testedSha = 'e'.repeat(40);
    const output = join(value('--report-root'), producer + '-' + context.invocationId);
    mkdirSync(output, { recursive: true });
    let log = '> Task ' + control.sourceTaskPath + (mode === 'cached-task' ? ' FROM-CACHE' : '') + '\\n' +
      '> Task ' + control.taskPath + (exit ? ' FAILED' : '') + '\\n';
    if (exit) log += mode === 'setup-failure' ? 'Could not resolve formatter dependency\\n' :
      "Execution failed for task '" + control.taskPath + "'.\\nThe following files had format violations:\\n" + control.fixture + '\\n';
    log += 'BUILD ' + (exit ? 'FAILED' : 'SUCCESSFUL') + ' in 1s\\n';
    if (mode === 'missing-format-rejection') log = log.replace('The following files had format violations:', 'Unexpected task failure:');
    if (mode === 'extra-failed-task') log = '> Task :other FAILED\\n' + log;
    const summary = { schemaVersion: 1, producer, context, complete: true, ok: exit === 0,
      commandExitCode: exit, captureExitCode: 0, commandSignal: null, worktreeDirty: true, diagnostics: [], unexpected: [],
      errors: exit ? ['Gradle command failed with exit 1'] : [], log: record('unused', log) };
    delete summary.log.path;
    if (mode === 'unexpected-diagnostic') { summary.unexpected = ['new warning']; summary.ok = false; }
    if (mode === 'changed-log') summary.log.sha256 = 'c'.repeat(64);
    if (mode === 'wrong-producer') summary.producer = 'other-producer';
    writeFileSync(join(output, 'summary.json'), JSON.stringify(summary));
    writeFileSync(join(output, 'context.json'), JSON.stringify(mode === 'changed-context' ? { ...context, headSha: 'd'.repeat(40) } : context));
    writeFileSync(join(output, 'raw.log'), log);
    if (mode === 'cancel') {
      const stop = signal => {
        writeFileSync('fixture-at-child-close.json', JSON.stringify({ exists: existsSync(control.fixture), signal }));
        process.exit(signal === 'SIGINT' ? 130 : 143);
      };
      process.on('SIGINT', () => stop('SIGINT'));
      process.on('SIGTERM', () => stop('SIGTERM'));
      process.stdin.on('end', () => process.exit(1));
      process.stdin.resume();
      console.log('positive started');
    } else process.exit(summary.ok ? 0 : 1);
  `);
  return { root, module, cli, report: join(root, 'report'), cleanup };
}

function run(t, mode, reader, args = []) {
  const fixture = checkout(t, mode, reader);
  const result = spawnSync(process.execPath, [fixture.cli, '--report-root', fixture.report, ...args], {
    cwd: fixture.root, encoding: 'utf8', timeout: 10_000, maxBuffer: 1024 * 1024,
  });
  assert.ifError(result.error);
  return { ...fixture, result, receipt: () => JSON.parse(readFileSync(join(fixture.report, 'formatting-health.json'), 'utf8')) };
}

function assertCleaned(fixture) {
  assert.deepEqual(readdirSync(fixture.module).filter(name => name.startsWith('formatting-health-')), []);
}

test('validates all five CLI stages and preserves the expected negative producer failure', t => {
  const fixture = run(t);
  assert.equal(fixture.result.status, 0, fixture.result.stderr);
  const receipt = fixture.receipt();
  assert.equal(receipt.ok, true);
  assert.equal(receipt.complete, true);
  assert.equal(receipt.fixtureCleanedUp, true);
  assert.deepEqual(receipt.runs.map(run => run.originalCommandExitCode), [0, 1, 0, 0, 0]);
  assert.equal(receipt.runs[1].producerOk, false);
  const calls = readFileSync(join(fixture.root, 'calls.jsonl'), 'utf8').trim().split('\n').map(JSON.parse);
  assert.deepEqual(calls.map(call => call.task), ['Check', 'Check', 'Apply', 'Check', 'Apply'].map(suffix => taskPrefix + 'spotlessKotlin' + suffix));
  assert.equal(new Set(calls.map(call => call.fixture)).size, 1);
  assert.ok(calls[1].before.includes('(1,2)'));
  assert.ok(calls[1].before.includes('(1 , 2)'));
  assert.ok(calls[1].before.includes('/* item */ ,'));
  assert.ok(calls[1].before.includes('1 // first\n        , 2,'));
  assert.equal(calls[3].before, calls[0].before);
  assert.equal(calls[4].before, calls[0].before);
  assertCleaned(fixture);
});

test('forwards explicit Gradle arguments before the owned formatter controls in every recorded producer command', t => {
  const args = ['--offline', '--init-script', 'native profile.gradle', '-Dnative.token=profile-token',
    '-Dorg.gradle.java.installations.paths=/jdk17,/jdk21', '-Dorg.gradle.jvmargs=-Xmx512m -XX:MaxMetaspaceSize=512m',
    '--build-cache', '--configuration-cache', '--parallel'];
  const fixture = run(t, 'healthy', true, ['--', ...args]);
  assert.equal(fixture.result.status, 0, fixture.result.stderr);
  const calls = readFileSync(join(fixture.root, 'calls.jsonl'), 'utf8').trim().split('\n').map(JSON.parse);
  assert.equal(calls.length, 5);
  for (const [index, call] of calls.entries()) {
    assert.equal(call.command[4], call.task);
    assert.deepEqual(call.command.slice(5, 5 + args.length), args);
    assert.deepEqual(call.command.slice(5 + args.length), ['--init-script',
      join(fixture.receipt().runs[index].output, 'control.gradle'),
      '--rerun-tasks', '--no-build-cache', '--no-configuration-cache', '--no-parallel']);
    assert.deepEqual(fixture.receipt().runs[index].command, call.command);
  }
  assert.deepEqual(fixture.receipt().runs.map(run => run.originalCommandExitCode), [0, 1, 0, 0, 0]);
  assertCleaned(fixture);
});

for (const args of [[], ['--report-root'], ['--report-root', ''], ['--report-root', '--offline'],
  ['--report-root', 'report', '--offline'], ['--report-root', 'report', 'unexpected'], ['--report-root', 'report', '--']]) {
  test(`rejects malformed formatter CLI arguments ${JSON.stringify(args)} before launching a producer`, t => {
    const fixture = checkout(t);
    const result = spawnSync(process.execPath, [fixture.cli, ...args], {
      cwd: fixture.root, encoding: 'utf8', timeout: 10_000, maxBuffer: 1024 * 1024,
    });
    assert.ifError(result.error);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /^Usage: kotlin-formatting-health\.mjs --report-root DIR \[-- GRADLE_ARGS\.\.\.\]\s*$/);
    assert.equal(existsSync(join(fixture.root, 'calls.jsonl')), false);
    assertCleaned(fixture);
  });
}

for (const mode of ['no-detection', 'wrong-correction', 'mutated-check', 'wrong-target', 'missing-model',
  'setup-failure', 'unexpected-diagnostic', 'changed-log', 'changed-context', 'wrong-producer', 'cached-task',
  'changed-input', 'wrong-clean-output', 'missing-format-rejection', 'extra-failed-task', 'head-drift', 'changed-policy', 'changed-control']) {
  test(`rejects ${mode} and cleans its owned fixture`, t => {
    const fixture = run(t, mode);
    assert.equal(fixture.result.status, 1, fixture.result.stderr);
    assert.equal(fixture.receipt().ok, false);
    assert.equal(fixture.receipt().complete, false);
    assertCleaned(fixture);
  });
}

test('an unavailable capture dependency retires an earlier successful receipt before creating a fixture', t => {
  const fixture = checkout(t, 'healthy', false);
  mkdirSync(fixture.report);
  writeFileSync(join(fixture.report, 'formatting-health.json'), JSON.stringify({ complete: true, ok: true }));
  const result = spawnSync(process.execPath, [fixture.cli, '--report-root', fixture.report], {
    cwd: fixture.root, timeout: 10_000, maxBuffer: 1024 * 1024, encoding: 'utf8',
  });
  assert.ifError(result.error);
  assert.equal(result.status, 1);
  const receipt = JSON.parse(readFileSync(join(fixture.report, 'formatting-health.json'), 'utf8'));
  assert.equal(receipt.ok, false);
  assert.equal(receipt.complete, false);
  assertCleaned(fixture);
});

for (const [signal, status] of [['SIGINT', 130], ['SIGTERM', 143]]) {
  test(`${signal} waits for the active producer to close before fixture cleanup`, { timeout: 15_000 }, async t => {
    const fixture = checkout(t, 'cancel');
    const driverPath = join(fixture.root, 'driver.mjs');
    writeFileSync(driverPath, `
      import { realpathSync } from 'node:fs';
      const disconnected = () => process.exit(1);
      process.on('disconnect', disconnected);
      process.on('message', signal => process.emit(signal));
      process.argv = [process.execPath, realpathSync(${JSON.stringify(fixture.cli)}), '--report-root', ${JSON.stringify(fixture.report)}];
      await import(${JSON.stringify(pathToFileURL(fixture.cli).href)});
      process.off('disconnect', disconnected);
      process.disconnect();
    `);
    const child = fork(driverPath, [], { cwd: fixture.root, stdio: ['pipe', 'pipe', 'pipe', 'ipc'] });
    fixture.cleanup.push(() => {
      child.stdin.destroy();
      if (child.connected) child.disconnect();
      if (child.exitCode === null && child.signalCode === null) child.kill('SIGKILL');
    });
    const cancel = new AbortController();
    const timer = setTimeout(() => cancel.abort(new Error('Cancellation did not finish')), 10_000);
    t.after(() => clearTimeout(timer));
    let output = '';
    let sent = false;
    let bytes = 0;
    child.stderr.on('data', chunk => {
      bytes += chunk.length;
      if (bytes > 64 * 1024) cancel.abort(new Error('Unexpected output volume'));
    });
    child.stdout.on('data', chunk => {
      output += chunk.toString('utf8');
      bytes += chunk.length;
      if (bytes > 64 * 1024) cancel.abort(new Error('Unexpected output volume'));
      if (!sent && output.includes('positive started\n')) {
        sent = true;
        child.send(signal, error => { if (error) cancel.abort(error); });
      }
    });
    const [code, terminatedBy] = await once(child, 'exit', { signal: cancel.signal });
    assert.equal(sent, true);
    assert.equal(code, status);
    assert.equal(terminatedBy, null);
    assert.deepEqual(JSON.parse(readFileSync(join(fixture.root, 'fixture-at-child-close.json'), 'utf8')), { exists: true, signal });
    assert.equal(readFileSync(join(fixture.root, 'calls.jsonl'), 'utf8').trim().split('\n').length, 1);
    const receipt = JSON.parse(readFileSync(join(fixture.report, 'formatting-health.json'), 'utf8'));
    assert.equal(receipt.complete, false);
    assert.equal(receipt.ok, false);
    assertCleaned(fixture);
  });
}
