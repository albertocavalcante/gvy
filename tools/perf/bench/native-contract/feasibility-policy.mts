// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { validatePrimaryResult } from './primary-result.mts';

export interface FeasibilityDecision {
  schemaVersion: 1;
  scope: 'native-feasibility-decision';
  policyId: 'b01-stock-secondary-rejected-v1';
  primary: 'passed-seven-controls';
  secondary: 'rejected-candidate';
  failureCode: 'NATIVE_PROBE_IDENTIFIER_BOUNDARY_FAILED_SECONDARY_VARIABLE';
  performance: 'not-measured';
}

const controls = ['valid-parse', 'exact-variable-identifier-boundary', 'malformed-error-location', 'complete-highlight-event-stream', 'regex-positive-negative', 'unknown-predicate-rejected', 'embedded-injection-explicitly-unsupported'];
const isRecord = (value: unknown): value is Record<string, unknown> => Boolean(value) && typeof value === 'object' && !Array.isArray(value);
const canonical = (value: unknown): string => JSON.stringify(value, (_, item: unknown) => isRecord(item) ? Object.fromEntries(Object.entries(item).sort(([a], [b]) => a.localeCompare(b))) : item);
const equal = (a: unknown, b: unknown): boolean => canonical(a) === canonical(b);
const digest = (value: unknown): value is string => typeof value === 'string' && /^[a-f0-9]{64}$/.test(value);

/** Trusted CI must run the producer and supply its real exit and separately observed binary hash. */
export function validateFeasibility(primary: unknown, secondary: unknown, observed: unknown, policy: unknown): FeasibilityDecision {
  const fail = (): never => { throw new Error('FEASIBILITY_POLICY_MISMATCH'); };
  if (!isRecord(policy) || policy.schemaVersion !== 1 || policy.policyId !== 'b01-stock-secondary-rejected-v1' || !isRecord(policy.identities)) fail();
  const checkedPolicy = policy as Record<string, unknown>;
  const identities = checkedPolicy.identities as Record<string, unknown>;
  for (const [engine, receipt] of [['primary', primary], ['secondary', secondary]] as const) {
    if (!isRecord(receipt) || receipt.schemaVersion !== 1 || receipt.engine !== engine || !digest(receipt.binarySha256)) fail();
    const expected = identities[engine];
    if (!isRecord(expected) || Object.keys(expected).sort().join(',') !== 'cargoLockSha256,fixtureDigests,grammar,manifestSha256,probeSourceDigests,queryDigests,runtime') fail();
    const checkedReceipt = receipt as Record<string, unknown>;
    for (const [key, value] of Object.entries(expected as Record<string, unknown>)) if (!equal(checkedReceipt[key], value)) fail();
  }
  const checkedPrimary = primary as Record<string, unknown>;
  const checkedSecondary = secondary as Record<string, unknown>;
  const primaryNative = checkedPrimary.native;
  const primaryRuntime = checkedPrimary.runtime as { version?: unknown }[];
  if (checkedPrimary.scope !== 'native-feasibility-only' || !isRecord(primaryNative) || primaryNative.schemaVersion !== 1 || primaryNative.scope !== 'native-feasibility-only' || primaryNative.engine !== 'primary' || primaryNative.runtimeVersion !== primaryRuntime[0]?.version || primaryNative.queries !== 'upstream-unchanged' || primaryNative.controlCount !== 7 || !equal(primaryNative.controls, controls)) fail();
  const nativeExpectations = isRecord(checkedPolicy.nativeExpectations) ? checkedPolicy.nativeExpectations : undefined;
  validatePrimaryResult(primaryNative, nativeExpectations?.fixtures, nativeExpectations?.primary, checkedPrimary.fixtureDigests);
  if (checkedSecondary.scope !== 'native-feasibility-attempt' || checkedSecondary.outcome !== 'rejected-candidate' || checkedSecondary.failureCode !== 'NATIVE_PROBE_IDENTIFIER_BOUNDARY_FAILED_SECONDARY_VARIABLE' || checkedSecondary.fixtureBytesVerified !== true || checkedSecondary.failedControl !== 'exact-variable-identifier-boundary' || !equal(checkedSecondary.completedControls, ['unknown-predicate-rejected', 'valid-parse']) || !equal(checkedSecondary.notRunAfterRejection, controls.filter(name => !['valid-parse', 'exact-variable-identifier-boundary', 'unknown-predicate-rejected'].includes(name)))) fail();
  if (!isRecord(observed) || observed.secondaryExitCode !== 1 || !digest(observed.secondaryBinarySha256) || observed.secondaryBinarySha256 !== checkedSecondary.binarySha256) fail();
  return { schemaVersion: 1, scope: 'native-feasibility-decision', policyId: 'b01-stock-secondary-rejected-v1', primary: 'passed-seven-controls', secondary: 'rejected-candidate', failureCode: 'NATIVE_PROBE_IDENTIFIER_BOUNDARY_FAILED_SECONDARY_VARIABLE', performance: 'not-measured' };
}
