// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import type { Style } from "./frame";
import type { replay } from "./replay";

export const displaySettings = {
  "editor.wordWrap": "off",
  "editor.minimap.enabled": false,
  "editor.renderWhitespace": "none",
  "editor.fontFamily": "Menlo",
  "editor.bracketPairColorization.enabled": false,
  "editor.fontLigatures": false,
  "editor.stickyScroll.enabled": false,
  "editor.inlayHints.enabled": "off",
  "editor.codeLens": false,
} as const;
export const themes = ["Dark+", "Light+", "Dark 2026"] as const;
export type Theme = (typeof themes)[number];
export const variants = ["A", "B", "C", "D", "E"] as const;
export type Variant = (typeof variants)[number];
export type Fixture = { id: string; source: string };
export type Ticket = {
  uri: string;
  version: number;
  generation: number;
  hash: string;
  variant: Variant;
  id: string;
};
export type Delivery = Ticket & {
  started: number;
  completed: number;
  words: number;
};
export type Replay = ReturnType<typeof replay>;
export type Plan = {
  variant: Variant;
  theme: Theme;
  tickets: Ticket[];
  grammar: string;
  app: string;
  mappingHash: string;
  tokens?: Pick<Replay, "legend" | "files">;
};
export function stock(variant: Variant) {
  return variant === "A" || variant === "D";
}
export function semantic(variant: Variant) {
  return variant !== "A" && variant !== "B";
}

// Copy only the reviewed Groovy contribution. Do not mutate a shared manifest.
type Scopes = Record<string, string[]>;
export function mapping(
  rows: { language: string; scopes: Scopes }[],
  variant: Variant,
) {
  if (!semantic(variant)) return undefined;
  const groovy = rows.filter((row) => row.language === "groovy");
  if (groovy.length !== 1) throw Error("ambiguous Groovy scopes");
  const scopes = { ...groovy[0].scopes };
  if (variant === "E") {
    for (const key of ["*.declaration", "*.definition"]) {
      if (
        JSON.stringify(scopes[key]) !==
        JSON.stringify(["entity.name.function.definition"])
      )
        throw Error("unexpected fallback");
      delete scopes[key];
    }
  }
  return scopes;
}

export function confirm(
  expected: Ticket,
  response: Partial<Delivery> | undefined,
  words: number,
) {
  if (!semantic(expected.variant) && response === undefined && words === 0)
    return;
  if (
    !semantic(expected.variant) ||
    !response ||
    Object.entries(expected).some(
      ([k, v]) => response[k as keyof Ticket] !== v,
    ) ||
    words <= 0 ||
    words % 5 !== 0 ||
    response.words !== words ||
    typeof response.started !== "number" ||
    typeof response.completed !== "number" ||
    !Number.isFinite(response.started) ||
    !Number.isFinite(response.completed) ||
    response.started < 0 ||
    response.completed < response.started
  )
    throw Error("unproven provider delivery");
}

type Paint = Style[][];
export type StyledFixture = Fixture & {
  roles: { id: string; startByte: number; endByte: number }[];
  style: { declaration: string; reference: string; method: string } | null;
};

