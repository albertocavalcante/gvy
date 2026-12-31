// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { createHash } from 'node:crypto';

export type GradleMemoryProfileName = 'main' | 'nightly';

export interface GradleMemoryObservationProfile {
  readonly profile: GradleMemoryProfileName;
  readonly intervalMs: number;
  readonly maxDurationMs: number;
  readonly maxSamples: number;
  readonly maxReportBytes: number;
}

export interface GradleMemoryIdentityContext {
  headSha?: string;
  testedSha?: string;
  runId?: string;
  runAttempt?: number;
  invocationId?: string;
}

export interface GradleMemoryIdentity {
  headSha: string;
  testedSha: string;
  runId: string;
  runAttempt: number;
  producer: string;
  invocationId: string;
}

export interface GradleMemoryPlanInput {
  context?: GradleMemoryIdentityContext | null;
  producer?: string;
  job?: string;
  jvmArgs: string;
  privateDirectory?: string;
}

export interface GradleMemoryPlan {
  identity: GradleMemoryIdentity;
  ownerArgument: string;
  jvmArgs: string;
}

const profiles: Readonly<Record<GradleMemoryProfileName, GradleMemoryObservationProfile>> = Object.freeze({
  main: Object.freeze({ profile: 'main', intervalMs: 5000, maxDurationMs: 1800000, maxSamples: 360, maxReportBytes: 256 * 1024 }),
  nightly: Object.freeze({ profile: 'nightly', intervalMs: 10000, maxDurationMs: 3600000, maxSamples: 360, maxReportBytes: 256 * 1024 }),
});

export function gradleMemoryObservationProfile(profile: string = 'main'): GradleMemoryObservationProfile {
  if (profile !== 'main' && profile !== 'nightly') throw new Error('Invalid memory observation profile');
  return profiles[profile];
}

export function effectiveGradleJvmArgs(args: readonly string[], properties: string): string {
  const supplied = args.filter(value => value.startsWith('-Dorg.gradle.jvmargs=')).at(-1);
  const configured = [...properties.matchAll(/^\s*org\.gradle\.jvmargs\s*=(.*)$/gm)].at(-1)?.[1];
  const value = supplied === undefined ? configured?.trim() : supplied.slice('-Dorg.gradle.jvmargs='.length);
  if (!value || value.length > 32768 || /[\x00-\x1f\x7f]/.test(value) || value.endsWith('\\')) {
    throw new Error('Memory observation requires explicit single-line Gradle JVM arguments');
  }
  if (/-XX:[+-]?ErrorFile/.test(value)) throw new Error('Memory observation requires its private ErrorFile ownership option');
  return value;
}

export function gradleMemoryPlan({ context, producer, job, jvmArgs, privateDirectory }: GradleMemoryPlanInput): GradleMemoryPlan {
  if (typeof privateDirectory !== 'string' || !/^\/[A-Za-z0-9._/-]{1,4095}$/.test(privateDirectory)) {
    throw new Error('Memory observation requires an absolute private directory with simple path characters');
  }
  if (typeof job !== 'string' || !/^[A-Za-z_][A-Za-z0-9_-]{0,99}$/.test(job)) {
    throw new Error('Memory observation requires a valid GitHub job identity');
  }
  if (typeof producer !== 'string' || !/^[a-z0-9][a-z0-9-]{0,79}$/.test(producer)) {
    throw new Error('Memory observation requires a valid producer');
  }
  const headSha = context?.headSha;
  const testedSha = context?.testedSha;
  const runId = context?.runId;
  const runAttempt = context?.runAttempt;
  const invocationId = context?.invocationId;
  if (typeof headSha !== 'string' || !/^[a-f0-9]{40}$/.test(headSha) ||
      typeof testedSha !== 'string' || !/^[a-f0-9]{40}$/.test(testedSha) ||
      typeof runId !== 'string' || !/^[A-Za-z0-9_.:-]{1,200}$/.test(runId) ||
      typeof runAttempt !== 'number' || !Number.isSafeInteger(runAttempt) || runAttempt < 1 ||
      typeof invocationId !== 'string' || !/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(invocationId)) {
    throw new Error('Memory observation requires complete invocation identity');
  }
  const identity: GradleMemoryIdentity = { headSha, testedSha, runId, runAttempt, producer, invocationId };
  // Keep one daemon reusable across this job's producers, while distinguishing
  // other runs, attempts, checkouts and jobs. No private arguments enter identity.
  const ownerMarker = createHash('sha256').update(JSON.stringify([
    headSha, testedSha, runId, runAttempt, job,
  ])).digest('hex');
  // Custom -D properties are mutable and filtered from Gradle daemon arguments.
  // ErrorFile survives the pinned launcher's immutable extra-argument path. It
  // changes crash-file routing only; the file is outside every artifact root.
  const ownerArgument = '-XX:ErrorFile=' + privateDirectory + '/gvy-memory-' + ownerMarker + '-hs_err_pid%p.log';
  return { identity, ownerArgument, jvmArgs: jvmArgs + ' ' + ownerArgument };
}
