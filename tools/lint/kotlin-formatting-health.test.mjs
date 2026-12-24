// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { fork, spawnSync } from 'node:child_process';
import { once } from 'node:events';
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, rmSync, unlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { delimiter, join } from 'node:path';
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
  copyFileSync(new URL('../ci/gradle-arguments.mjs', import.meta.url), join(root, 'tools/ci/gradle-arguments.mjs'));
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
  if (mode === 'actual-wrapper') {
    for (const file of ['run-gradle.mjs', 'check-gradle-diagnostics.mjs', 'bazel-diagnostics.mjs', 'native-provisioning.mjs',
      'gradle-memory-options.mjs', 'gradle-memory-probe.mjs', 'gradle-launch.mjs', 'read-evidence.mjs',
      'windows-private-root.mjs', 'windows-evidence.mjs', 'gradle-diagnostics.json', 'native-provisioning-diagnostics.json']) {
      copyFileSync(new URL('../ci/' + file, import.meta.url), join(root, 'tools/ci', file));
    }
    writeFileSync(join(root, 'git'), `#!${process.execPath}
if (process.argv[2] === 'rev-parse') console.log('a'.repeat(40));
else if (process.argv[2] === 'status') console.log('');
else process.exitCode = 1;
`, { mode: 0o755 });
    writeFileSync(join(root, 'gradlew'), `#!${process.execPath}
import { appendFileSync } from 'node:fs';
appendFileSync('gradle-argv.jsonl', JSON.stringify(process.argv.slice(2)) + '\\n');
console.log('BUILD SUCCESSFUL in 1s');
`, { mode: 0o755 });
  }
  return { root, module, cli, report: join(root, 'report'), cleanup };
}

function run(t, mode, reader, args = []) {
  const fixture = checkout(t, mode, reader);
  const env = { ...process.env, PATH: fixture.root + delimiter + process.env.PATH };
  for (const key of Object.keys(env)) if (key.startsWith('GITHUB_') || key === 'GVY_GRADLE_MEMORY_PROBE' || key === 'GVY_GRADLE_MEMORY_PROFILE') delete env[key];
  const result = spawnSync(process.execPath, [fixture.cli, '--report-root', fixture.report, ...args], {
    cwd: fixture.root, env, encoding: 'utf8', timeout: 10_000, maxBuffer: 1024 * 1024,
  });
  assert.ifError(result.error);
  return { ...fixture, result, receipt: () => JSON.parse(readFileSync(join(fixture.report, 'formatting-health.json'), 'utf8')) };
}

function assertCleaned(fixture) {
  assert.deepEqual(readdirSync(fixture.module).filter(name => name.startsWith('formatting-health-')), []);
}

test('a missing shared argument dependency retires an earlier successful formatter receipt', t => {
  const fixture = checkout(t);
  mkdirSync(fixture.report);
  const receiptPath = join(fixture.report, 'formatting-health.json');
  writeFileSync(receiptPath, JSON.stringify({ schemaVersion: 1, complete: true, ok: true }));
  unlinkSync(join(fixture.root, 'tools/ci/gradle-arguments.mjs'));
  const result = spawnSync(process.execPath, ['--max-old-space-size=128', fixture.cli, '--report-root', fixture.report], {
    cwd: fixture.root, timeout: 10000, encoding: 'utf8', maxBuffer: 1024 * 1024,
  });
  assert.ifError(result.error); assert.equal(result.status, 1);
  const receipt = JSON.parse(readFileSync(receiptPath));
  assert.equal(receipt.complete, false); assert.equal(receipt.ok, false);
  assertCleaned(fixture);
});

for (const signal of ['SIGINT', 'SIGTERM']) test(`queued ${signal} during the final formatter receipt write retains original runs and fails cancellation`, t => {
  if (process.platform === 'win32') return t.skip('POSIX self-signal delivery required');
  const fixture = checkout(t);
  const receipt = join(fixture.report, 'formatting-health.json');
  const proofPath = join(fixture.root, 'queued-proof.json');
  const driver = join(fixture.root, 'queued-driver.mjs');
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
  const result = spawnSync(process.execPath, ['--max-old-space-size=128', driver], { cwd: fixture.root,
    timeout: 10000, encoding: 'utf8', maxBuffer: 1024 * 1024 });
  assert.ifError(result.error);
  const proof = JSON.parse(readFileSync(proofPath));
  t.diagnostic(JSON.stringify({ signal, sent: proof.sent, delivered: proof.delivered, handlersAtWrite: proof.handlersAtWrite,
    exitCode: proof.exitCode, complete: proof.receipt.complete, ok: proof.receipt.ok, originalExits: proof.receipt.runs.map(run => run.originalCommandExitCode) }));
  assert.equal(proof.sent, true); assert(proof.delivered >= 1); assert(proof.handlersAtWrite >= 2);
  assert.equal(result.status, signal === 'SIGINT' ? 130 : 143, result.stderr);
  assert.equal(proof.receipt.complete, false); assert.equal(proof.receipt.ok, false);
  assert.deepEqual(proof.receipt.runs.map(run => run.originalCommandExitCode), [0, 1, 0, 0, 0]);
  assertCleaned(fixture);
});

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

