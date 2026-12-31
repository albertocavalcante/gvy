// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { fileURLToPath } from 'node:url';
import { validateCorpus } from './validate.mts';

if (process.argv.length > 3) {
  console.error('CORPUS_INVALID_ARGUMENTS');
  process.exitCode = 2;
} else {
  try {
    const report = await validateCorpus(process.argv[2] ?? fileURLToPath(new URL('.', import.meta.url)));
    console.log(JSON.stringify(report));
  } catch (error: unknown) {
    console.error(error instanceof Error ? error.message : String(error));
    process.exitCode = 1;
  }
}
