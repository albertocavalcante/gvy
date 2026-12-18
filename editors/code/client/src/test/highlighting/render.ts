// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

/** Opt-in controlled rendering. Only the private test instance has a debugging pipe. */
import {
  copyFileSync,
  existsSync,
  mkdirSync,
  readFileSync,
  realpathSync,
  statSync,
  writeFileSync,
} from "node:fs";
import { join, resolve } from "node:path";
import { setTimeout as pause } from "node:timers/promises";
import { both, pins } from "./capture";
import { digest } from "./textmate";
import { styles, type Frame, type Style } from "./frame";
import { replay } from "./replay";
import { usingProfile, withEditor } from "./pipe";
import {
  mappingDelta,
  displaySettings,
  type StyledFixture,
  background,
  confirm,
  mapping,
  rgb,
  semantic,
  stable,
  stock,
  themes,
  variants,
  witnessed,
  type Theme,
  type Plan,
  type Ticket,
  type Variant,
  type Delivery,
  type Fixture,
  type Replay,
} from "./overlay";

const root = resolve(__dirname, "../../../..");
const reference = "661626d0e72f97806550790a98fb87116c9db825";
const palettes: Record<Theme, [string[], string]> = {
  "Dark+": [
    ["dark_plus", "dark_vs"],
    "8844e60e6997e4e0aa4f1f47bbaf7b967e594c700cc5701ee8e31b8379531543",
  ],
  "Light+": [
    ["light_plus", "light_vs"],
    "926752c685c5777b0a7e0862d7b93410990c54ed528ecbe9ae820450d90854be",
  ],
  "Dark 2026": [
    ["2026-dark", "dark_modern", "dark_plus", "dark_vs"],
    "c1515a6f6ac834a9c50d053de1d7836482a628e43837b77435a4a3677d56e0a3",
  ],
};

function json(file: string) {
  return JSON.parse(readFileSync(file, "utf8"));
}
function put(file: string, data: unknown) {
  writeFileSync(file, JSON.stringify(data), { flag: "wx", mode: 0o600 });
}

