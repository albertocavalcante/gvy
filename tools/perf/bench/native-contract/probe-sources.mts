// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { fileURLToPath } from 'node:url';

export type NativeEngine = 'primary' | 'secondary';

/** Fixed trusted read targets, never paths obtained from a receipt or dependency metadata. */
export function probeSourceFiles(engine: unknown): Record<string, string> {
  if (engine !== 'primary' && engine !== 'secondary') throw new Error('ENGINE_INVALID');
  const local = ['contract.rs', 'run.mts', 'command.mts', 'diagnostics.mts', 'source-files.mts', 'attempt.mts', 'feasibility-policy.mts', 'feasibility.mts', 'primary-result.mts', 'probe-sources.mts', 'source-lock.json', `${engine}/src/main.rs`];
  return {
    ...Object.fromEntries(local.map(name => [name, fileURLToPath(new URL(name, import.meta.url))])),
    'tools/ci/check-rust-diagnostics.mts': fileURLToPath(new URL('../../../ci/check-rust-diagnostics.mts', import.meta.url)),
    'tools/ci/read-evidence.mts': fileURLToPath(new URL('../../../ci/read-evidence.mts', import.meta.url)),
    'tools/ci/windows-evidence.mts': fileURLToPath(new URL('../../../ci/windows-evidence.mts', import.meta.url)),
    // Platform-limited source identity; this does not bind an environment-selected executable.
    'tools/ci/windows-evidence-reader.c': fileURLToPath(new URL('../../../ci/windows-evidence-reader.c', import.meta.url)),
  };
}
