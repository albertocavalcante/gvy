// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

/** JVM option variables that inject arguments into every launched JVM. */
const BLOCKED_VARIABLES = [
  "JAVA_TOOL_OPTIONS",
  "_JAVA_OPTIONS",
  "JDK_JAVA_OPTIONS",
];

/**
 * Returns a copy of `env` for the server process without the JVM option
 * variables. Windows names are case-insensitive, so match case-insensitively
 * there; elsewhere names are exact.
 */
export function serverEnvironment(
  env: NodeJS.ProcessEnv,
  platform: NodeJS.Platform = process.platform,
): NodeJS.ProcessEnv {
  const caseInsensitive = platform === "win32";
  const blocked = new Set(
    BLOCKED_VARIABLES.map((n) => (caseInsensitive ? n.toUpperCase() : n)),
  );
  const result: NodeJS.ProcessEnv = {};
  for (const [name, value] of Object.entries(env)) {
    if (blocked.has(caseInsensitive ? name.toUpperCase() : name)) continue;
    result[name] = value;
  }
  return result;
}
