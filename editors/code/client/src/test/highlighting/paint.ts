// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

/** A fresh syntax control, visible packaged session and independent replay. */
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { setTimeout as pause } from "node:timers/promises";
import { pathToFileURL } from "node:url";
import { isDeepStrictEqual } from "node:util";
import type { Route } from "./activation";
import { styles, type Frame, type Style } from "./frame";
import type { verifyReceipt } from "./live";
import { mapping, themes, type Theme, type Ticket } from "./overlay";
import type { LivePlan } from "./packaged";
import { capture, readSeries, referencePalette } from "./render";
import { digest } from "./textmate";

export function paintTheme(route: Route, args: string[]) {
  if (!args.length) return undefined;
  const theme = themes.find((t) => t === args[1]);
  if (
    route !== "groovy" ||
    args.length !== 2 ||
    args[0] !== "--paint" ||
    !theme
  )
    throw Error("Expected groovy --paint followed by a reference theme");
  return theme;
}

type Contributions = {
  grammars: {
    language?: string;
    scopeName: string;
    path: string;
    injectTo?: string[];
  }[];
  semanticTokenScopes: Parameters<typeof mapping>[0];
};
export function packageMapping(contributions: Contributions) {
  const groovy = contributions.grammars.filter(
    (g) =>
      g.language === "groovy" ||
      g.scopeName === "source.groovy" ||
      g.injectTo?.includes("source.groovy"),
  );
  // Jenkinsfile and GDSL contribute the same grammar under their own language IDs.
  const languages = new Set(groovy.map((g) => g.language));
  if (
    !languages.has("groovy") ||
    languages.size !== groovy.length ||
    groovy.some(
      (g) =>
        !g.language ||
        !["groovy", "gdsl", "jenkinsfile"].includes(g.language) ||
        !isDeepStrictEqual(g, {
          language: g.language,
          scopeName: "source.groovy",
          path: "./syntaxes/groovy.tmLanguage.json",
        }),
    )
  )
    throw Error("Unexpected packaged Groovy grammar");
  if (contributions.semanticTokenScopes.some((row) => !row.language))
    throw Error("Unscoped package contribution");
  const scopes = mapping(contributions.semanticTokenScopes, "C");
  if (!scopes) throw Error("Missing packaged scopes");
  return digest(Buffer.from(JSON.stringify([{ language: "groovy", scopes }])));
}

export function checkView(expected: Omit<Ticket, "variant">, actual: unknown) {
  if (!isDeepStrictEqual(expected, actual))
    throw Error("Unexpected visible document");
}

export function compareStyles(live: Style[][], replay: Style[][]) {
  if (!live.length || live.length !== replay.length)
    throw Error("Different paint coverage");
  let units = 0;
  const differences = [];
  for (const [line, row] of live.entries()) {
    if (row.length !== replay[line].length)
      throw Error("Different paint coverage");
    for (const [column, left] of row.entries()) {
      units++;
      const right = replay[line][column];
      if (!isDeepStrictEqual(left, right))
        differences.push({ line, column, live: left, replay: right });
    }
  }
  if (!units) throw Error("Missing paint");
  return { units, differences };
}

export async function preparePaint(
  dir: string,
  { app, fixtures }: LivePlan,
  theme: Theme,
  contributions: Contributions,
) {
  const mappingHash = packageMapping(contributions);
  const { installation, palette } = await referencePalette(app, theme);
  const controls = new Map<string, Style[][]>();
  const syntax = await capture({ app, theme, fixtures }, "B", controls);
  const visible: (Omit<Ticket, "uri" | "variant"> & {
    frames: Omit<Frame, "uri">[];
  })[] = [];
  const views = new Map<string, Style[][]>();
  const required = (map: Map<string, Style[][]>, key: string) => {
    const value = map.get(key);
    if (!value) throw Error("Missing paint for " + key);
    return value;
  };
  async function observe(read: (uri: string) => Promise<Frame | null>) {
    for (const [i, fixture] of fixtures.entries()) {
      const { id, source, sourceSha256: hash } = fixture;
      const uri = pathToFileURL(join(dir, id + ".groovy")).href;
      const expected = { id, uri, hash, version: 1, generation: i + 1 };
      const ready = join(dir, id + ".ready");
      const deadline = performance.now() + 30000;
      const check = () => {
        const result = join(dir, "result.json");
        if (existsSync(result)) {
          const { error } = JSON.parse(readFileSync(result, "utf8"));
          throw Error(error || "Premature paint completion");
        }
        if (performance.now() > deadline)
          throw Error("Timed out waiting for " + id);
      };
      while (!existsSync(ready)) {
        check();
        await pause(25);
      }
      check();
      checkView(expected, JSON.parse(readFileSync(ready, "utf8")));
      const frames = await readSeries(
        {
          fixture,
          variant: "C",
          theme,
          uri,
          control: required(controls, "B" + id),
        },
        read,
        check,
      );
      if (views.has(id)) throw Error("Duplicate view");
      views.set(id, styles({ ...frames[0], uri }, source));
      visible.push({ id, hash, version: 1, generation: i + 1, frames });
      writeFileSync(join(dir, id + ".ack"), "true", {
        flag: "wx",
        mode: 0o600,
      });
    }
  }
  async function compare(receipt: ReturnType<typeof verifyReceipt>) {
    const { legend, observations } = receipt;
    const files = Object.fromEntries(
      observations.map((row) => [row.id, row.settled]),
    );
    const tokens = { legend, files };
    const replay = await capture(
      { app, theme, fixtures, tokens },
      "C",
      controls,
    );
    if (syntax.grammar !== replay.grammar || replay.mapping !== mappingHash)
      throw Error("Replay and package contributions differ");
    const comparison = fixtures.map(({ id }) => ({
      id,
      ...compareStyles(required(views, id), required(controls, "C" + id)),
    }));
    return {
      theme,
      installation,
      palette,
      mappingHash,
      settledHash: digest(Buffer.from(JSON.stringify(tokens))),
      syntax,
      visible,
      replay,
      comparison,
    };
  }
  return { observe, compare };
}
