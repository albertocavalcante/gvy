// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

// Keep tagged JAR and VSIX releases paired. Published v0.5.4 remains affected by
// TODO(#1751): replace the mismatched stable release and coordinate distribution pins.
//   See: https://github.com/albertocavalcante/gvy/issues/1751
import { createHash } from 'node:crypto';
import { lstatSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { basename, dirname, join } from 'node:path';
import { readJarProvenance } from '../../editors/code/tools/jar-provenance.js';
import { isReleaseVersion } from './release-version.mts';

const require = createRequire(import.meta.url);
const { readZipEntry } = require('../../editors/code/tools/zip.js') as {
  readZipEntry: (zipPath: string, name: string) => Buffer;
};

const [jar, vsix, version, commit, ...extra] = process.argv.slice(2);
const verify = extra.length === 1 && extra[0] === '--verify';
if (!jar || !vsix || !isReleaseVersion(version) ||
    !/^[a-f0-9]{40}$/.test(commit ?? '') || (extra.length && !verify)) {
  throw new Error('Usage: release-artifacts.mts <jar> <vsix> <release-version> <source-commit> [--verify]');
}

const directory = dirname(jar);
const receipt = join(directory, 'release.json');
const checksums = join(directory, 'checksums.txt');
if (verify) {
  const expected = [`gls-${version}.jar`, `gvy-${version}.vsix`, 'release.json', 'checksums.txt'].sort();
  if (basename(jar) !== `gls-${version}.jar` || basename(vsix) !== `gvy-${version}.vsix` ||
      dirname(vsix) !== directory || JSON.stringify(readdirSync(directory).sort()) !== JSON.stringify(expected) ||
      expected.some(name => !lstatSync(join(directory, name)).isFile())) {
    throw new Error('Release must contain exactly its expected regular artifacts');
  }
}

const server = readJarProvenance(jar);
if (server?.gitSha !== commit || server.dirty !== false) {
  throw new Error('Release server must come from the expected clean source commit');
}
// Gradle's release provenance uses the source base version for RC tags too.
// Retain that actual server version in the receipt instead of rewriting it.
if (server.version !== version && server.version !== version.split('-')[0]) {
  throw new Error('Release server version does not match the requested base version');
}
const jarBytes = readFileSync(jar);
if (!readZipEntry(vsix, 'extension/server/gls.jar').equals(jarBytes)) {
  throw new Error('Release VSIX bundles a different server from the standalone JAR');
}
const extension = JSON.parse(readZipEntry(vsix, 'extension/package.json').toString('utf8')) as { version?: string };
if (extension.version !== version) throw new Error('Release extension version does not match the requested version');

const digest = (bytes: Buffer): string => createHash('sha256').update(bytes).digest('hex');
const sha256: Record<string, string> = { [basename(jar)]: digest(jarBytes), [basename(vsix)]: digest(readFileSync(vsix)) };
const receiptText = `${JSON.stringify({ version, commit, server, sha256 }, null, 2)}\n`;
if (verify) {
  const receiptBytes = readFileSync(receipt);
  if (!receiptBytes.equals(Buffer.from(receiptText))) throw new Error('Release receipt does not match verified artifacts');
  const manifest = { ...sha256, 'release.json': digest(receiptBytes) };
  const expectedLines = Object.entries(manifest).map(([name, hash]) => `${hash}  ./${name}`).sort();
  const actualLines = readFileSync(checksums, 'utf8').split('\n');
  if (actualLines.pop() !== '' || JSON.stringify(actualLines.sort()) !== JSON.stringify(expectedLines)) {
    throw new Error('Release checksum manifest does not match verified artifacts');
  }
} else {
  writeFileSync(receipt, receiptText);
}
console.log(`Verified release pair ${version} at ${commit}`);
