// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { resolveSettingPath } from "../configuration/workspacePaths";
import {
  isAbsolutePathEntry,
  isCommandName,
  isExecutableFile,
  requireExecutableOnPath,
} from "./pathResolver";

export interface ExecutableContext {
  platform?: NodeJS.Platform;
  pathValue?: string | undefined;
  isExecutable?: (candidate: string) => boolean;
  hint?: string;
}

function lookup(name: string, context: ExecutableContext): string {
  const platform = context.platform ?? process.platform;
  return requireExecutableOnPath({
    name,
    platform,
    pathValue:
      "pathValue" in context
        ? context.pathValue
        : (process.env.PATH ?? process.env.Path),
    isExecutable: context.isExecutable ?? isExecutableFile,
    hint: context.hint,
  });
}

/**
 * A user-set executable setting. A bare command name is looked up on the
 * absolute PATH entries; an absolute path is kept; any other value with a
 * separator is relative to the workspace folder. Undefined when empty, or
 * relative with no workspace folder.
 */
export function resolveExecutableSetting(
  value: string | undefined,
  workspaceRoot: string | undefined,
  settingName: string,
  context: ExecutableContext = {},
): string | undefined {
  if (value === undefined || value.trim() === "") return undefined;
  const platform = context.platform ?? process.platform;
  if (isCommandName(value, platform)) return lookup(value, context);
  return resolveSettingPath(value, workspaceRoot, { platform, settingName });
}

/**
 * The executable of a plan returned by the server. Absolute paths are kept,
 * command names go through the PATH walk, other relative paths are refused
 * because they would depend on the process directory.
 */
export function normalizePlanExecutable(
  value: string,
  context: ExecutableContext = {},
): string {
  const platform = context.platform ?? process.platform;
  if (isAbsolutePathEntry(value, platform)) return value;
  if (isCommandName(value, platform)) return lookup(value, context);
  throw new Error(
    `Refusing to run the Java executable for this run: '${value}' is a relative path with no fixed base. Use an absolute path in groovy.project.javaHome or groovy.fileExecution.javaExecutable.`,
  );
}
