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
