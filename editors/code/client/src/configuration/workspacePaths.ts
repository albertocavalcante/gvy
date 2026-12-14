// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as path from "path";

/**
 * Resolves a path-valued setting. Absolute values pass through; relative
 * values are resolved against `workspaceRoot` because the server no longer
 * runs in the workspace. Without a workspace root a relative value is
 * ignored (undefined) and `warn` is told why.
 */
export function resolveSettingPath(
  value: string | undefined,
  workspaceRoot: string | undefined,
  options: {
    platform?: NodeJS.Platform;
    settingName?: string;
    warn?: (message: string) => void;
  } = {},
): string | undefined {
  if (value === undefined || value.trim() === "") return undefined;
  // A file: URI is not a relative path.
  if (/^file:/i.test(value)) return value;
  const flavor = options.platform === "win32" ? path.win32 : path.posix;
  const isAbsolute =
    options.platform === undefined
      ? path.isAbsolute(value)
      : flavor.isAbsolute(value);
  if (isAbsolute) return value;
  const warn = options.warn ?? ((m: string) => console.warn(m));
  if (!workspaceRoot) {
    warn(
      `Ignoring relative path '${value}'${options.settingName ? ` in ${options.settingName}` : ""}: no workspace folder to resolve it against.`,
    );
    return undefined;
  }
  return (options.platform === undefined ? path : flavor).resolve(
    workspaceRoot,
    value,
  );
}

/**
 * Resolves each entry like {@link resolveSettingPath}; an entry that cannot
 * be resolved is kept unchanged (the consumer reports it) with a warning.
 */
export function resolvePathList(
  values: string[],
  workspaceRoot: string | undefined,
  settingName: string,
  platform?: NodeJS.Platform,
): string[] {
  if (!Array.isArray(values)) return values;
  return values.map((value) =>
    typeof value === "string"
      ? (resolveSettingPath(value, workspaceRoot, { settingName, platform }) ??
        value)
      : value,
  );
}

/**
 * Like {@link resolvePathList} for glob patterns: Java glob syntax treats a
 * backslash as an escape, so a relative pattern is joined to the workspace
 * folder with `/` on every platform.
 */
export function resolveGlobList(
  patterns: string[],
  workspaceRoot: string | undefined,
  settingName: string,
  platform?: NodeJS.Platform,
): string[] {
  if (!Array.isArray(patterns)) return patterns;
  return patterns.map((pattern) => {
    if (typeof pattern !== "string") return pattern;
    const resolved = resolveSettingPath(pattern, workspaceRoot, {
      settingName,
      platform,
    });
    if (resolved === undefined || resolved === pattern || !workspaceRoot) {
      return pattern;
    }
    const root = workspaceRoot.replace(/\\/g, "/").replace(/\/+$/, "");
    return `${root}/${pattern.replace(/^\.\//, "")}`;
  });
}
