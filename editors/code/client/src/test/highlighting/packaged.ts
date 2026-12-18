// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
/** Local opt-in check for a trusted, freshly unpacked VSIX. */
import {
  copyFileSync,
  existsSync,
  mkdirSync,
  readFileSync,
  realpathSync,
  writeFileSync,
} from "node:fs";
import { join, resolve } from "node:path";
import { setTimeout as pause } from "node:timers/promises";
import {
  routeFor,
  verifyActivation,
  verifyEditor,
  workspaceRoute,
  type Route,
} from "./activation";
import { pins } from "./capture";
import { displaySettings, type Theme } from "./overlay";
import { paintTheme, preparePaint } from "./paint";
import { digest } from "./textmate";
import { usingProfile, withEditor } from "./pipe";
import { execFileSync } from "node:child_process";
import { verifyPackage, verifyReceipt, verifyArchive } from "./live";

export type LivePlan = {
  route: Route;
  theme?: Theme;
  app: string;
  root: string;
  hash: string;
  version: string;
  vmargs: string[];
  fixtures: { id: string; source: string; sourceSha256: string }[];
};
async function main() {
  const [, , appArg, vsix, archiveHash, hash, routeArg, ...rest] = process.argv;
  if (
    process.platform !== "darwin" ||
    !appArg ||
    !vsix ||
    !archiveHash ||
    !hash
  )
    throw Error(
      "Expected macOS app root, trusted VSIX, VSIX SHA-256, server SHA-256 and optional activation route",
    );
  const route = routeFor(routeArg);
  const theme = paintTheme(route, rest);
  const app = realpathSync(appArg);
  const { version } = JSON.parse(
    readFileSync(join(app, "package.json"), "utf8"),
  );
  const { commit } = JSON.parse(
    readFileSync(join(app, "product.json"), "utf8"),
  );
  verifyEditor(version, commit);
  const corpus = readFileSync(
    resolve(
      __dirname,
      "../../../../../../tools/perf/bench/corpus/highlighting.json",
    ),
  );
  const output = await usingProfile(async (dir) => {
    const bytes = readFileSync(vsix);
    verifyArchive(bytes, archiveHash);
    const archive = join(dir, "trusted.vsix");
    const extracted = join(dir, "package");
    writeFileSync(archive, bytes, { flag: "wx", mode: 0o600 });
    execFileSync("/usr/bin/unzip", ["-q", archive, "-d", extracted], {
      timeout: 30000,
      stdio: "pipe",
    });
    const root = join(extracted, "extension");
    const read = (name: string) => readFileSync(join(root, name));
    const manifest = JSON.parse(read("package.json").toString("utf8"));
    if (
      manifest.publisher !== "albertocavalcante" ||
      manifest.name !== "gvy" ||
      manifest.main !== "./client/out/extension.js" ||
      typeof manifest.version !== "string" ||
      !manifest.version
    )
      throw Error("Unexpected extension manifest");
    verifyPackage(root, hash);
    if (
      digest(corpus) !== pins.corpus ||
      digest(read("syntaxes/groovy.tmLanguage.json")) !== pins.B
    )
      throw Error("Changed corpus or grammar");
    const { fixtures }: Pick<LivePlan, "fixtures"> = JSON.parse(
      corpus.toString("utf8"),
    );
    const plan: LivePlan = {
      route,
      theme,
      app,
      root,
      hash,
      version,
      fixtures,
      vmargs: ["-Xmx512m", "-XX:ActiveProcessorCount=2"],
    };
    const bundle = () => ({
      vsix: archiveHash,
      version: manifest.version,
      manifest: digest(read("package.json")),
      client: digest(read("client/out/extension.js")),
      grammar: digest(read("syntaxes/groovy.tmLanguage.json")),
      server: hash,
    });
    const before = bundle();
    const paint = theme
      ? await preparePaint(dir, plan, theme, manifest.contributes)
      : undefined;

    const profile = join(dir, "profile"),
      extensions = join(dir, "extensions");
    mkdirSync(join(profile, "User"), { recursive: true });
    mkdirSync(extensions);
    const put = (name: string, value: unknown) =>
      writeFileSync(join(dir, name), JSON.stringify(value), {
        flag: "wx",
        mode: 0o600,
      });
    for (const name of [
      "live.js",
      "liveHost.js",
      "replay.js",
      "activation.js",
      "reopenHost.js",
      "host.js",
      "overlay.js",
      "paintHost.js",
    ])
      copyFileSync(join(__dirname, name), join(dir, name));
    for (const fixture of fixtures)
      writeFileSync(join(dir, fixture.id + ".groovy"), fixture.source, {
        flag: "wx",
        mode: 0o600,
      });
    const workspace = join(dir, "workspace");
    const fixture = (file: string, source: string) =>
      writeFileSync(file, source, { flag: "wx", mode: 0o600 });
    if (route === "jenkins")
      fixture(join(dir, "Jenkinsfile"), "// activation only\n");
    if (workspaceRoute(route)) {
      mkdirSync(workspace);
      fixture(join(workspace, "pipeline.gdsl"), "// static authoring\n");
      // Avoid workspaceContains activation so discovery runs only after GDSL opens.
      if (route === "gdsl-project")
        fixture(join(workspace, "Project.gvy"), "class Project {}\n");
    }
    put("plan.json", plan);
    put("profile/User/settings.json", {
      "workbench.startupEditor": "none",
      "workbench.colorTheme": theme ?? "Dark+",
      ...(theme && displaySettings),
      "telemetry.telemetryLevel": "off",
      "editor.semanticHighlighting.enabled": true,
      "extensions.autoCheckUpdates": false,
      "extensions.autoUpdate": false,
      "groovy.update.checkOnStartup": false,
      "groovy.server.vmargs": plan.vmargs,
    });
    const args = [
      "--user-data-dir=" + profile,
      "--extensions-dir=" + extensions,
      "--extensionDevelopmentPath=" + root,
      "--extensionTestsPath=" + join(dir, "liveHost.js"),
      "--disable-extension=vscode.groovy",
      "--disable-telemetry",
      "--disable-updates",
      "--disable-sync",
      "--skip-welcome",
      "--skip-release-notes",
      "--new-window",
      ...(workspaceRoute(route) ? [workspace] : []),
    ];
    const receipt = await withEditor(
      resolve(app, "../../MacOS/Code"),
      args,
      async (readFrame) => {
        await paint?.observe(readFrame);
        const path = join(dir, "result.json"),
          deadline = performance.now() + 90000;
        while (!existsSync(path)) {
          if (performance.now() > deadline)
            throw Error("Packaged observer timeout");
          await pause(50);
        }
        const result = JSON.parse(readFileSync(path, "utf8"));
        if (result.error) throw Error(result.error);
        return {
          ...verifyReceipt(result, fixtures, version, route === "reopen"),
          activation: verifyActivation(route, result.activation),
        };
      },
      dir,
    );
    const comparison = await paint?.compare(receipt);
    verifyPackage(root, hash);
    if (JSON.stringify(before) !== JSON.stringify(bundle()))
      throw Error("Changed package");
    return {
      schema: comparison ? 4 : route === "reopen" ? 3 : 2,
      paint: comparison,
      commit,
      package: before,
      corpus: pins.corpus,
      ...receipt,
    };
  });
  process.stdout.write(JSON.stringify(output) + "\n");
}

void main().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
