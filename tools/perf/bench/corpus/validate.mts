// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { createHash } from 'node:crypto';
import { constants } from 'node:fs';
import fs from 'node:fs/promises';
import type { FileHandle } from 'node:fs/promises';
import { join } from 'node:path';

const MAX_BYTES = 1024 * 1024;
const FAMILIES = ['class', 'script', 'gradle', 'jenkins', 'spock'] as const;
const CATEGORIES = ['keyword', 'comment', 'string', 'number', 'operator', 'punctuation'] as const;
const PROFILE = 'conversion-only-empty-external-classpath';

export type CorpusFamily = (typeof FAMILIES)[number];

export interface CorpusLicenseFile {
  path: string;
  upstreamPath: string;
  gitBlobSha1: string;
  sha256: string;
  byteLength: number;
  lineCount?: number;
}

export interface CorpusFixture extends CorpusLicenseFile {
  id: string;
  family: CorpusFamily;
  originKind:
    | 'library-source'
    | 'tool-script'
    | 'hosted-service-script'
    | 'build-script'
    | 'pipeline-example'
    | 'ci-pipeline'
    | 'test-spec';
  sourceId: string;
  lineCount: number;
  languageMode: 'groovy-4';
  compilerProfile: typeof PROFILE;
  required: true;
}

export interface CorpusSource {
  id: string;
  repository: string;
  revision: string;
  license: {
    spdx: string;
    files: CorpusLicenseFile[];
  };
}

export interface CorpusManifest {
  schemaVersion: 1;
  id: 'gvy-groovy-corpus-v1';
  spanContract: {
    encoding: 'utf-8';
    range: 'half-open';
    categories: readonly string[];
  };
  compilerProfiles: Array<{
    id: typeof PROFILE;
    phase: 'CONVERSION';
    externalClasspath: string[];
    semanticAvailability: 'not-declared';
    executeSource: false;
  }>;
  sources: CorpusSource[];
  fixtures: CorpusFixture[];
}

export interface ClasspathProfile {
  id: string;
  phase: string;
  externalClasspath: string[];
}

export interface CorpusReport {
  schemaVersion: 1;
  corpusId: string;
  manifestSha256: string;
  fixtures: number;
  bytes: number;
  projects: number;
  families: Record<CorpusFamily, { files: number; origins: number }>;
  compatibility: 'not-executed';
}

const REQUIRED_FIXTURES = new Map<string, string>([
  ['groovy-cli-exception', 'groovy4'],
  ['spock-blocking-variables', 'spock'],
  ['groovy-grape-ivy', 'groovy4'],
  ['groovy-benchmark-driver', 'groovy4'],
  ['ofbiz-filter-receipts', 'ofbiz'],
  ['spock-gradle-build', 'spock'],
  ['geb-gradle-bootstrap', 'geb'],
  ['pipeline-parallel-list', 'pipeline-examples'],
  ['jenkins-docker-pipeline', 'jenkins-docker'],
  ['spock-feature-methods', 'spock'],
  ['geb-browser-spec', 'geb'],
]);
const REQUIRED_SOURCES = new Map<string, { repository: string; spdx: string; files: readonly string[] }>([
  ['groovy4', { repository: 'apache/groovy', spdx: 'Apache-2.0', files: ['LICENSE', 'NOTICE'] }],
  ['spock', { repository: 'spockframework/spock', spdx: 'Apache-2.0', files: ['LICENSE', 'NOTICE'] }],
  ['geb', { repository: 'geb/geb', spdx: 'Apache-2.0', files: ['LICENSE', 'NOTICE'] }],
  ['ofbiz', { repository: 'apache/ofbiz-framework', spdx: 'Apache-2.0', files: ['LICENSE', 'NOTICE'] }],
  ['pipeline-examples', { repository: 'jenkinsci/pipeline-examples', spdx: 'MIT', files: ['LICENSE.txt'] }],
  ['jenkins-docker', { repository: 'jenkinsci/docker', spdx: 'MIT', files: ['LICENSE.txt'] }],
]);

class CorpusError extends Error {}
function fail(code: string): never { throw new CorpusError(code); }
function invalid(): never { fail('CORPUS_INVALID_MANIFEST'); }
const hash = (bytes: Buffer, algorithm = 'sha256'): string => createHash(algorithm).update(bytes).digest('hex');
const blobHash = (bytes: Buffer): string => createHash('sha1').update(`blob ${bytes.length}\0`).update(bytes).digest('hex');
const equal = (left: unknown, right: unknown): boolean => JSON.stringify(left) === JSON.stringify(right);

function object(value: unknown, keys: readonly string[]): asserts value is Record<string, unknown> {
  if (!value || typeof value !== 'object' || Array.isArray(value)
    || Object.getPrototypeOf(value) !== Object.prototype
    || !equal(Object.keys(value).sort(), [...keys].sort())) invalid();
}

function identifier(value: unknown): asserts value is string {
  if (typeof value !== 'string' || !/^[a-z][a-z0-9-]{0,63}$/.test(value)) invalid();
}

