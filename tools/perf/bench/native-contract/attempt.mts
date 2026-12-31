// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { classifyNativeFailure } from './diagnostics.mts';
import { verifyFixtureBytes } from './source-files.mts';

export interface NativeRejectionResult {
  failureCode: string;
  fixtureBytesVerified: true;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return Boolean(value) && typeof value === 'object' && !Array.isArray(value);
}

/** Only the closed observed rejection can become an identity-checked attempt. */
export function verifyNativeRejection(
  error: unknown,
  engine: string,
  runtime: string,
  fixtures: Record<string, Buffer>,
): NativeRejectionResult {
  const fail = (): never => { throw new Error('NATIVE_REJECTION_INVALID'); };
  if (!isRecord(error) && !(error instanceof Error)) fail();
  const candidate = error as { message?: unknown; nativeExitCode?: unknown; nativeOutput?: unknown };
  if (candidate.message !== 'NATIVE_PROBE_IDENTIFIER_BOUNDARY_FAILED_SECONDARY_VARIABLE' || candidate.nativeExitCode !== 1 || engine !== 'secondary' || typeof candidate.nativeOutput !== 'string' || candidate.nativeOutput.length > 16384) fail();
  let value: unknown;
  try { value = JSON.parse(candidate.nativeOutput as string); } catch { fail(); }
  if (!isRecord(value) || Object.keys(value).sort().join(',') !== 'code,engine,fixtureBytes,runtimeVersion,schemaVersion,scope' || value.schemaVersion !== 1 || value.scope !== 'native-probe-failure' || value.engine !== engine || value.runtimeVersion !== runtime || typeof value.code !== 'string' || classifyNativeFailure(`NATIVE_CONTRACT_FAILED:${value.code}\n`) !== candidate.message) fail();
  verifyFixtureBytes((value as Record<string, unknown>).fixtureBytes, fixtures);
  return { failureCode: candidate.message as string, fixtureBytesVerified: true };
}