// The renderer runs on macOS and compares exact VS Code file URIs. Node's
// pathToFileURL leaves "+" and other reserved characters inside segments.
export function fixtureUri(file: string) {
  if (!file.startsWith("/"))
    throw Error("Expected an absolute macOS fixture path");
  const path = file
    .split("/")
    .map(encodeURIComponent)
    .join("/")
    .replace(
      /[!'()*]/g,
      (char) => "%" + char.charCodeAt(0).toString(16).toUpperCase(),
    );
  return "file://" + path;
}

type Inputs = {
  app: string;
  theme: Theme;
  fixtures: Fixture[];
  tokens?: Pick<Replay, "legend" | "files">;
};
function prepare(
  dir: string,
  variant: Variant,
  { app, theme, fixtures, tokens }: Inputs,
): Plan {
  if (semantic(variant) && !tokens) throw Error("missing replay arrays");
  const grammar = stock(variant) ? pins.A : pins.B;
  const source = stock(variant) ? join(app, "extensions/groovy") : root;
  const ext = join(dir, "observer");
  const settings = join(dir, "profile/User");
  mkdirSync(settings, { recursive: true });
  mkdirSync(ext);
  mkdirSync(join(dir, "extensions"));
  for (const name of ["host.js", "overlay.js"])
    copyFileSync(join(__dirname, name), join(ext, name));
  copyFileSync(
    join(source, "syntaxes/groovy.tmLanguage.json"),
    join(ext, "groovy.tmLanguage.json"),
  );
  const scopes = mapping(
    json(join(root, "package.json")).contributes.semanticTokenScopes,
    variant,
  );
  const semanticTokenScopes = scopes ? [{ language: "groovy", scopes }] : [];
  put(join(ext, "package.json"), {
    name: "groovy-render-test",
    publisher: "local",
    version: "0.0.1",
    engines: { vscode: "^1.148.0" },
    main: "./host.js",
    activationEvents: ["*"],
    contributes: {
      languages: [{ id: "groovy", extensions: [".groovy"] }],
      grammars: [
        {
          language: "groovy",
          scopeName: "source.groovy",
          path: "./groovy.tmLanguage.json",
        },
      ],
      semanticTokenScopes,
    },
  });
  put(join(settings, "settings.json"), {
    "workbench.startupEditor": "none",
    "workbench.colorTheme": theme,
    "telemetry.telemetryLevel": "off",
    ...displaySettings,
    "editor.semanticHighlighting.enabled": semantic(variant),
    "extensions.autoUpdate": false,
    "extensions.autoCheckUpdates": false,
  });
  const tickets = fixtures.map(({ id, source }, i) => {
    const file = join(dir, id + ".groovy");
    writeFileSync(file, source, { flag: "wx", mode: 0o600 });
    return {
      id,
      variant,
      version: 1,
      generation: i + 1,
      uri: fixtureUri(file),
      hash: digest(Buffer.from(source)),
    };
  });
  const plan = {
    app,
    variant,
    theme,
    tickets,
    grammar,
    mappingHash: digest(Buffer.from(JSON.stringify(semanticTokenScopes))),
    tokens: scopes ? tokens : undefined,
  };
  put(join(ext, "plan.json"), plan);
  return plan;
}

function guard(ext: string, deadline: number) {
  if (existsSync(join(ext, "failure")))
    throw Error(
      "host rejected capture: " + JSON.stringify(json(join(ext, "failure"))),
    );
  if (performance.now() > deadline)
    throw Error("observation deadline exceeded");
}

type Observation = {
  id: string;
  hash: string;
  version: number;
  generation: number;
  delivery?: Omit<Delivery, "uri">;
  frames: Omit<Frame, "uri">[];
};
type View = {
  fixture: Fixture;
  variant: Variant;
  theme: Theme;
  uri: string;
  control?: Style[][];
};

// Retain the raw run boundaries, never the private URI or incidental renderer fields.
function publicFrame({ time, background, lines }: Frame): Omit<Frame, "uri"> {
  return {
    time,
    background,
    lines: lines.map(({ number, visible, runs }) => ({
      number,
      visible,
      runs: runs.map(({ text, color, fontStyle, fontWeight }) => ({
        text,
        color,
        fontStyle,
        fontWeight,
      })),
    })),
  };
}

export async function readSeries(
  { fixture, variant, theme, uri, control }: View,
  read: (uri: string) => Promise<Frame | null>,
  check: () => void,
  wait: () => Promise<void> = () => pause(70),
  deadline = performance.now() + 30000,
) {
  const recent: {
    frame: Omit<Frame, "uri">;
    time: number;
    paint: Style[][];
  }[] = [];
  let last: string;
  for (;;) {
    check();
    const frame = await read(uri);
    check();
    if (frame && frame.uri !== uri) throw Error("wrong rendered document");
    if (frame && frame.background === rgb(background[themes.indexOf(theme)])) {
      const paint = styles(frame, fixture.source);
      if (witnessed(fixture, variant, theme, paint, control)) {
        const safe = publicFrame(frame);
        recent.push({ frame: safe, time: frame.time, paint });
        if (recent.length > 3) recent.shift();
        if (stable(recent)) break;
        last = "unstable paint";
      } else {
        recent.length = 0;
        last = "missing distinguishing color";
      }
    } else {
      recent.length = 0;
      last = frame
        ? "unexpected background " + frame.background
        : "missing editor";
    }
    if (performance.now() + 100 > deadline) throw Error(last);
    await wait();
  }
  return recent.map((r) => r.frame);
}

async function measure(
  ext: string,
  plan: Plan,
  ticket: Ticket,
  fixture: Fixture,
  read: (uri: string) => Promise<Frame | null>,
  control?: Style[][],
): Promise<Observation> {
  const deadline = performance.now() + 30000;
  const ready = join(ext, ticket.id + ".ready");
  while (!existsSync(ready)) {
    guard(ext, deadline);
    await pause(40);
  }
  guard(ext, deadline);
  const response: { ticket: Ticket; delivery?: Delivery } = json(ready);
  if (JSON.stringify(response.ticket) !== JSON.stringify(ticket))
    throw Error("wrong active document");
  confirm(ticket, response.delivery, plan.tokens?.files[ticket.id].length ?? 0);
  const frames = await readSeries(
    {
      fixture,
      variant: plan.variant,
      theme: plan.theme,
      uri: ticket.uri,
      control,
    },
    read,
    () => guard(ext, deadline),
    undefined,
    deadline,
  );
  const { id, hash, version, generation } = ticket;
  let delivery: Observation["delivery"];
  if (response.delivery) {
    const { uri: _uri, ...facts } = response.delivery;
    delivery = facts;
  }
  put(join(ext, id + ".ack"), true);
  return {
    id,
    hash,
    version,
    generation,
    delivery,
    frames,
  };
}

export async function capture(
  input: Inputs,
  variant: Variant,
  baselines: Map<string, Style[][]>,
) {
  return usingProfile(async (dir) => {
    const plan = prepare(dir, variant, input);
    const ext = join(dir, "observer");
    const args = [
      "--user-data-dir=" + join(dir, "profile"),
      "--extensions-dir=" + join(dir, "extensions"),
      "--extensionDevelopmentPath=" + ext,
      "--disable-extension=vscode.groovy",
      "--disable-telemetry",
      "--disable-updates",
      "--disable-sync",
      "--skip-welcome",
      "--skip-release-notes",
      "--new-window",
    ];
    return await withEditor(
      resolve(input.app, "../../MacOS/Code"),
      args,
      async (read) => {
        const observations: Observation[] = [];
        for (const [i, fixture] of input.fixtures.entries()) {
          const key = (stock(variant) ? "A" : "B") + fixture.id;
          try {
            const ticket = plan.tickets[i];
            const sample = await measure(
              ext,
              plan,
              ticket,
              fixture,
              read,
              baselines.get(key),
            );
            baselines.set(
              variant + fixture.id,
              styles({ ...sample.frames[0], uri: ticket.uri }, fixture.source),
            );
            observations.push(sample);
          } catch (error) {
            throw Error(variant + " " + fixture.id + " failed", {
              cause: error,
            });
          }
        }
        const deadline = performance.now() + 3000;
        while (!existsSync(join(ext, "complete"))) {
          guard(ext, deadline);
          await pause(30);
        }
        guard(ext, deadline);
        return {
          variant,
          grammar: plan.grammar,
          mapping: plan.mappingHash,
          observations,
        };
      },
      dir,
    );
  });
}

export async function referencePalette(app: string, theme: Theme) {
  const [syntax] = await both(app);
  const { installation } = syntax;
  if (installation.commit !== reference || installation.version !== "1.148.0")
    throw Error("unverified renderer");
  const [files, palette] = palettes[theme];
  const colors = files.map((file) =>
    readFileSync(join(app, "extensions/theme-defaults/themes", file + ".json")),
  );
  if (digest(Buffer.concat(colors)) !== palette)
    throw Error("unverified palette");
  return { installation, palette };
}

async function main() {
  const [, , rootArg, trace, themeArg, ...extra] = process.argv;
  const theme = themes.find((t) => t === themeArg);
  if (
    process.platform !== "darwin" ||
    !rootArg ||
    !trace ||
    !theme ||
    extra.length
  )
    throw Error(
      "expected macOS app root, original.json and one reference theme",
    );
  const app = realpathSync(rootArg);
  const { installation, palette } = await referencePalette(app, theme);
  const info = statSync(trace);
  if (!info.isFile() || info.size > 8 * 1024 * 1024)
    throw Error("invalid private replay size");
  const corpus = readFileSync(
    resolve(root, "../../tools/perf/bench/corpus/highlighting.json"),
  );
  if (digest(corpus) !== pins.corpus) throw Error("changed corpus");
  const { fixtures }: { fixtures: StyledFixture[] } = JSON.parse(
    corpus.toString("utf8"),
  );
  const bytes = readFileSync(trace);
  const tokens = replay(JSON.parse(bytes.toString("utf8")), fixtures);
  const controls = new Map<string, Style[][]>();
  const arms: Awaited<ReturnType<typeof capture>>[] = [];
  for (const variant of variants)
    arms.push(
      await capture({ app, theme, fixtures, tokens }, variant, controls),
    );
  const delta = fixtures.map((fixture) => {
    const paint = (variant: "C" | "E") => {
      const value = controls.get(variant + fixture.id);
      if (!value) throw Error("missing comparison");
      return value;
    };
    return mappingDelta(fixture, paint("C"), paint("E"));
  });
  const { commit, artifact } = tokens;
  process.stdout.write(
    JSON.stringify({
      version: 1,
      installation,
      theme,
      palette,
      corpus: pins.corpus,
      commit,
      artifact,
      trace: digest(bytes),
      arms,
      delta,
    }) + "\n",
  );
}
if (require.main === module)
  main().catch((error) => {
    console.error(error);
    process.exitCode = 1;
  });
