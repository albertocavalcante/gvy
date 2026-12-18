// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { isDeepStrictEqual } from "node:util";

export function verifyEditor(version: unknown, commit: unknown) {
  if (!(
    (version === "1.144.0" &&
      commit === "2c33b50b16c472efe58357d1d2a8a5414bc23fbf") ||
    (version === "1.148.0" &&
      commit === "661626d0e72f97806550790a98fb87116c9db825")
  ))
    throw Error("Unverified editor");
}
const routes = [
  "groovy",
  "jenkins",
  "untitled",
  "gdsl",
  "gdsl-project",
  "reopen",
] as const;
export type Route = (typeof routes)[number];
export function routeFor(name: string | undefined): Route {
  if (name === undefined) return "groovy";
  const match = routes.find((route) => route === name);
  if (!match) throw Error("Unknown packaged activation route");
  return match;
}
export function workspaceRoute(route: Route) {
  return route === "gdsl" || route === "gdsl-project";
}
// The count is append-only, so even failed or short-lived launches stay visible.
export async function quietBeforeEdit(
  count: () => number,
  wait: (milliseconds: number) => Promise<void>,
) {
  const check = () => {
    if (count() !== 0)
      throw Error("Server did not stay deferred before opening Edit");
  };
  check();
  await wait(1500);
  check();
}

export type Activation = {
  route: Route;
  language: string;
  scheme: string;
  project: boolean;
  initial: number;
};
export function verifyActivation(route: Route, actual: unknown): Activation {
  const expected = {
    route,
    language: workspaceRoute(route)
      ? "gdsl"
      : route === "jenkins"
        ? "jenkinsfile"
        : "groovy",
    scheme: route === "untitled" ? "untitled" : "file",
    project: route === "gdsl-project",
    initial: route === "gdsl" ? 0 : 1,
  };
  if (!isDeepStrictEqual(expected, actual))
    throw Error(
      "Unexpected " + route + " activation: " + JSON.stringify(actual),
    );
  return expected;
}
