// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

/**
 * VSCode Groovy Language Extension
 */

import * as fs from "fs";
import { AnalysisUi } from "./analysis/ui";
import * as vscode from "vscode";
import {
  initializeClient,
  startClient,
  stopClient,
  getClient,
  onClientStarted,
  setAnalysisUi,
} from "./server/client";
import { startServerForActivation } from "./server/activation";
import { registerStatusBarItem, getStatusBarManager } from "./ui/statusBar";
import {
  createLanguageStatusManager,
  disposeLanguageStatusManager,
} from "./ui/languageStatus";
import {
  registerCommands,
  initializeUpdateService,
  setServerOutputChannel,
  setDocsPanelProvider,
  GROOVY_DOCS_PANEL_VIEW_ID,
} from "./commands";
import { setupConfigurationWatcher } from "./configuration/watcher";
import {
  getConfiguration,
  getUpdateConfiguration,
} from "./configuration/settings";
import { resolveServerVersion } from "./features/update/serverVersion";
import { registerGradleFeatures } from "./features/gradle";
import { registerTestingFeatures } from "./features/testing";
import { registerDependencyFeatures } from "./features/dependencies";
import { LSPToolService } from "./features/ai/LSPToolService";
import { ToolRegistry } from "./features/ai/ToolRegistry";
import { LMToolProvider } from "./features/ai/LMToolProvider";
import { CommandProvider } from "./features/ai/CommandProvider";
import {
  ClientDiagnosticSink,
  createClientDiagnosticSink,
} from "./utils/clientDiagnostics";
import { TestFeature } from "./features/testing/TestFeature";
import { registerFileExecution } from "./features/fileExecution";
import { registerAstFeatures } from "./features/ast/AstProvider";
import { GroovyDocsPanelProvider } from "./features/hover/docsPanel";

let clientDiagnostics: ClientDiagnosticSink | undefined;

/**
 * Activates the extension.
 *
 * Every contributed command and view is registered before the language
 * server starts. Features resolve the client lazily, so they keep working
 * across restarts, and a server that fails to start (for example no Java)
 * does not leave declared commands unregistered.
 */
export async function activate(context: vscode.ExtensionContext) {
  const extensionVersion =
    (context.extension.packageJSON.version as string) || "unknown";

  const serverOutputChannel = vscode.window.createOutputChannel(
    "Groovy Language Server",
    { log: true },
  );
  context.subscriptions.push(serverOutputChannel);
  const diagnostics = createClientDiagnosticSink(serverOutputChannel);
  clientDiagnostics = diagnostics;
  initializeClient(context, diagnostics);
  const analysisUi = new AnalysisUi();
  context.subscriptions.push(analysisUi);
  setAnalysisUi(analysisUi);

  context.subscriptions.push(
    registerStatusBarItem(undefined, extensionVersion),
  );

  setServerOutputChannel(serverOutputChannel);
  getStatusBarManager()?.setOutputChannel(serverOutputChannel);
  let initialStart: Promise<boolean> | undefined;
  const requestInitialStart = (): Promise<boolean> => {
    if (initialStart) {
      return initialStart;
    }
    const attempt: Promise<boolean> = (async () => {
      try {
        await startClient(serverOutputChannel);
        return true;
      } catch {
        // The lifecycle already reported and recorded the failure; keep the
        // registered commands usable.
        return false;
      }
    })().then((started) => {
      // Do not cache a failed start: the next request must retry (for example
      // after the user installs Java).
      if (!started && initialStart === attempt) {
        initialStart = undefined;
      }
      return started;
    });
    initialStart = attempt;
    return attempt;
  };
  context.subscriptions.push(
    onClientStarted(() => {
      initialStart = Promise.resolve(true);
      vscode.commands
        .executeCommand("setContext", "groovy.hasProject", true)
        .then(undefined, (error: unknown) => {
          diagnostics.error("activation", error);
        });
    }),
  );

  createLanguageStatusManager();
  context.subscriptions.push({ dispose: () => disposeLanguageStatusManager() });

  registerCommands(context, requestInitialStart);
  const docsPanelProvider = new GroovyDocsPanelProvider({
    window: vscode.window,
    workspace: vscode.workspace,
    commands: vscode.commands,
    env: vscode.env,
    Uri: vscode.Uri,
    getClient,
    requestInitialStart,
    createCancellationTokenSource: () => new vscode.CancellationTokenSource(),
  });
  setDocsPanelProvider(docsPanelProvider);
  context.subscriptions.push(
    docsPanelProvider,
    { dispose: () => setDocsPanelProvider(null) },
    vscode.window.registerWebviewViewProvider(
      GROOVY_DOCS_PANEL_VIEW_ID,
      docsPanelProvider,
    ),
  );
  registerFileExecution(context, requestInitialStart);
  context.subscriptions.push(setupConfigurationWatcher());

  registerAstFeatures(context);
  context.subscriptions.push(new TestFeature());

  const testOutputChannel = vscode.window.createOutputChannel("Groovy Tests");
  context.subscriptions.push(testOutputChannel);
  registerGradleFeatures(context);
  registerTestingFeatures(context, testOutputChannel);
  registerDependencyFeatures(context);

  // AI tools
  const lspToolService = new LSPToolService(
    vscode,
    getClient,
    requestInitialStart,
  );
  const toolRegistry = new ToolRegistry();
  context.subscriptions.push(
    new LMToolProvider(lspToolService, toolRegistry),
    new CommandProvider(lspToolService, toolRegistry),
  );

  // Update checks compare gvy releases with the server's own version (the
  // extension is versioned separately).
  const updateService = initializeUpdateService(context, () =>
    resolveServerVersion({
      reported: getClient()?.initializeResult?.serverInfo?.version,
      serverPath: getConfiguration().serverPath,
      readInstalledTag: () =>
        fs.readFileSync(context.asAbsolutePath("server/.gls-version"), "utf8"),
    }),
  );
  context.subscriptions.push({ dispose: () => updateService.dispose() });
  if (getUpdateConfiguration().checkOnStartup) {
    updateService.activate().catch((error) => {
      diagnostics.error("update", error);
    });
  }

  // Static GDSL editing waits for a supported document or an explicit server command.
  await startServerForActivation(context, async () => {
    await requestInitialStart();
  });
}

/**
 * Deactivates the extension
 */
export async function deactivate(): Promise<void> {
  try {
    await stopClient();
  } catch (error) {
    clientDiagnostics?.error("stop", error);
  } finally {
    clientDiagnostics = undefined;
  }
}