function relativePath(value: unknown, prefix = ''): asserts value is string {
  if (typeof value !== 'string' || value.length > 256 || !value.startsWith(prefix)
    || !/^[a-zA-Z0-9._/-]+$/.test(value)
    || value.split('/').some(part => !part || part === '.' || part === '..')) invalid();
}

function digest(value: unknown, length: number): asserts value is string {
  if (typeof value !== 'string' || !new RegExp(`^[a-f0-9]{${length}}$`).test(value)) invalid();
}

function fileRecord(value: unknown, prefix: string, source = false): asserts value is Record<string, unknown> {
  object(value, source
    ? ['id', 'family', 'originKind', 'sourceId', 'path', 'upstreamPath', 'gitBlobSha1', 'sha256',
      'byteLength', 'lineCount', 'languageMode', 'compilerProfile', 'required']
    : ['path', 'upstreamPath', 'gitBlobSha1', 'sha256', 'byteLength']);
  relativePath(value.path, prefix);
  relativePath(value.upstreamPath);
  digest(value.gitBlobSha1, 40);
  digest(value.sha256, 64);
  if (typeof value.byteLength !== 'number' || !Number.isSafeInteger(value.byteLength) || value.byteLength <= 0 || value.byteLength > MAX_BYTES) invalid();
}

export function validateManifest(manifest: unknown): asserts manifest is CorpusManifest {
  object(manifest, ['schemaVersion', 'id', 'spanContract', 'compilerProfiles', 'sources', 'fixtures']);
  if (manifest.schemaVersion !== 1 || manifest.id !== 'gvy-groovy-corpus-v1') invalid();
  object(manifest.spanContract, ['encoding', 'range', 'categories']);
  if (manifest.spanContract.encoding !== 'utf-8' || manifest.spanContract.range !== 'half-open'
    || !equal(manifest.spanContract.categories, CATEGORIES)) invalid();
  if (!Array.isArray(manifest.compilerProfiles) || manifest.compilerProfiles.length !== 1) invalid();
  const profile = manifest.compilerProfiles[0];
  object(profile, ['id', 'phase', 'externalClasspath', 'semanticAvailability', 'executeSource']);
  if (profile.id !== PROFILE || profile.phase !== 'CONVERSION' || !equal(profile.externalClasspath, [])
    || profile.semanticAvailability !== 'not-declared' || profile.executeSource !== false) invalid();
  if (!Array.isArray(manifest.sources) || manifest.sources.length !== REQUIRED_SOURCES.size
    || !Array.isArray(manifest.fixtures) || manifest.fixtures.length !== REQUIRED_FIXTURES.size) invalid();
  for (const fixture of manifest.fixtures) {
    if (!fixture || typeof fixture !== 'object' || Array.isArray(fixture)) invalid();
    identifier((fixture as Record<string, unknown>).id);
  }
  const sources = new Map<string, { repository: string }>();
  const paths = new Set<string>();
  for (const source of manifest.sources) {
    object(source, ['id', 'repository', 'revision', 'license']);
    identifier(source.id);
    const requiredSource = REQUIRED_SOURCES.get(source.id);
    if (!requiredSource || source.repository !== requiredSource.repository) invalid();
    if (sources.has(source.id) || typeof source.repository !== 'string' || source.repository.length > 128
      || !/^[a-zA-Z0-9_.-]+\/[a-zA-Z0-9_.-]+$/.test(source.repository)) invalid();
    digest(source.revision, 40);
    object(source.license, ['spdx', 'files']);
    if (source.license.spdx !== requiredSource.spdx || !Array.isArray(source.license.files)
      || source.license.files.length < 1 || source.license.files.length > 3) invalid();
    const upstreamPaths: string[] = [];
    for (const license of source.license.files) {
      fileRecord(license, `licenses/${source.id}/`);
      const licensePath = license.path as string;
      if (paths.has(licensePath)) invalid();
      paths.add(licensePath);
      upstreamPaths.push(license.upstreamPath as string);
    }
    if (!equal(upstreamPaths.sort(), [...requiredSource.files].sort())) invalid();
    sources.set(source.id, { repository: source.repository });
  }
  if (!equal(manifest.fixtures.map(fixture => (fixture as Record<string, unknown>).id).sort(), [...REQUIRED_FIXTURES.keys()].sort())) invalid();
  const origins = new Map<CorpusFamily, Set<string>>(FAMILIES.map(family => [family, new Set<string>()]));
  for (const fixture of manifest.fixtures) {
    const fixtureId = (fixture as Record<string, unknown>).id as string;
    fileRecord(fixture, `fixtures/upstream/${fixtureId}/`, true);
    identifier(fixture.id);
    identifier(fixture.sourceId);
    const family = fixture.family as CorpusFamily;
    const sourceEntry = sources.get(fixture.sourceId);
    if (!FAMILIES.includes(family) || !sourceEntry || paths.has(fixture.path as string)
      || fixture.sourceId !== REQUIRED_FIXTURES.get(fixture.id)
      || typeof fixture.originKind !== 'string'
      || !['library-source', 'tool-script', 'hosted-service-script', 'build-script', 'pipeline-example',
        'ci-pipeline', 'test-spec'].includes(fixture.originKind)
      || typeof fixture.lineCount !== 'number' || !Number.isSafeInteger(fixture.lineCount) || fixture.lineCount < 1
      || fixture.languageMode !== 'groovy-4' || fixture.compilerProfile !== PROFILE || fixture.required !== true) invalid();
    paths.add(fixture.path as string);
    origins.get(family)!.add(sourceEntry.repository);
  }
  if ([...origins.values()].some(repositories => repositories.size < 2)) invalid();
}

