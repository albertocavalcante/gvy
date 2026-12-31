// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

export interface FailedRequestRecord {
  errorText: string | undefined;
  purpose: string;
  sequence: number;
  url: string;
  resourceType: string;
}

export type CancellationDisposition =
  | "chromium"
  | "other"
  | "prefetch"
  | "recovered"
  | "unrecovered";

export function requestKey(url: string, resourceType: string): string {
  return JSON.stringify([url, resourceType]);
}

export function cancellationDisposition(
  request: FailedRequestRecord,
  finished: ReadonlyMap<string, number>,
): CancellationDisposition {
  if (request.errorText?.includes("ERR_ABORTED")) return "chromium";
  if (request.errorText !== "NS_BINDING_ABORTED") return "other";
  if (/\bprefetch\b/i.test(request.purpose)) return "prefetch";
  const sequence =
    finished.get(requestKey(request.url, request.resourceType)) ?? 0;
  return sequence > request.sequence ? "recovered" : "unrecovered";
}