// The scorer can distinguish a fix from repainting the method or its uses.
// A mixed style has no single representative value.
export function mappingDelta(
  fixture: StyledFixture,
  current: Paint,
  narrow: Paint,
) {
  const bytes = Buffer.from(fixture.source);
  const at = (offset: number) =>
    bytes.subarray(0, offset).toString("utf8").length;
  const range = (id: string) => {
    const role = fixture.roles.find((r) => r.id === id);
    if (!role) throw Error("missing style anchor");
    return [at(role.startByte), at(role.endByte)] as const;
  };
  const flatten = (paint: Paint) =>
    paint.flatMap((row) => [...row, null]).slice(0, -1);
  const a = flatten(current),
    b = flatten(narrow);
  if (a.length !== fixture.source.length || b.length !== a.length)
    throw Error("incomplete paint");
  const target = fixture.style;
  const [start, end] = target ? range(target.declaration) : [0, 0];
  const samples = (view: typeof a) => {
    const uniform = (id: string) => {
      const span = view.slice(...range(id));
      return span.every((v) => JSON.stringify(v) === JSON.stringify(span[0]))
        ? span[0]
        : null;
    };
    return target
      ? {
          declaration: uniform(target.declaration),
          reference: uniform(target.reference),
          method: uniform(target.method),
        }
      : null;
  };
  let changed = 0,
    outside = 0;
  for (const [i, s] of a.entries())
    if (JSON.stringify(s) !== JSON.stringify(b[i])) {
      changed++;
      if (i < start || i >= end) outside++;
    }
  return {
    id: fixture.id,
    changed,
    outside,
    current: samples(a),
    narrow: samples(b),
  };
}
type Sample = { time: number; paint: Paint };
export function stable(frames: Sample[]) {
  return (
    frames.length === 3 &&
    frames.every(
      (f, i) =>
        Number.isFinite(f.time) &&
        (!i || f.time > frames[i - 1].time) &&
        JSON.stringify(f.paint) === JSON.stringify(frames[0].paint),
    )
  );
}

// Calibration of the three reference themes, not a quality score.
// A changed palette requires a fresh discriminating control.
export const background = ["1e1e1e", "ffffff", "121314"];
const keyword = ["569cd6", "0000ff", "ff7b72"];
const method = ["dcdcaa", "795e26", "d2a8ff"];
const variable = ["9cdcfe", "001080", "c9d1d9"];
type Probe = [line: number, column: number, text: string, foreground: string[]];
const sentinels: Record<string, Probe> = {
  Edit: [2, 8, "return", keyword],
  Invoice: [1, 21, "price", ["4fc1ff", "0070c1", "79c0ff"]],
  Labels: [1, 19, "collect", method],
  Pattern: [4, 0, "println", method],
  Query: [3, 0, "runQuery", method],
  Safety: [4, 8, "return", keyword],
  Status: [1, 30, "Day", ["4ec9b0", "267f99", "4ec9b0"]],
};
export function rgb(hex: string) {
  return (
    "rgb(" +
    [0, 2, 4]
      .map((offset) => parseInt(hex.slice(offset, offset + 2), 16))
      .join(", ") +
    ")"
  );
}

export function witnessed(
  fixture: Fixture,
  variant: Variant,
  theme: Theme,
  paint: Paint,
  control?: Paint,
) {
  const index = themes.indexOf(theme);
  const lines = fixture.source.split("\n");
  const match = ([line, column, name, palette]: Probe, contrast = false) => {
    if (lines[line]?.slice(column, column + name.length) !== name)
      throw Error("stale paint probe");
    const expected = rgb(palette[index]);
    return Array.from({ length: name.length }, (_, i) => column + i).every(
      (c) =>
        paint[line]?.[c]?.color === expected &&
        (!contrast ||
          (control?.[line]?.[c] !== undefined &&
            control[line][c].color !== expected)),
    );
  };
  // This uncovered type also separates the two grammar contributions in every arm.
  if (
    fixture.id === "Invoice" &&
    !match([
      1,
      10,
      "BigDecimal",
      stock(variant) ? ["4ec9b0", "267f99", "4ec9b0"] : variable,
    ])
  )
    return false;
  if (semantic(variant)) {
    // Stock already paints println as a method. Use the regex receiver instead.
    const probe: Probe =
      fixture.id === "Pattern" && stock(variant)
        ? [1, 12, "word", variable]
        : sentinels[fixture.id];
    return match(probe, true);
  }
  const first = lines[0].split(" ")[0];
  const colors =
    fixture.id === "Safety"
      ? ["6a9955", "008000", "8b949e"]
      : first === "class" && stock(variant)
        ? ["569cd6", "0000ff", "569cd6"]
        : keyword;
  return match([0, 0, first, colors]);
}
