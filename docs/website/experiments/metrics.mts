// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { readdir, stat, writeFile } from 'node:fs/promises';
import { join } from 'node:path';

const [root, output, milliseconds] = process.argv.slice(2);
if (!root || !output) {
  throw new Error('Usage: node metrics.mts <root> <output> <milliseconds>');
}
let bytes = 0;
let jsBytes = 0;
let files = 0;
async function walk(dir: string): Promise<void> {
  for (const entry of await readdir(dir, { withFileTypes: true })) {
    const entryPath = join(dir, entry.name);
    if (entry.isDirectory()) await walk(entryPath);
    else {
      const size = (await stat(entryPath)).size;
      bytes += size;
      files++;
      if (entryPath.endsWith('.js')) jsBytes += size;
    }
  }
}
await walk(root);
await writeFile(
  output,
  JSON.stringify({ buildAndIndexMilliseconds: Number(milliseconds), files, bytes, jsBytes }, null, 2) + '\n',
);
