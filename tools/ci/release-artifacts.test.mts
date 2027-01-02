// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { spawnSync, type SpawnSyncReturns } from 'node:child_process';
import { chmodSync, cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import test, { type TestContext } from 'node:test';
import { fileURLToPath } from 'node:url';
import { crc32 } from 'node:zlib';

interface FixtureOptions {
  serverVersion?: string;
  commit?: string;
  dirty?: boolean;
  stale?: boolean;
  staleStaged?: boolean;
  mode?: string;
  license?: string;
}

interface RecordedCall {
  tool: string;
  args: string[];
  local?: string;
  runtime?: string;
  force?: string;
  fallback?: string;
  skip?: string;
  fresh?: boolean;
}

interface ReleaseFixture {
  root: string;
  editor: string;
  originalPackage: string;
  run: (...extra: string[]) => SpawnSyncReturns<string>;
  command: (program: string, args: readonly string[]) => SpawnSyncReturns<string>;
  calls: () => RecordedCall[];
}

const require = createRequire(import.meta.url);
const { readZipEntry } = require('../../editors/code/tools/zip.js') as {
  readZipEntry: (zipPath: string, name: string) => Buffer;
};
const repository = resolve(dirname(fileURLToPath(import.meta.url)), '../..');
const commit = '0123456789abcdef0123456789abcdef01234567';
const version = '0.5.4';
const fiveMiB = Buffer.alloc(5 * 1024 * 1024);

// Stored ZIP fixtures exercise the production ZIP reader without a dependency or JVM.
function zip(entries: ReadonlyArray<readonly [string, string | Buffer]>): Buffer {
  const local: Buffer[] = [];
  const central: Buffer[] = [];
  let offset = 0;
  for (const [name, contents] of entries) {
    const filename = Buffer.from(name);
    const bytes = Buffer.from(contents);
    const header = Buffer.alloc(30);
    header.writeUInt32LE(0x04034b50, 0);
    header.writeUInt16LE(20, 4);
    header.writeUInt32LE(crc32(bytes), 14);
    header.writeUInt32LE(bytes.length, 18);
    header.writeUInt32LE(bytes.length, 22);
    header.writeUInt16LE(filename.length, 26);
    const directory = Buffer.alloc(46);
    directory.writeUInt32LE(0x02014b50, 0);
    directory.writeUInt16LE(20, 4);
    directory.writeUInt16LE(20, 6);
    header.copy(directory, 8, 6, 28);
    directory.writeUInt32LE(offset, 42);
    local.push(header, filename, bytes);
    central.push(directory, filename);
    offset += header.length + filename.length + bytes.length;
  }
  const index = Buffer.concat(central);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(entries.length, 8);
  end.writeUInt16LE(entries.length, 10);
  end.writeUInt32LE(index.length, 12);
  end.writeUInt32LE(offset, 16);
  return Buffer.concat([...local, index, end]);
}

const serverCache = new Map<string, Buffer>();
function server(serverVersion = version, sha = commit, dirty = false): Buffer {
  const key = `${serverVersion}\0${sha}\0${dirty}`;
  let cached = serverCache.get(key);
  if (!cached) {
    cached = zip([
      ['version.properties', `version=${serverVersion}\ndisplayVersion=${serverVersion}\ngitSha=${sha}\ngitDirty=${dirty}\n`],
      ['org/codehaus/groovy/ast/ClassNode.class', fiveMiB],
    ]);
    serverCache.set(key, cached);
  }
  return cached;
}

function fixture(t: TestContext, options: FixtureOptions = {}): ReleaseFixture {
  const root = realpathSync(mkdtempSync(join(tmpdir(), 'gvy release test-')));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const editor = join(root, 'editors/code');
  mkdirSync(join(root, 'tools/ci'), { recursive: true });
  mkdirSync(join(root, 'bin'));
  mkdirSync(join(root, 'gls/build/libs'), { recursive: true });
  cpSync(join(repository, 'tools/release.sh'), join(root, 'tools/release.sh'));
  cpSync(join(repository, 'Makefile'), join(root, 'Makefile'));
  cpSync(join(repository, 'tools/ci/release-artifacts.mts'), join(root, 'tools/ci/release-artifacts.mts'));
  cpSync(join(repository, 'tools/ci/release-version.mts'), join(root, 'tools/ci/release-version.mts'));
  cpSync(join(repository, 'editors/code/tools'), join(editor, 'tools'), { recursive: true });
  const originalPackage = '{ "name": "gvy", "publisher": "fixture", "version": "0.1.0" }\n';
  writeFileSync(join(editor, 'package.json'), originalPackage);
  chmodSync(join(editor, 'package.json'), 0o644);
  writeFileSync(join(root, 'fresh.jar'), server(options.serverVersion ?? version, options.commit ?? commit, options.dirty ?? false));
  writeFileSync(join(root, 'pinned.jar'), server('0.4.8-SNAPSHOT'));
  writeFileSync(join(root, 'fixture-zip.cjs'), `const { crc32 } = require('node:zlib');\n${zip.toString()}\nmodule.exports = zip;\n`);
  writeFileSync(join(root, 'bin/uv'), '#!/bin/bash\nprintf "%s\\n" "$@" > "$FIXTURE_ROOT/uv-args"\n[[ "${FIXTURE_LICENSE_RESULT:-pass}" != fail ]]\n', { mode: 0o755 });
  writeFileSync(join(root, 'bin/git'), '#!/bin/bash\nif [[ "$1" = show-ref ]]; then exit 2; fi\nif [[ "$1" = check-ref-format ]]; then exit 0; fi\nprintf "%s\\n" "$FIXTURE_COMMIT"\n', { mode: 0o755 });
  writeFileSync(join(root, 'gradlew'), `#!${process.execPath}
const fs = require('node:fs');
const path = require('node:path');
fs.appendFileSync('calls.jsonl', JSON.stringify({tool:'gradle',args:process.argv.slice(2)})+'\\n');
if (process.argv.includes('printVersion')) {
  console.log(['Base version: 0.5.4', 'Final version: 0.5.4-SNAPSHOT', 'GITHUB_REF_TYPE: not set', 'GITHUB_HEAD_REF: not set', 'Is release build: false'].join('\\n'));
}
if (process.argv.some(a => /shadowJar|stageEditorServer/.test(a))) {
  fs.mkdirSync('gls/build/editor-server', {recursive:true});
  if (process.env.FIXTURE_MODE !== 'missing-server') fs.copyFileSync('fresh.jar', 'gls/build/editor-server/gls.jar');
  fs.copyFileSync('fresh.jar', 'gls/build/libs/gls-0.5.4-all.jar');
}
`, { mode: 0o755 });
  writeFileSync(join(root, 'bin/pnpm'), `#!${process.execPath}
const fs = require('node:fs');
const path = require('node:path');
const {spawnSync} = require('node:child_process');
const root = process.env.FIXTURE_ROOT;
const args = process.argv.slice(2);
fs.appendFileSync(path.join(root,'calls.jsonl'), JSON.stringify({tool:'pnpm',args,local:process.env.GLS_LOCAL_JAR,runtime:process.env.GVY_RUNTIME_SOURCE,force:process.env.FORCE_DOWNLOAD,fallback:process.env.GLS_ALLOW_PINNED_FALLBACK,skip:process.env.SKIP_PREPARE_SERVER})+'\\n');
if (args[0] === 'install') fs.mkdirSync('node_modules', {recursive:true});
if (args[0] === 'install' || args[0] === 'run') {
  if (process.env.GLS_LOCAL_JAR) {
    const result = spawnSync(process.execPath, ['tools/prepare-server.js'], {stdio:'inherit',env:process.env});
    if (result.status !== 0) process.exit(result.status ?? 1);
  } else {
    fs.mkdirSync('server', {recursive:true});
    fs.copyFileSync(path.join(root,'pinned.jar'), 'server/gls.jar');
  }
}
if (args[0] === 'run' && args[1] === 'package') {
  if (process.env.FIXTURE_MODE === 'package-failure') process.exit(31);
  if (process.env.FIXTURE_MODE === 'missing-output') process.exit(0);
  const zip = require(path.join(root,'fixture-zip.cjs'));
  const outputIndex = args.indexOf('--out');
  const output = outputIndex < 0 ? 'gvy-0.5.4.vsix' : args[outputIndex+1];
  const pkg = JSON.parse(fs.readFileSync('package.json','utf8'));
  if (process.env.FIXTURE_MODE === 'wrong-version') pkg.version = '0.4.8';
  const jar = fs.readFileSync(process.env.FIXTURE_MODE === 'wrong-server' ? path.join(root,'pinned.jar') : 'server/gls.jar');
  fs.writeFileSync(output,zip([['extension/package.json',JSON.stringify(pkg)],['extension/server/gls.jar',jar]]));
}
`, { mode: 0o755 });
  if (options.stale) {
    writeFileSync(join(root, 'gls/build/libs/gls-0.1.0-all.jar'), server('0.1.0'));
    writeFileSync(join(editor, 'aaa-stale.vsix'), zip([['extension/package.json', '{}']]));
  }
  if (options.staleStaged) {
    mkdirSync(join(root, 'gls/build/editor-server'), { recursive: true });
    writeFileSync(join(root, 'gls/build/editor-server/gls.jar'), server('0.1.0'));
  }
  const environment: NodeJS.ProcessEnv = {
    ...process.env,
    PATH: `${root}/bin:${process.env.PATH}`,
    CI: 'true',
    FIXTURE_ROOT: root,
    FIXTURE_COMMIT: commit,
    FIXTURE_MODE: options.mode ?? '',
    FIXTURE_LICENSE_RESULT: options.license ?? 'pass',
    GLS_USE_PINNED: 'true',
    GLS_CHANNEL: 'pinned',
    GLS_REQUIRE_FRESH: 'true',
    SKIP_PREPARE_SERVER: 'true',
  };
  const command = (program: string, args: readonly string[]): SpawnSyncReturns<string> => spawnSync(program, args, {
    // Allow shared-host I/O contention while bounding hung fixture commands.
    cwd: root, encoding: 'utf8', timeout: 60000, env: environment,
  });
  const run = (...extra: string[]): SpawnSyncReturns<string> =>
    command('bash', ['tools/release.sh', 'build', '--version', `v${version}`, ...extra]);
  return {
    root, editor, originalPackage, run, command,
    calls: () => readFileSync(join(root, 'calls.jsonl'), 'utf8').trim().split('\n').map(line => JSON.parse(line) as RecordedCall),
  };
}

function realGitFixture(t: TestContext) {
  const f = fixture(t);
  rmSync(join(f.root, 'bin/git'));
  const git = (...args: string[]): string => {
    const result = f.command('/usr/bin/git', ['-c', 'commit.gpgSign=false', '-c', 'tag.gpgSign=false', ...args]);
    assert.equal(result.status, 0, result.stdout + result.stderr);
    return result.stdout.trim();
  };
  git('init', '--quiet');
  git('config', 'user.name', 'Release fixture');
  git('config', 'user.email', 'fixture@example.invalid');
  const tree = git('mktree');
  const sha = git('commit-tree', tree, '-m', 'Fixture source');
  git('update-ref', 'HEAD', sha);
  writeFileSync(join(f.root, 'fresh.jar'), server(version, sha));
  return { ...f, git, tree, sha };
}

function expectedLicenseArgs(root: string): string[] {
  return ['run', '--offline', '--locked', '--no-dev', '--project', join(root, '.reuse'),
    'python', join(root, '.reuse/check.py'), '--root', root];
}

test('failed license check blocks release build before deleting outputs or invoking build tools', t => {
  const f = fixture(t, { license: 'fail' });
  mkdirSync(join(f.root, 'dist'));
  writeFileSync(join(f.root, 'dist/sentinel'), 'keep output');
  const result = f.run();
  assert.notEqual(result.status, 0);
  assert.equal(readFileSync(join(f.root, 'dist/sentinel'), 'utf8'), 'keep output');
  assert.equal(readFileSync(join(f.editor, 'package.json'), 'utf8'), f.originalPackage);
  assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
  assert.deepEqual(readFileSync(join(f.root, 'uv-args'), 'utf8').trimEnd().split('\n'), expectedLicenseArgs(f.root));
});

test('make release-publish inherits the fail-closed license barrier', t => {
  const f = fixture(t, { license: 'fail' });
  mkdirSync(join(f.root, 'dist'));
  writeFileSync(join(f.root, 'dist/sentinel'), 'keep output');
  const result = f.command('make', ['release-publish', 'RELEASE_VERSION=v0.5.4']);
  assert.notEqual(result.status, 0);
  assert.equal(readFileSync(join(f.root, 'dist/sentinel'), 'utf8'), 'keep output');
  assert.equal(readFileSync(join(f.editor, 'package.json'), 'utf8'), f.originalPackage);
  assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
  assert.deepEqual(readFileSync(join(f.root, 'uv-args'), 'utf8').trimEnd().split('\n'), expectedLicenseArgs(f.root));
});

test('passing license check allows the verified release build', t => {
  const f = fixture(t);
  const result = f.run();
  assert.equal(result.status, 0, result.stdout + result.stderr);
  assert.deepEqual(readFileSync(join(f.root, 'uv-args'), 'utf8').trimEnd().split('\n'), expectedLicenseArgs(f.root));
  assert.ok(f.calls().some(call => call.tool === 'gradle'));
  assert.equal(readFileSync(join(f.editor, 'package.json'), 'utf8'), f.originalPackage);
});

test('failed license check preserves an existing checksum manifest', t => {
  const f = fixture(t, { license: 'fail' });
  mkdirSync(join(f.root, 'dist'));
  writeFileSync(join(f.root, 'dist/checksums.txt'), 'keep manifest');
  writeFileSync(join(f.root, 'dist/artifact'), 'artifact');
  const result = f.command('bash', ['tools/release.sh', 'checksums']);
  assert.notEqual(result.status, 0);
  assert.equal(readFileSync(join(f.root, 'dist/checksums.txt'), 'utf8'), 'keep manifest');
  assert.deepEqual(readFileSync(join(f.root, 'uv-args'), 'utf8').trimEnd().split('\n'), expectedLicenseArgs(f.root));
});

test('read-only release commands do not require the license environment', t => {
  const f = fixture(t, { license: 'fail' });
  for (const args of [['--help'], ['validate', '--version', 'v0.5.4'], ['build', '--version', 'v0.5.4', '--dry-run']]) {
    const result = f.command('bash', ['tools/release.sh', ...args]);
    assert.equal(result.status, 0, result.stdout + result.stderr);
    assert.equal(existsSync(join(f.root, 'uv-args')), false);
  }
});

for (const kind of ['lightweight', 'annotated']) {
  for (const matches of [true, false]) {
    test(`an existing ${kind} release tag ${matches ? 'matches HEAD' : 'rejects another HEAD before artifact cleanup'}`, t => {
      const f = realGitFixture(t);
      f.git('tag', ...(kind === 'annotated' ? ['-a', '-m', 'Fixture release'] : []), 'v0.5.4');
      if (!matches) {
        const newer = f.git('commit-tree', f.tree, '-p', f.sha, '-m', 'Newer source');
        f.git('update-ref', 'HEAD', newer);
        writeFileSync(join(f.root, 'fresh.jar'), server(version, newer));
      }
      mkdirSync(join(f.root, 'dist'));
      writeFileSync(join(f.root, 'dist/previous-artifact'), 'previous verified artifact');
      const result = f.run();
      if (matches) {
        assert.equal(result.status, 0, result.stdout + result.stderr);
        const receipt = JSON.parse(readFileSync(join(f.root, 'dist/release.json'), 'utf8')) as { commit: string };
        assert.equal(receipt.commit, f.sha);
      } else {
        assert.equal(readFileSync(join(f.root, 'dist/previous-artifact'), 'utf8'), 'previous verified artifact');
        assert.notEqual(result.status, 0);
        assert.match(result.stdout + result.stderr, /Release tag.*does not match HEAD/);
        assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
      }
    });
  }
}

test('a release build remains supported before its tag exists', t => {
  const f = realGitFixture(t);
  const result = f.run();
  assert.equal(result.status, 0, result.stdout + result.stderr);
  assert.equal((JSON.parse(readFileSync(join(f.root, 'dist/release.json'), 'utf8')) as { commit: string }).commit, f.sha);
});

for (const condition of ['noncommit', 'malformed', 'read-error', 'unsupported-git']) {
  test(`an existing release tag fails closed for ${condition} before changing artifacts`, t => {
    const f = realGitFixture(t);
    if (condition === 'noncommit') {
      f.git('update-ref', 'refs/tags/v0.5.4', f.git('hash-object', '-w', 'editors/code/package.json'));
    } else if (condition === 'malformed') {
      writeFileSync(join(f.root, '.git/refs/tags/v0.5.4'), 'invalid object id\n');
    } else {
      f.git('tag', 'v0.5.4');
      const exitCode = condition === 'read-error' ? 17 : 129;
      writeFileSync(join(f.root, 'bin/git'), `#!/bin/bash\nif [[ "$1" = show-ref ]]; then exit ${exitCode}; fi\nexec /usr/bin/git "$@"\n`, { mode: 0o755 });
    }
    mkdirSync(join(f.root, 'dist'));
    writeFileSync(join(f.root, 'dist/previous-artifact'), 'previous verified artifact');
    const result = f.run();
    assert.equal(readFileSync(join(f.root, 'dist/previous-artifact'), 'utf8'), 'previous verified artifact');
    assert.equal(result.status, condition === 'read-error' ? 17 : condition === 'unsupported-git' ? 129 : 1);
    assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
  });
}

test('preview preserves existing artifacts even when a release tag points elsewhere', t => {
  const f = realGitFixture(t);
  f.git('tag', 'v0.5.4');
  f.git('update-ref', 'HEAD', f.git('commit-tree', f.tree, '-p', f.sha, '-m', 'Newer source'));
  mkdirSync(join(f.root, 'dist'));
  writeFileSync(join(f.root, 'dist/previous-artifact'), 'previous verified artifact');
  const result = f.run('--dry-run');
  assert.equal(result.status, 0, result.stdout + result.stderr);
  assert.equal(readFileSync(join(f.root, 'dist/previous-artifact'), 'utf8'), 'previous verified artifact');
  assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
});

const malformedVersions = ['0.5.4-..', '0.5.4-rc..1', '0.5.4-01', '00.5.4', '0.05.4', '9007199254740992.5.4', '0.5.4\n'];
for (const candidate of [...malformedVersions, '0.5.4-foo.lock']) {
  test(`release input ${JSON.stringify(`v${candidate}`)} fails before cleanup or staging`, t => {
    const f = realGitFixture(t);
    mkdirSync(join(f.root, 'dist'));
    writeFileSync(join(f.root, 'dist/verified-artifact'), 'previous verified artifact');
    writeFileSync(join(f.root, 'gradlew'), '#!/bin/bash\ntouch staging-started\nexit 43\n', { mode: 0o755 });
    const result = f.command('/bin/bash', ['tools/release.sh', 'build', '--version', `v${candidate}`]);
    assert.equal(readFileSync(join(f.root, 'dist/verified-artifact'), 'utf8'), 'previous verified artifact');
    assert.notEqual(result.status, 0);
    assert.equal(existsSync(join(f.root, 'staging-started')), false);
    assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
  });
}

for (const candidate of malformedVersions) {
  test(`artifact verification rejects malformed release version ${JSON.stringify(candidate)}`, t => {
    const f = fixture(t);
    const jar = join(f.root, 'candidate.jar');
    const vsix = join(f.root, 'candidate.vsix');
    const jarBytes = server(candidate.split('-')[0]);
    writeFileSync(jar, jarBytes);
    writeFileSync(vsix, zip([['extension/package.json', JSON.stringify({ version: candidate })], ['extension/server/gls.jar', jarBytes]]));
    const result = f.command(process.execPath, ['tools/ci/release-artifacts.mts', jar, vsix, candidate, commit]);
    assert.notEqual(result.status, 0, result.stdout + result.stderr);
    assert.match(result.stderr, /Usage: release-artifacts/);
    assert.equal(existsSync(join(f.root, 'release.json')), false);
  });
}

for (const prefix of ['v', 'vscode-groovy-v']) {
  test(`a real Git checkout accepts a valid RC release with prefix ${prefix}`, t => {
    const f = realGitFixture(t);
    const result = f.run('--version', `${prefix}0.5.4-rc.1`);
    assert.equal(result.status, 0, result.stdout + result.stderr);
    assert.equal((JSON.parse(readFileSync(join(f.root, 'dist/release.json'), 'utf8')) as { version: string }).version, '0.5.4-rc.1');
  });
}

test('preview rejects a SemVer prerelease that is not a valid Git refname', t => {
  const f = realGitFixture(t);
  const result = f.run('--version', 'v0.5.4-foo.lock', '--dry-run');
  assert.notEqual(result.status, 0, result.stdout + result.stderr);
  assert.equal(existsSync(join(f.root, 'dist')), false);
  assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
});

test('release build prepares and packages the exact current server despite inherited pinned selection', t => {
  const f = fixture(t);
  const result = f.run();
  assert.equal(result.status, 0, result.stdout + result.stderr);
  const jar = readFileSync(join(f.root, 'dist/gls-0.5.4.jar'));
  assert.ok(readZipEntry(join(f.root, 'dist/gvy-0.5.4.vsix'), 'extension/server/gls.jar').equals(jar),
    'the embedded server must be byte-identical to the standalone artifact');
  const gradleCalls = f.calls().filter(c => c.tool === 'gradle');
  assert.ok(gradleCalls.some(c => c.args.includes(':gls:stageEditorServer') && c.args.includes('stageFileExecutionRuntime')),
    'release build must stage both the editor server and the file execution runtime');
  for (const call of f.calls().filter(c => c.tool === 'pnpm')) {
    assert.equal(call.local, join(f.root, 'dist/gls-0.5.4.jar'));
    assert.equal(call.runtime, join(f.root, 'gls/build/editor-server/runtime'));
    assert.equal(call.force, 'true');
    assert.equal(call.fallback, 'false');
    assert.equal(call.skip, 'false');
  }
  const receipt = JSON.parse(readFileSync(join(f.root, 'dist/release.json'), 'utf8')) as {
    commit: string;
    server: { version: string; dirty: boolean };
  };
  assert.equal(receipt.commit, commit);
  assert.equal(receipt.server.version, version);
  assert.equal(receipt.server.dirty, false);
  assert.equal(readFileSync(join(f.editor, 'package.json'), 'utf8'), f.originalPackage);
});

test('stale JARs and VSIX files cannot be selected from a reused checkout', t => {
  const f = fixture(t, { stale: true });
  const result = f.run();
  assert.equal(result.status, 0, result.stdout + result.stderr);
  assert.ok(readFileSync(join(f.root, 'dist/gls-0.5.4.jar')).equals(readFileSync(join(f.root, 'fresh.jar'))));
  assert.deepEqual(readdirSync(join(f.root, 'dist')).sort(), ['gls-0.5.4.jar', 'gvy-0.5.4.vsix', 'release.json']);
});

for (const mode of ['missing-output', 'missing-server']) {
  test(`stale artifacts cannot satisfy ${mode}`, t => {
    const f = fixture(t, { stale: true, mode });
    assert.notEqual(f.run().status, 0);
    assert.equal(existsSync(join(f.root, 'dist/release.json')), false);
  });
}

for (const mode of ['wrong-server', 'wrong-version', 'missing-output', 'package-failure']) {
  test(`release build fails closed for ${mode} and restores package.json`, t => {
    const f = fixture(t, { mode });
    const result = f.run();
    assert.notEqual(result.status, 0, result.stdout + result.stderr);
    assert.equal(readFileSync(join(f.editor, 'package.json'), 'utf8'), f.originalPackage);
    assert.equal(existsSync(join(f.root, 'dist/release.json')), false);
  });
}

for (const options of [{ serverVersion: '0.4.8' }, { commit: 'a'.repeat(40) }, { dirty: true }]) {
  test(`release build rejects incorrect server provenance ${JSON.stringify(options)}`, t => {
    const f = fixture(t, options);
    assert.notEqual(f.run().status, 0);
    assert.equal(readFileSync(join(f.editor, 'package.json'), 'utf8'), f.originalPackage);
  });
}

test('dry run previews outputs without building or creating artifacts', t => {
  const f = fixture(t);
  const result = f.run('--dry-run');
  assert.equal(result.status, 0, result.stdout + result.stderr);
  assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
  assert.equal(existsSync(join(f.root, 'dist')), false);
  assert.match(result.stdout, /gls-0\.5\.4\.jar/);
  assert.match(result.stdout, /gvy-0\.5\.4\.vsix/);
  assert.equal(readFileSync(join(f.editor, 'package.json'), 'utf8'), f.originalPackage);
});

test('dry run preserves previously verified artifacts and their manifest', t => {
  const f = fixture(t);
  const dist = join(f.root, 'dist');
  mkdirSync(dist);
  const originals = { 'gls-0.5.4.jar': 'verified server', 'gvy-0.5.4.vsix': 'verified editor', 'checksums.txt': 'verified checksums' };
  for (const [name, content] of Object.entries(originals)) writeFileSync(join(dist, name), content);
  const result = f.run('--dry-run');
  assert.equal(result.status, 0, result.stdout + result.stderr);
  assert.deepEqual(readdirSync(dist).sort(), Object.keys(originals).sort());
  for (const [name, content] of Object.entries(originals)) assert.equal(readFileSync(join(dist, name), 'utf8'), content);
  assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
});

for (const command of ['checksums', 'validate', 'smoke-test']) {
  test(`dry-run rejects ${command} without changing files or running tools`, t => {
    const f = fixture(t);
    const dist = join(f.root, 'dist');
    mkdirSync(dist);
    writeFileSync(join(dist, 'gls-0.5.4.jar'), 'verified server');
    writeFileSync(join(dist, 'checksums.txt'), 'previous verified manifest\n');
    writeFileSync(join(f.root, 'bin/java'), '#!/bin/bash\ntouch java-called\n', { mode: 0o755 });
    const result = f.command('bash', ['tools/release.sh', command, '--version', 'v0.5.4', '--dry-run']);
    assert.notEqual(result.status, 0, result.stdout + result.stderr);
    assert.match(result.stdout + result.stderr, /--dry-run is supported only for build/);
    assert.equal(readFileSync(join(dist, 'checksums.txt'), 'utf8'), 'previous verified manifest\n');
    assert.deepEqual(readdirSync(dist).sort(), ['checksums.txt', 'gls-0.5.4.jar']);
    assert.equal(existsSync(join(f.root, 'java-called')), false);
    assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
  });
}

test('an unrelated package.json backup is preserved', t => {
  const f = fixture(t);
  const backup = join(f.editor, 'package.json.bak');
  writeFileSync(backup, 'unrelated recovery file');
  assert.equal(f.run().status, 0);
  assert.equal(readFileSync(backup, 'utf8'), 'unrelated recovery file');
});

test('malformed versions fail before touching existing artifacts', t => {
  const f = fixture(t);
  mkdirSync(join(f.root, 'dist'));
  writeFileSync(join(f.root, 'dist/previous-artifact'), 'keep');
  const result = f.run('--version', '../invalid');
  assert.notEqual(result.status, 0);
  assert.equal(readFileSync(join(f.root, 'dist/previous-artifact'), 'utf8'), 'keep');
  assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
});

for (const extra of [['--dryrun'], ['--unknown-option'], ['extra', 'arguments']]) {
  test(`unsupported build arguments ${extra.join(' ')} fail before changing artifacts or invoking tools`, t => {
    const f = fixture(t);
    const dist = join(f.root, 'dist');
    mkdirSync(dist);
    writeFileSync(join(dist, 'previous-artifact'), 'previous verified artifact');
    writeFileSync(join(dist, 'checksums.txt'), 'previous verified manifest\n');
    writeFileSync(join(f.root, 'bin/git'), '#!/bin/bash\ntouch git-called\nprintf "%s\\n" "$FIXTURE_COMMIT"\n', { mode: 0o755 });
    writeFileSync(join(f.root, 'gradlew'), '#!/bin/bash\ntouch build-started\nexit 37\n', { mode: 0o755 });
    const result = f.run(...extra);
    assert.equal(existsSync(join(dist, 'previous-artifact')), true, result.stdout + result.stderr);
    assert.equal(result.status, 1, result.stdout + result.stderr);
    assert.match(result.stdout + result.stderr, /Unknown option|Expected exactly one command/);
    assert.equal(readFileSync(join(dist, 'previous-artifact'), 'utf8'), 'previous verified artifact');
    assert.equal(readFileSync(join(dist, 'checksums.txt'), 'utf8'), 'previous verified manifest\n');
    assert.equal(existsSync(join(f.root, 'git-called')), false);
    assert.equal(existsSync(join(f.root, 'build-started')), false);
    assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
  });
}

test('recognized global options can precede the build command', t => {
  const f = fixture(t);
  const result = f.command('bash', ['tools/release.sh', '--dry-run', '--version', 'v0.5.4', 'build']);
  assert.equal(result.status, 0, result.stdout + result.stderr);
  assert.equal(existsSync(join(f.root, 'dist')), false);
  assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
});

for (const options of [[], ['--version', 'v0.5.4', '--dry-run']]) {
  test(`native Bash reports usage when no command follows ${options.join(' ') || 'an empty invocation'}`, t => {
    const f = fixture(t);
    const result = f.command('/bin/bash', ['tools/release.sh', ...options]);
    assert.equal(result.status, 1, result.stdout + result.stderr);
    assert.match(result.stdout + result.stderr, /Expected exactly one command/);
    assert.match(result.stdout + result.stderr, /Usage:/);
    assert.doesNotMatch(result.stdout + result.stderr, /unbound variable/);
    assert.equal(existsSync(join(f.root, 'dist')), false);
    assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
  });
}

for (const mode of ['', 'package-failure']) {
  test(`package.json permissions survive ${mode || 'successful packaging'}`, t => {
    const f = fixture(t, { mode });
    const result = f.run();
    assert.equal(result.status, mode ? 31 : 0, result.stdout + result.stderr);
    assert.equal(statSync(join(f.editor, 'package.json')).mode & 0o777, 0o644);
    assert.equal(readFileSync(join(f.editor, 'package.json'), 'utf8'), f.originalPackage);
  });
}

for (const condition of ['unavailable-git', 'unusable-gradle-wrapper']) {
  test(`build preflight preserves existing artifacts for ${condition}`, t => {
    const f = fixture(t);
    mkdirSync(join(f.root, 'dist'));
    writeFileSync(join(f.root, 'dist/previous-artifact'), 'keep previous artifacts');
    if (condition === 'unavailable-git') {
      writeFileSync(join(f.root, 'bin/git'), '#!/bin/bash\nexit 17\n', { mode: 0o755 });
    } else {
      chmodSync(join(f.root, 'gradlew'), 0o644);
    }
    assert.notEqual(f.run().status, 0);
    assert.equal(readFileSync(join(f.root, 'dist/previous-artifact'), 'utf8'), 'keep previous artifacts');
    assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
  });
}

test('a prerelease extension can truthfully bundle its clean base-version server', t => {
  const f = fixture(t);
  const result = f.run('--version', 'v0.5.4-rc.1');
  assert.equal(result.status, 0, result.stdout + result.stderr);
  const receipt = JSON.parse(readFileSync(join(f.root, 'dist/release.json'), 'utf8')) as {
    version: string;
    server: { version: string };
  };
  assert.equal(receipt.version, '0.5.4-rc.1');
  assert.equal(receipt.server.version, '0.5.4');
  const vsix = join(f.root, 'dist/gvy-0.5.4-rc.1.vsix');
  const extension = JSON.parse(readZipEntry(vsix, 'extension/package.json').toString('utf8')) as { version: string };
  assert.equal(extension.version, '0.5.4-rc.1');
  assert.ok(readZipEntry(vsix, 'extension/server/gls.jar').equals(readFileSync(join(f.root, 'dist/gls-0.5.4-rc.1.jar'))));
});

test('checksum regeneration never hashes its own manifest or temporary output', t => {
  const f = fixture(t);
  const dist = join(f.root, 'dist');
  mkdirSync(dist);
  writeFileSync(join(dist, 'gls.jar'), 'server');
  writeFileSync(join(dist, '.checksums.abandoned'), 'incomplete old output');
  const run = () => f.command('bash', ['tools/release.sh', 'checksums']);
  assert.equal(run().status, 0);
  const first = readFileSync(join(dist, 'checksums.txt'), 'utf8');
  assert.equal(run().status, 0);
  assert.equal(readFileSync(join(dist, 'checksums.txt'), 'utf8'), first);
  const verification = spawnSync('shasum', ['-a', '256', '-c', 'checksums.txt'], { cwd: dist, encoding: 'utf8' });
  assert.equal(verification.status, 0, verification.stdout + verification.stderr);
  assert.match(first, /gls.jar/);
  assert.doesNotMatch(first, /checksums/);
});

test('a failed checksum command preserves the last manifest and its nonzero exit', t => {
  const f = fixture(t);
  const dist = join(f.root, 'dist');
  mkdirSync(dist);
  writeFileSync(join(dist, 'gls.jar'), 'server');
  writeFileSync(join(dist, 'checksums.txt'), 'previous verified manifest\n');
  writeFileSync(join(f.root, 'bin/shasum'), '#!/bin/bash\nprintf "partial output\\n"\nexit 7\n', { mode: 0o755 });
  const result = f.command('bash', ['tools/release.sh', 'checksums']);
  assert.equal(result.status, 7);
  assert.equal(readFileSync(join(dist, 'checksums.txt'), 'utf8'), 'previous verified manifest\n');
  assert.doesNotMatch(result.stdout, /Checksums generated/);
});

test('an absolute invocation from another directory preserves that directory artifacts', t => {
  const f = fixture(t);
  const caller = join(f.root, 'unrelated checkout');
  mkdirSync(join(caller, 'dist'), { recursive: true });
  writeFileSync(join(caller, 'dist/previous-artifact'), 'keep caller output');
  const result = spawnSync('bash', [join(f.root, 'tools/release.sh'), 'build', '--version', 'v0.5.4', '--dry-run'], {
    cwd: caller, encoding: 'utf8',
  });
  assert.equal(result.status, 0, result.stdout + result.stderr);
  assert.equal(readFileSync(join(caller, 'dist/previous-artifact'), 'utf8'), 'keep caller output');
  assert.equal(existsSync(join(f.root, 'dist')), false);
  assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
});

for (const input of ['', '../invalid']) {
  test(`make release-publish rejects ${input || 'an absent version'} before build tools run`, t => {
    const f = fixture(t);
    const result = f.command('make', ['release-publish', `RELEASE_VERSION=${input}`]);
    assert.notEqual(result.status, 0);
    assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
    assert.equal(existsSync(join(f.root, 'dist')), false);
    if (!input) assert.match(result.stdout + result.stderr, /RELEASE_VERSION/);
  });
}

test('make release-publish forwards an explicit tag without parsing human version output', t => {
  const f = fixture(t);
  const result = f.command('make', ['release-publish', 'RELEASE_VERSION=v0.5.4']);
  assert.equal(result.status, 0, result.stdout + result.stderr);
  const receipt = JSON.parse(readFileSync(join(f.root, 'dist/release.json'), 'utf8')) as { version: string };
  assert.equal(receipt.version, version);
  assert.equal(f.calls().some(call => call.args.includes('printVersion')), false);
});

// Exercise the real Makefile with a recording Java shim; the Gradle fixture stages a known fresh JAR.
function captureRunJava(f: ReleaseFixture): void {
  writeFileSync(join(f.root, 'bin/java'), `#!${process.execPath}
const fs = require('node:fs');
const args = process.argv.slice(2);
const fresh = fs.existsSync(args[1]) && fs.readFileSync(args[1]).equals(fs.readFileSync('fresh.jar'));
fs.appendFileSync('calls.jsonl', JSON.stringify({tool:'java',args,fresh})+'\\n');
`, { mode: 0o755 });
}

for (const [target, command] of [
  ['run-stdio', ['lsp', 'stdio']],
  ['run-socket', ['lsp', 'socket', '--port', '8080']],
] as const) {
  test(`make ${target} runs the current staged artifact with the correct mode`, t => {
    const f = fixture(t, { stale: true, staleStaged: true });
    captureRunJava(f);
    const result = f.command('make', [target, 'GRADLE_ARGS=--offline']);
    assert.equal(result.status, 0, result.stdout + result.stderr);
    assert.deepEqual(f.calls(), [
      { tool: 'gradle', args: [':gls:stageEditorServer', '--offline'] },
      { tool: 'java', args: ['-jar', 'gls/build/editor-server/gls.jar', ...command], fresh: true },
    ]);
  });

  test(`make ${target} fails clearly when the stage task produces no server`, t => {
    const f = fixture(t, { stale: true, staleStaged: true, mode: 'missing-server' });
    captureRunJava(f);
    const result = f.command('make', [target]);
    assert.notEqual(result.status, 0, result.stdout + result.stderr);
    assert.match(result.stderr, /staged server JAR.*gls\/build\/editor-server\/gls\.jar/i);
    assert.deepEqual(f.calls(), [{ tool: 'gradle', args: [':gls:stageEditorServer'] }]);
  });
}

test('make release-build previews and names the explicit version needed for a real build', t => {
  const f = fixture(t);
  const result = f.command('make', ['release-build']);
  assert.equal(result.status, 0, result.stdout + result.stderr);
  assert.match(result.stdout, /make release-publish RELEASE_VERSION=vX\.Y\.Z/);
  assert.equal(existsSync(join(f.root, 'dist')), false);
  assert.equal(existsSync(join(f.root, 'calls.jsonl')), false);
});

test('the first v0.1.0 candidate contains its exact base-stamped server and versioned extension', t => {
  const f = fixture(t, { serverVersion: '0.1.0' });
  const result = f.run('--version', 'v0.1.0-rc.1');
  assert.equal(result.status, 0, result.stdout + result.stderr);
  const receipt = JSON.parse(readFileSync(join(f.root, 'dist/release.json'), 'utf8')) as {
    version: string;
    commit: string;
    server: { version: string };
  };
  assert.equal(receipt.version, '0.1.0-rc.1');
  assert.equal(receipt.server.version, '0.1.0');
  assert.equal(receipt.commit, commit);
  const vsix = join(f.root, 'dist/gvy-0.1.0-rc.1.vsix');
  const extension = JSON.parse(readZipEntry(vsix, 'extension/package.json').toString('utf8')) as { version: string };
  assert.equal(extension.version, receipt.version);
  assert.ok(readZipEntry(vsix, 'extension/server/gls.jar').equals(readFileSync(join(f.root, 'dist/gls-0.1.0-rc.1.jar'))));
});

test('publication rejects missing, modified, or extra release artifacts', t => {
  const root = mkdtempSync(join(tmpdir(), 'gvy verify release-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const jar = join(root, 'gls-0.5.4.jar');
  const vsix = join(root, 'gvy-0.5.4.vsix');
  const receipt = join(root, 'release.json');
  const checksums = join(root, 'checksums.txt');
  writeFileSync(jar, server(version));
  writeFileSync(vsix, zip([
    ['extension/package.json', JSON.stringify({ version })],
    ['extension/server/gls.jar', readFileSync(jar)],
  ]));
  const command = (...extra: string[]) => spawnSync(process.execPath, [
    join(repository, 'tools/ci/release-artifacts.mts'), jar, vsix, version, commit, ...extra,
  ], { encoding: 'utf8' });
  assert.equal(command().status, 0);
  const generated = spawnSync('shasum', ['-a', '256', './gls-0.5.4.jar', './gvy-0.5.4.vsix', './release.json'], { cwd: root, encoding: 'utf8' });
  assert.equal(generated.status, 0);
  writeFileSync(checksums, generated.stdout);
  assert.equal(command('--verify').status, 0);
  for (const file of [jar, vsix, receipt, checksums]) {
    const original = readFileSync(file);
    rmSync(file);
    assert.notEqual(command('--verify').status, 0, `missing ${file}`);
    writeFileSync(file, Buffer.concat([original, Buffer.from('tampered')]));
    assert.notEqual(command('--verify').status, 0, `modified ${file}`);
    writeFileSync(file, original);
  }
  writeFileSync(join(root, 'unexpected.zip'), 'unverified');
  assert.notEqual(command('--verify').status, 0);
});
