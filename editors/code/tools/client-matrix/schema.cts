// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

export const capabilities = [
  "hover",
  "definition",
  "references",
  "diagnostics",
  "formatting",
  "rename",
] as const;
export type Capability = (typeof capabilities)[number];
export type Status = "pass" | "fail" | "blocked";
export type Position = { line: number; character: number };
export type Project = {
  id: string;
  file: string;
  position: Position;
  symbol: string;
  newName: string;
  declaration: Position;
  occurrences: Position[];
  formatMustChange: boolean;
};
export type Plan = {
  project: Project;
  workspace: string;
  extensionRoot: string;
  jarSha256: string;
};
export type Metadata = {
  vscode: string;
  extension: string;
  jarSha256: string;
  sourceSha256: string;
};
export type Row = {
  project: string;
  capability: Capability;
  status: Status;
  detail: unknown;
  elapsedMs?: number;
};
export type Receipt = { metadata?: Metadata; error?: string; rows: Row[] };
export type ProjectResult = Receipt & {
  project: string;
  launchTail?: string;
  formattingTrace?: string[];
  lifecycle?: {
    exitCode: number | null;
    signalCode: NodeJS.Signals | null;
    groupExited: boolean;
    forcedCleanup: NodeJS.Signals[];
    startupTrace: string[];
    started: boolean;
    shutdownTrace: string[];
    graceful: boolean;
  };
};

function object(value: unknown): Record<string, unknown> {
  assert.ok(
    typeof value === "object" && value !== null && !Array.isArray(value),
  );
  return value as Record<string, unknown>;
}
function string(value: unknown): string {
  assert.ok(typeof value === "string");
  return value;
}
function array(value: unknown): unknown[] {
  assert.ok(Array.isArray(value));
  return value;
}
function nonnegative(value: unknown): number {
  assert.ok(typeof value === "number" && Number.isInteger(value) && value >= 0);
  return value;
}
function position(value: unknown): Position {
  const item = object(value);
  return {
    line: nonnegative(item.line),
    character: nonnegative(item.character),
  };
}
function project(value: unknown): Project {
  const item = object(value);
  assert.ok(typeof item.formatMustChange === "boolean");
  return {
    id: string(item.id),
    file: string(item.file),
    position: position(item.position),
    symbol: string(item.symbol),
    newName: string(item.newName),
    declaration: position(item.declaration),
    occurrences: array(item.occurrences).map(position),
    formatMustChange: item.formatMustChange,
  };
}
export function readScenarios(file: string): Project[] {
  const value = object(JSON.parse(readFileSync(file, "utf8")));
  assert.equal(value.version, 1);
  return array(value.projects).map(project);
}
export function readPlan(file: string): Plan {
  const value = object(JSON.parse(readFileSync(file, "utf8")));
  return {
    project: project(value.project),
    workspace: string(value.workspace),
    extensionRoot: string(value.extensionRoot),
    jarSha256: string(value.jarSha256),
  };
}
export function readReceipt(file: string): Receipt {
  const value = object(JSON.parse(readFileSync(file, "utf8")));
  const metadata =
    value.metadata === undefined ? undefined : object(value.metadata);
  const rows = array(value.rows).map((entry): Row => {
    const item = object(entry);
    const capability = capabilities.find(
      (candidate) => candidate === item.capability,
    );
    assert.ok(capability);
    const status = item.status;
    assert.ok(status === "pass" || status === "fail" || status === "blocked");
    return {
      project: string(item.project),
      capability,
      status,
      detail: item.detail,
      elapsedMs:
        item.elapsedMs === undefined ? undefined : nonnegative(item.elapsedMs),
    };
  });
  return {
    metadata: metadata && {
      vscode: string(metadata.vscode),
      extension: string(metadata.extension),
      jarSha256: string(metadata.jarSha256),
      sourceSha256: string(metadata.sourceSha256),
    },
    error: value.error === undefined ? undefined : string(value.error),
    rows,
  };
}
