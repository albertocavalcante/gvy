// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as path from "path";
import {
  executableFileName,
  expandLeadingTilde,
  expandPathTildes,
  isAbsolutePathEntry,
  listExecutablesOnPath,
} from "./pathResolver";

export type EnvSource = "JDK_HOME" | "JAVA_HOME" | "PATH";

export interface EnvJavaHome {
  home: string;
  source: EnvSource;
}

export interface EnvDiscoveryOptions {
  env: NodeJS.ProcessEnv;
  platform: NodeJS.Platform;
  /** Resolves symlinks; undefined when the file does not exist. */
  realpath: (file: string) => Promise<string | undefined>;
  isExecutable: (candidate: string) => boolean;
  /** Home directory for a leading `~`. */
  homedir: string;
}

/**
 * Java homes named by JDK_HOME, JAVA_HOME and the PATH, honouring only
 * absolute locations. jdk-utils would also accept empty and relative entries,
 * which mean the extension host's current directory.
 */
export async function envJavaHomes(
  options: EnvDiscoveryOptions,
): Promise<EnvJavaHome[]> {
  const { env, platform, realpath, isExecutable, homedir } = options;
  const flavor = platform === "win32" ? path.win32 : path.posix;
  const file = executableFileName("java", platform);
  const homeOf = async (binary: string): Promise<string | undefined> => {
    const real = await realpath(binary);
    return real ? flavor.dirname(flavor.dirname(real)) : undefined;
  };
  const result: EnvJavaHome[] = [];

  for (const source of ["JDK_HOME", "JAVA_HOME"] as const) {
    const raw = env[source];
    const value = raw && expandLeadingTilde(raw, homedir).replace(/[\\/]$/, "");
    if (!value || !isAbsolutePathEntry(value, platform)) continue;
    const home = await homeOf(flavor.join(value, "bin", file));
    if (home) result.push({ home, source });
  }

  const pathValue = expandPathTildes(
    platform === "win32" ? (env.Path ?? env.PATH) : env.PATH,
    platform,
    homedir,
  );
  for (const binary of listExecutablesOnPath({
    name: "java",
    platform,
    pathValue,
    isExecutable,
  })) {
    const home = await homeOf(binary);
    // /usr/bin/java on macOS is a launcher stub, not a java home.
    if (home && !(platform === "darwin" && home === "/usr")) {
      result.push({ home, source: "PATH" });
    }
  }
  return result;
}
