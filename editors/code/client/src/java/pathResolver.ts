// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as fs from "fs";
import * as path from "path";

export interface ResolveJavaOptions {
  platform: NodeJS.Platform;
  /** The raw PATH string (`:`-separated, or `;`-separated on win32). */
  pathValue: string | undefined;
  /** True when the file exists and is executable. Injected for testing. */
  isExecutable: (candidate: string) => boolean;
}

/**
 * Returns the absolute path of the first executable `java` on PATH, or
 * undefined. Empty entries, `.` and every other relative entry are skipped:
 * they mean "the current directory", which must never select the binary.
 */
export function resolveJavaOnPath(
  options: ResolveJavaOptions,
): string | undefined {
  const { platform, pathValue, isExecutable } = options;
  if (!pathValue) return undefined;
  const flavor = platform === "win32" ? path.win32 : path.posix;
  const separator = platform === "win32" ? ";" : ":";
  const executable = platform === "win32" ? "java.exe" : "java";

  for (const rawEntry of pathValue.split(separator)) {
    const entry =
      platform === "win32" ? rawEntry.replace(/^"|"$/g, "") : rawEntry;
    if (entry === "" || entry === ".") continue;
    if (!flavor.isAbsolute(entry)) continue;
    const candidate = flavor.join(entry, executable);
    if (isExecutable(candidate)) return candidate;
  }
  return undefined;
}

/** Like {@link resolveJavaOnPath}, but fails with a clear message. */
export function requireJavaOnPath(options: ResolveJavaOptions): string {
  const found = resolveJavaOnPath(options);
  if (!found) {
    throw new Error(
      "No java executable found in an absolute PATH entry. Install Java 17+ " +
        "or set groovy.languageServer.javaHome.",
    );
  }
  return found;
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
