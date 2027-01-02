// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { mkdir, open, rename, stat } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  artifactIdentity,
  captureInput,
  directory,
  diskGuard,
  errorMessage,
  isNodeError,
  isOracleProfile,
  parseLock,
  verifyArtifact,
  withHome,
} from './oracle.mts';

export type DownloadFn = (url: string, options: { signal: AbortSignal }) => Promise<Response>;
export type DiskGuardFn = (path: string) => Promise<void>;

const DISK_GUARD_INTERVAL_BYTES = 4 * 1024 * 1024;

export async function fetchArtifact(
  artifact: unknown,
  cache: string,
  download: DownloadFn = fetch,
  guard: DiskGuardFn = diskGuard,
): Promise<void> {
  const { file, url, sha256 } = artifactIdentity(artifact);
  const destination = join(cache, file);
  try {
    await stat(destination);
    await verifyArtifact(destination, sha256);
    return;
  } catch (error: unknown) {
    if (!isNodeError(error) || error.code !== 'ENOENT') throw error;
  }
  await guard(cache);
  await withHome(cache, async (temporary, signal) => {
    const partial = join(temporary, 'artifact');
    const response = await download(url, {
      signal: AbortSignal.any([signal, AbortSignal.timeout(180000)]),
    });
    if (!response.ok || !response.body) throw Error('download unavailable: ' + url);
    const output = await open(partial, 'wx', 0o600);
    try {
      let size = 0;
      let checkedBeforeWrite = false;
      let bytesSinceGuard = 0;
      for await (const chunk of response.body) {
        signal.throwIfAborted();
        size += chunk.length;
        if (size > 256 * 1024 * 1024) throw Error('artifact exceeds 256 MiB');
        if (!checkedBeforeWrite || bytesSinceGuard >= DISK_GUARD_INTERVAL_BYTES) {
          await guard(cache);
          checkedBeforeWrite = true;
          bytesSinceGuard = 0;
        }
        await output.writeFile(chunk);
        bytesSinceGuard += chunk.length;
      }
    } finally { await output.close(); }
    await verifyArtifact(partial, sha256);
    signal.throwIfAborted();
    await rename(partial, destination);
  });
}
if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    const [profile, target] = process.argv.slice(2);
    if (!profile || !isOracleProfile(profile) || !target) throw Error('usage: node fetch.mts current|legacy CACHE');
    const cache = resolve(target);
    await mkdir(cache, { recursive: true, mode: 0o700 });
    const lock = parseLock((await captureInput(join(directory, 'locks', profile + '.json'))).bytes, profile);
    for (const artifact of [lock.core, ...lock.plugins]) await fetchArtifact(artifact, cache);
    console.log(JSON.stringify({ profile, artifacts: lock.plugins.length + 1, verified: true }));
  } catch (error: unknown) { console.error(errorMessage(error)); process.exitCode = 1; }
}
