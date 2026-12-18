// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

/** Temporary extension host for sealed, local fixtures only. No server is launched. */
import * as vscode from "vscode";
import { createHash } from "node:crypto";
import { readFileSync, existsSync, writeFileSync, renameSync } from "node:fs";
import { join } from "node:path";
import { setTimeout as pause } from "node:timers/promises";
import {
  displaySettings,
  semantic,
  type Plan,
  type Ticket,
  type Delivery,
} from "./overlay";

const hash = (bytes: Buffer | string) =>
  createHash("sha256").update(bytes).digest("hex");
function emit(name: string, value: unknown) {
  const file = join(__dirname, name);
  writeFileSync(file + ".tmp", JSON.stringify(value), { flag: "wx" });
  renameSync(file + ".tmp", file);
}
export function verify(
  plan: Pick<Plan, "variant" | "theme">,
  ticket: Omit<Ticket, "variant">,
  doc: vscode.TextDocument,
) {
  const settings = vscode.workspace.getConfiguration("editor", doc);
  if (
    doc.uri.toString() !== ticket.uri ||
    doc.version !== ticket.version ||
    doc.languageId !== "groovy" ||
    doc.isClosed ||
    doc.isDirty ||
    hash(doc.getText()) !== ticket.hash ||
    vscode.window.activeTextEditor?.document !== doc
  )
    throw Error("changed active document");
  if (
    settings.get("semanticHighlighting.enabled") !== semantic(plan.variant) ||
    Object.entries(displaySettings).some(
      ([key, value]) => settings.get(key.slice("editor.".length)) !== value,
    ) ||
    vscode.workspace.getConfiguration("workbench").get("colorTheme") !==
      plan.theme ||
    vscode.window.activeColorTheme.kind !==
      (plan.theme === "Light+"
        ? vscode.ColorThemeKind.Light
        : vscode.ColorThemeKind.Dark)
  )
    throw Error("unexpected editor settings");
}

function verifyExtension(ctx: vscode.ExtensionContext, plan: Plan) {
  const grammars = vscode.extensions.all.filter((e) =>
    e.packageJSON.contributes?.grammars?.some(
      (g: { language?: string; scopeName: string }) =>
        g.language === "groovy" || g.scopeName === "source.groovy",
    ),
  );
  if (grammars.length !== 1 || grammars[0].id !== ctx.extension.id)
    throw Error("ambiguous Groovy grammar");
  const contributions = ctx.extension.packageJSON.contributes;
  if (
    vscode.env.appRoot !== plan.app ||
    hash(readFileSync(join(__dirname, contributions.grammars[0].path))) !==
      plan.grammar ||
    hash(JSON.stringify(contributions.semanticTokenScopes ?? [])) !==
      plan.mappingHash
  )
    throw Error("wrong editor or contribution");
}

async function inspect(plan: Plan, ticket: Ticket) {
  const doc = await vscode.workspace.openTextDocument(
    vscode.Uri.parse(ticket.uri),
  );
  await vscode.window.showTextDocument(doc, { preview: false });
  verify(plan, ticket, doc);
  const ready = (delivery?: Delivery) =>
    emit(ticket.id + ".ready", { ticket, delivery });
  let calls = 0;
  const changes = vscode.workspace.onDidChangeTextDocument((e) => {
    if (e.document === doc && e.contentChanges.length) fail("changed document");
  });
  let provider: vscode.Disposable | undefined;
  try {
    if (plan.tokens) {
      const words = plan.tokens.files[ticket.id];
      const { tokenTypes, tokenModifiers } = plan.tokens.legend;
      provider = vscode.languages.registerDocumentSemanticTokensProvider(
        { scheme: "file", language: "groovy", pattern: doc.uri.fsPath },
        {
          provideDocumentSemanticTokens(request, token) {
            const started = performance.now();
            try {
              if (
                ++calls !== 1 ||
                request !== doc ||
                token.isCancellationRequested ||
                !words.length
              )
                throw Error("invalid callback");
              verify(plan, ticket, doc);
              const answer = new vscode.SemanticTokens(Uint32Array.from(words));
              // Mark success on the next turn after the synchronous provider has returned.
              setImmediate(() => {
                try {
                  verify(plan, ticket, doc);
                  if (token.isCancellationRequested) throw Error("cancelled");
                  ready({
                    ...ticket,
                    started,
                    completed: performance.now(),
                    words: answer.data.length,
                  });
                } catch {
                  fail("stale or cancelled callback", started);
                }
              });
              return answer;
            } catch {
              fail("provider failed", started);
              return undefined;
            }
          },
        },
        new vscode.SemanticTokensLegend(tokenTypes, tokenModifiers),
      );
    } else ready();
    const until = performance.now() + 35000;
    while (!existsSync(join(__dirname, ticket.id + ".ack"))) {
      if (performance.now() > until)
        throw Error("missing paint acknowledgement");
      await pause(25);
    }
    verify(plan, ticket, doc);
    if (calls !== (plan.tokens ? 1 : 0)) throw Error("wrong callback count");
  } finally {
    changes.dispose();
    provider?.dispose();
  }
  await vscode.commands.executeCommand("workbench.action.closeActiveEditor");
}

function fail(reason: string, started?: number) {
  if (!existsSync(join(__dirname, "failure")))
    emit("failure", { reason, started, failed: performance.now() });
}
export function activate(ctx: vscode.ExtensionContext) {
  async function run() {
    const plan: Plan = JSON.parse(
      readFileSync(join(__dirname, "plan.json"), "utf8"),
    );
    verifyExtension(ctx, plan);
    for (const [ordinal, ticket] of plan.tickets.entries()) {
      if (ticket.generation !== ordinal + 1 || ticket.variant !== plan.variant)
        throw Error("unexpected document sequence");
      await inspect(plan, ticket);
    }
    emit("complete", true);
  }
  void run().catch((e) =>
    fail(e instanceof Error ? e.message : "extension host failure"),
  );
}