for (const tail of [[], ['--', '--parallel', '--no-build-cache']]) test(`normalizes owned formatter controls with ${tail.length ? 'task arguments' : 'explicit Gradle options'} in every producer command`, t => {
  const retained = ['--offline', '--init-script', 'native profile.gradle', '-Dnative.token=profile-token',
    '-Dorg.gradle.java.installations.paths=/jdk17,/jdk21', '-Dorg.gradle.jvmargs=-Xmx512m -XX:MaxMetaspaceSize=512m',
    '-P', '--no-build-cache', '-D', '--parallel', '--project-dir', '--no-build-cache'];
  const args = [...retained, '--build-cache', '--no-build-cache', '--configuration-cache', '--no-configuration-cache',
    '--parallel', '--no-parallel', '--rerun-tasks', '--rerun-tasks', ...tail];
  const fixture = run(t, 'healthy', true, ['--', ...args]);
  assert.equal(fixture.result.status, 0, fixture.result.stderr);
  const calls = readFileSync(join(fixture.root, 'calls.jsonl'), 'utf8').trim().split('\n').map(JSON.parse);
  assert.equal(calls.length, 5);
  for (const [index, call] of calls.entries()) {
    assert.equal(call.command[4], call.task);
    assert.deepEqual(call.command.slice(5), [...retained, '--init-script',
      join(fixture.receipt().runs[index].output, 'control.gradle'),
      '--rerun-tasks', '--no-build-cache', '--no-configuration-cache', '--no-parallel', ...tail]);
    assert.deepEqual(fixture.receipt().runs[index].command, call.command);
  }
  assert.deepEqual(fixture.receipt().runs.map(run => run.originalCommandExitCode), [0, 1, 0, 0, 0]);
  assertCleaned(fixture);
});

test('formatter composes singleton controls through the actual capture wrapper to fake Gradle', t => {
  const fixture = run(t, 'actual-wrapper', true, ['--', '--init-script', 'native.gradle', '--console', 'rich', '--warning-mode=none',
    '--no-daemon', '--max-workers=1', '--no-build-cache', '--build-cache', '--no-configuration-cache', '--configuration-cache',
    '--parallel', '--no-parallel', '--rerun-tasks']);
  // Fake Gradle records argv only; missing formatter model must still fail the health oracle.
  assert.equal(fixture.result.status, 1);
  const receipt = fixture.receipt();
  const actual = readFileSync(join(fixture.root, 'gradle-argv.jsonl'), 'utf8').trim().split('\n').map(JSON.parse);
  assert.equal(actual.length, 1);
  assert.deepEqual(actual[0], [taskPrefix + 'spotlessKotlinCheck', '--init-script', 'native.gradle', '--no-daemon', '--max-workers=1',
    '--init-script', join(receipt.runs[0].output, 'control.gradle'), '--rerun-tasks', '--no-build-cache',
    '--no-configuration-cache', '--no-parallel', '--console=plain', '--warning-mode=all', '-Dorg.gradle.deprecation.trace=true']);
  assert.equal(receipt.runs[0].originalCommandExitCode, 0);
  assert.equal(receipt.ok, false);
  assertCleaned(fixture);
});

for (const argument of ['--parallel=true', '--rerun-tasks=false', '--no-build-cache=false', '--configuration-cache=']) {
  test(`formatter rejects valued owned boolean ${argument} before a producer starts`, t => {
    const fixture = run(t, 'healthy', true, ['--', argument]);
    assert.equal(fixture.result.status, 1);
    assert.match(fixture.result.stderr, /Gradle option takes no argument/);
    assert.equal(existsSync(join(fixture.root, 'calls.jsonl')), false);
    assertCleaned(fixture);
  });
}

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
