// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as fs from "fs";
import * as path from "path";

export interface ResolveExecutableOptions {
  /** Command name without directory, e.g. `java`. */
  name: string;
  platform: NodeJS.Platform;
  /** The raw PATH string (`:`-separated, or `;`-separated on win32). */
  pathValue: string | undefined;
  /** True when the file exists and is executable. Injected for testing. */
  isExecutable: (candidate: string) => boolean;
}

export type ResolveJavaOptions = Omit<ResolveExecutableOptions, "name">;

/**
 * True when a PATH entry is absolute for the platform. On win32 only
 * drive-absolute (`C:\` or `C:/`) and UNC entries count: `\foo`, `C:foo` and
 * `C:` depend on the current drive or directory.
 */
export function isAbsolutePathEntry(
  entry: string,
  platform: NodeJS.Platform,
): boolean {
  if (platform === "win32") {
    return /^[A-Za-z]:[\\/]/.test(entry) || /^[\\/]{2}[^\\/]/.test(entry);
  }
  return path.posix.isAbsolute(entry);
}

/** The file name to look for: win32 adds `.exe` to a name with no extension. */
export function executableFileName(
  name: string,
  platform: NodeJS.Platform,
): string {
  return platform === "win32" && path.win32.extname(name) === ""
    ? `${name}.exe`
    : name;
}

/** True when `value` has no directory part, so it is looked up on PATH. */
export function isCommandName(
  value: string,
  platform: NodeJS.Platform,
): boolean {
  return platform === "win32" ? !/[\\/]/.test(value) : !value.includes("/");
}

/** Expands a leading `~` (alone or before a separator), as jdk-utils did. */
export function expandLeadingTilde(value: string, home: string): string {
  return value === "~" || /^~[\\/]/.test(value) ? home + value.slice(1) : value;
}

/** Expands a leading `~` in every entry of a PATH string. */
export function expandPathTildes(
  pathValue: string | undefined,
  platform: NodeJS.Platform,
  home: string,
): string | undefined {
  if (!pathValue) return pathValue;
  const separator = platform === "win32" ? ";" : ":";
  return pathValue
    .split(separator)
    .map((entry) => expandLeadingTilde(entry, home))
    .join(separator);
}

/**
 * Every executable named `name` in an absolute PATH entry, in PATH order.
 * Empty entries, `.` and every relative entry are skipped: they mean "the
 * current directory", which must never select the binary. A quoted Windows
 * entry containing `;` is not supported.
 */
export function listExecutablesOnPath(
  options: ResolveExecutableOptions,
): string[] {
  const { name, platform, pathValue, isExecutable } = options;
  if (!pathValue) return [];
  const flavor = platform === "win32" ? path.win32 : path.posix;
  const separator = platform === "win32" ? ";" : ":";
  const file = executableFileName(name, platform);
  const found: string[] = [];
  for (const rawEntry of pathValue.split(separator)) {
    const entry =
      platform === "win32" ? rawEntry.replace(/^"(.*)"$/, "$1") : rawEntry;
    if (!isAbsolutePathEntry(entry, platform)) continue;
    const candidate = flavor.join(entry, file);
    if (isExecutable(candidate)) found.push(candidate);
  }
  return found;
}

export function resolveExecutableOnPath(
  options: ResolveExecutableOptions,
): string | undefined {
  return listExecutablesOnPath(options)[0];
}

/** Like {@link resolveExecutableOnPath}, but fails with a clear message. */
export function requireExecutableOnPath(
  options: ResolveExecutableOptions & { hint?: string },
): string {
  const found = resolveExecutableOnPath(options);
  if (!found) {
    throw new Error(
      `No ${options.name} executable found in an absolute PATH entry.` +
        (options.hint ? ` ${options.hint}` : ""),
    );
  }
  return found;
}

export function resolveJavaOnPath(
  options: ResolveJavaOptions,
): string | undefined {
  return resolveExecutableOnPath({ ...options, name: "java" });
}

export function requireJavaOnPath(
  options: ResolveJavaOptions & { hint?: string },
): string {
  return requireExecutableOnPath({
    hint: "Install Java 17+ or set groovy.languageServer.javaHome.",
    ...options,
    name: "java",
  });
}

/** True when `candidate` is an existing file the process may execute. */
export function isExecutableFile(candidate: string): boolean {
  try {
    fs.accessSync(candidate, fs.constants.X_OK);
    return fs.statSync(candidate).isFile();
  } catch {
    return false;
  }
}