/** Validates declarations only; this does not observe a compiler's real classpath or phase. */
export function validateClasspathProfile(manifest: unknown, observed: ClasspathProfile): void {
  validateManifest(manifest);
  try {
    object(observed, ['id', 'phase', 'externalClasspath']);
  } catch {
    fail('CORPUS_PROFILE_MISMATCH');
  }
  if (observed.id !== PROFILE || observed.phase !== 'CONVERSION' || !equal(observed.externalClasspath, [])) {
    fail('CORPUS_PROFILE_MISMATCH');
  }
}

async function readRegular(root: string, relative: string): Promise<Buffer> {
  let handle: FileHandle | undefined;
  try {
    const parts = relative.split('/');
    let path = root;
    for (let index = 0; index < parts.length; index += 1) {
      path = join(path, parts[index]);
      const info = await fs.lstat(path);
      if (info.isSymbolicLink()) fail('CORPUS_SYMLINK');
      if (index < parts.length - 1 && !info.isDirectory()) fail('CORPUS_NOT_REGULAR');
      if (index === parts.length - 1 && !info.isFile()) fail('CORPUS_NOT_REGULAR');
    }
    handle = await fs.open(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    const info = await handle.stat();
    if (!info.isFile()) fail('CORPUS_NOT_REGULAR');
    if (info.size > MAX_BYTES) fail('CORPUS_SIZE_LIMIT');
    const buffer = Buffer.alloc(MAX_BYTES + 1);
    let length = 0;
    while (length < buffer.length) {
      const { bytesRead } = await handle.read(buffer, length, buffer.length - length, null);
      if (!bytesRead) break;
      length += bytesRead;
    }
    if (length > MAX_BYTES) fail('CORPUS_SIZE_LIMIT');
    return buffer.subarray(0, length);
  } catch (error: unknown) {
    if (error instanceof CorpusError) throw error;
    const code = error && typeof error === 'object' && 'code' in error ? (error as { code?: unknown }).code : undefined;
    return fail(code === 'ENOENT' ? 'CORPUS_MISSING_FILE' : 'CORPUS_READ_FAILED');
  } finally {
    if (handle) await handle.close().catch(() => fail('CORPUS_READ_FAILED'));
  }
}

function utf8(bytes: Buffer): string {
  try {
    return new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes);
  } catch {
    fail('CORPUS_INVALID_UTF8');
  }
}

async function verifyFile(root: string, file: CorpusLicenseFile): Promise<void> {
  const bytes = await readRegular(root, file.path);
  if (bytes.length !== file.byteLength) fail('CORPUS_SIZE_MISMATCH');
  if (hash(bytes) !== file.sha256 || blobHash(bytes) !== file.gitBlobSha1) fail('CORPUS_HASH_MISMATCH');
  const text = utf8(bytes);
  if (file.lineCount !== undefined) {
    const lines = text.split('\n').length - (text.endsWith('\n') ? 1 : 0);
    if (lines !== file.lineCount) fail('CORPUS_LINE_COUNT_MISMATCH');
  }
}

/** Offline integrity check of a trusted corpus root; no source is evaluated or fetched. */
export async function validateCorpus(directory: string): Promise<CorpusReport> {
  const manifestBytes = await readRegular(directory, 'manifest.json');
  let manifest: unknown;
  try {
    manifest = JSON.parse(utf8(manifestBytes));
  } catch (error: unknown) {
    if (error instanceof CorpusError) throw error;
    invalid();
  }
  validateManifest(manifest);
  for (const source of manifest.sources) {
    for (const license of source.license.files) await verifyFile(directory, license);
  }
  for (const fixture of manifest.fixtures) await verifyFile(directory, fixture);
  const sourceById = new Map(manifest.sources.map(source => [source.id, source]));
  const families = Object.fromEntries(FAMILIES.map(family => {
    const fixtures = manifest.fixtures.filter(fixture => fixture.family === family);
    return [family, { files: fixtures.length,
      origins: new Set(fixtures.map(fixture => sourceById.get(fixture.sourceId)!.repository)).size }];
  })) as Record<CorpusFamily, { files: number; origins: number }>;
  return {
    schemaVersion: 1, corpusId: manifest.id, manifestSha256: hash(manifestBytes),
    fixtures: manifest.fixtures.length, bytes: manifest.fixtures.reduce((sum, fixture) => sum + fixture.byteLength, 0),
    projects: new Set(manifest.fixtures.map(fixture => sourceById.get(fixture.sourceId)!.repository)).size, families,
    compatibility: 'not-executed',
  };
}
