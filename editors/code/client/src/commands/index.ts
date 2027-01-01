// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import {
  ExtensionContext,
  CancellationTokenSource,
  Location,
  commands,
  Disposable,
  window,
  workspace,
  Uri,
  Position,
  Selection,
  ProgressLocation,
  version,
} from "vscode";
import { buildIssueBody } from "../utils/reportIssue";
import { restartClient, stopClient, getClient } from "../server/client";
import { ExecuteCommandRequest } from "vscode-languageclient";
import { UpdateService } from "../features/update/UpdateService";
import { showStatusMenu, getStatusBarManager } from "../ui/statusBar";
import { toggleDebugLogs, selectLogLevel } from "./logLevel";
import {
  FIND_IMPLEMENTATIONS_AT_LOCATION_COMMAND,
  FIND_REFERENCES_AT_LOCATION_COMMAND,
  NAVIGATE_TO_LOCATION_COMMAND,
  NAVIGATE_TO_SUPER_METHOD_COMMAND,
  NAVIGATE_TO_TYPE_DEFINITION_COMMAND,
  RETRY_DEPENDENCY_RESOLUTION,
  SHOW_DOCS_PANEL_COMMAND,
  SHOW_EXPRESSION_TYPE_COMMAND,
} from "./constants";
import type { GroovyDocsPanelProvider } from "../features/hover/docsPanel";
import {
  executeFindImplementationsAtLocation,
  executeFindReferencesAtLocation,
  executeNavigateToLocation,
} from "./navigateToLocation";
import { executeShowExpressionType } from "./showExpressionType";
import { registerJavaCommands } from "../java/commands";

// Re-export command constants for backward compatibility
export {
  RETRY_DEPENDENCY_RESOLUTION,
  NAVIGATE_TO_LOCATION_COMMAND,
  NAVIGATE_TO_TYPE_DEFINITION_COMMAND,
  NAVIGATE_TO_SUPER_METHOD_COMMAND,
  FIND_IMPLEMENTATIONS_AT_LOCATION_COMMAND,
  FIND_REFERENCES_AT_LOCATION_COMMAND,
  SHOW_EXPRESSION_TYPE_COMMAND,
  GROOVY_DOCS_PANEL_VIEW_ID,
  SHOW_DOCS_PANEL_COMMAND,
} from "./constants";

let updateService: UpdateService | null = null;
let serverOutputChannel: import("vscode").OutputChannel | null = null;
let docsPanelProvider: GroovyDocsPanelProvider | null = null;

const LEGACY_VERSION_COMMAND = "groovy.version";

async function resolveClientServerVersion(
  client: NonNullable<ReturnType<typeof getClient>>,
): Promise<string | undefined> {
  const reportedVersion = client.initializeResult?.serverInfo?.version?.trim();
  if (reportedVersion) {
    return reportedVersion;
  }

  const advertisedCommands =
    client.initializeResult?.capabilities?.executeCommandProvider?.commands;
  const supportsLegacyCommand =
    Array.isArray(advertisedCommands) &&
    advertisedCommands.includes(LEGACY_VERSION_COMMAND);
  if (!supportsLegacyCommand) {
    return undefined;
  }

  const legacyVersion: unknown = await client.sendRequest(
    ExecuteCommandRequest.type,
    {
      command: LEGACY_VERSION_COMMAND,
      arguments: [],
    },
  );
  if (typeof legacyVersion === "string") {
    const normalized = legacyVersion.trim();
    return normalized || undefined;
  }
  if (typeof legacyVersion === "number") {
    return String(legacyVersion);
  }
  return undefined;
}

/**
 * Sets the server output channel for the openLogs command
 */
export function setServerOutputChannel(
  channel: import("vscode").OutputChannel,
): void {
  serverOutputChannel = channel;
  getStatusBarManager()?.setOutputChannel(channel);
}

/**
 * Sets the docked documentation panel provider used by `groovy.showDocsPanel`.
 */
export function setDocsPanelProvider(
  provider: GroovyDocsPanelProvider | null,
): void {
  docsPanelProvider = provider;
}

/**
 * Registers all extension commands
 */
export function registerCommands(
  context: ExtensionContext,
  requestInitialStart: () => Promise<boolean> = async () => true,
): Disposable[] {
  const disposables: Disposable[] = [];

  // Register status menu command
  const showStatusMenuCommand = commands.registerCommand(
    "groovy.showStatusMenu",
    showStatusMenu,
  );
  disposables.push(showStatusMenuCommand);

  // Register open logs command
  const openLogsCommand = commands.registerCommand("groovy.openLogs", () => {
    if (serverOutputChannel) {
      serverOutputChannel.show();
    } else {
      window.showWarningMessage("Server output channel is not available");
    }
  });
  disposables.push(openLogsCommand);

  // Register stop server command
  const stopServerCommand = commands.registerCommand(
    "groovy.stopServer",
    async () => {
      try {
        await stopClient();
        window.showInformationMessage("Groovy Language Server stopped");
      } catch (error) {
        window.showErrorMessage(
          `Failed to stop server: ${error instanceof Error ? error.message : "Unknown error"}`,
        );
      }
    },
  );
  disposables.push(stopServerCommand);

  // Register restart server command
  const restartServerCommand = commands.registerCommand(
    "groovy.restartServer",
    async () => {
      await restartClient();
    },
  );
  disposables.push(restartServerCommand);

  // Register show version command
  const showVersionCommand = commands.registerCommand(
    "groovy.showVersion",
    async () => {
      if (!(await requestInitialStart())) return;
      const client = getClient();
      if (!client) {
        window.showErrorMessage("Groovy Language Server is not running");
        return;
      }

      try {
        const serverVersion = await resolveClientServerVersion(client);

        window.showInformationMessage(
          `Groovy Language Server: ${serverVersion || "Unknown version"}`,
          "OK",
        );
      } catch (error) {
        console.error("Failed to get server version:", error);
        window.showErrorMessage(
          `Failed to get server version: ${error instanceof Error ? error.message : "Unknown error"}`,
        );
      }
    },
  );
  disposables.push(showVersionCommand);

  // Register check for updates command
  const checkForUpdatesCommand = commands.registerCommand(
    "groovy.checkForUpdates",
    async () => {
      if (updateService) {
        await updateService.checkNow();
      } else {
        window.showWarningMessage("Update service is not initialized");
      }
    },
  );
  disposables.push(checkForUpdatesCommand);

  // Register report issue command
  const reportIssueCommand = commands.registerCommand(
    "groovy.reportIssue",
    async () => {
      // Gather system information
      const extensionVersion =
        context.extension?.packageJSON?.version || "unknown";

      // Get server version from LSP initialize serverInfo (or legacy command fallback)
      let serverVersion = "unknown";
      try {
        const client = getClient();
        if (client) {
          serverVersion =
            (await resolveClientServerVersion(client)) ?? "unknown";
        }
      } catch (error) {
        // Fall back to unknown
        console.error(
          "Failed to retrieve server version for bug report:",
          error,
        );
      }

      // Build system info
      const info = {
        extensionVersion,
        serverVersion,
        vscodeVersion: version,
        osInfo: `${process.platform} ${process.arch}`,
      };

      // Build issue body
      const issueBody = buildIssueBody(info);
      const encodedBody = encodeURIComponent(issueBody);

      // Open GitHub issue with pre-filled body
      const url = `https://github.com/albertocavalcante/gvy/issues/new?body=${encodedBody}`;
      await commands.executeCommand("vscode.open", Uri.parse(url));
    },
  );
  disposables.push(reportIssueCommand);

  // Register log level commands
  const toggleDebugLogsCommand = commands.registerCommand(
    "groovy.toggleDebugLogs",
    async () => {
      await toggleDebugLogs();
    },
  );
  disposables.push(toggleDebugLogsCommand);

  const setLogLevelCommand = commands.registerCommand(
    "groovy.setLogLevel",
    async () => {
      await selectLogLevel();
    },
  );
  disposables.push(setLogLevelCommand);

  // Register retry dependency resolution command
  const retryDependencyResolutionCommand = commands.registerCommand(
    RETRY_DEPENDENCY_RESOLUTION,
    async () => {
      // NOTE: the server has no command to re-resolve dependencies (an
      // unknown workspace/executeCommand now fails with InvalidParams; it
      // used to return null, which read as success). It resolves them
      // during startup, so (re)start it instead; this also covers a server
      // that is not running.
      await window.withProgress(
        {
          location: ProgressLocation.Notification,
          title: "Restarting the server to retry dependency resolution...",
          cancellable: false,
        },
        () => restartClient(),
      );
    },
  );
  disposables.push(retryDependencyResolutionCommand);

  // Register validated hover navigation and position-bound provider commands (internal)
  const locationCommandDeps = {
    workspace,
    window,
    commands,
    Uri,
    Position,
    Selection,
    Location,
  };
  const navigateToLocationCommand = commands.registerCommand(
    NAVIGATE_TO_LOCATION_COMMAND,
    async (args: unknown) =>
      executeNavigateToLocation(args, locationCommandDeps),
  );
  disposables.push(navigateToLocationCommand);

  const navigateToTypeDefinitionCommand = commands.registerCommand(
    NAVIGATE_TO_TYPE_DEFINITION_COMMAND,
    async (args: unknown) =>
      executeNavigateToLocation(args, locationCommandDeps),
  );
  disposables.push(navigateToTypeDefinitionCommand);

  const navigateToSuperMethodCommand = commands.registerCommand(
    NAVIGATE_TO_SUPER_METHOD_COMMAND,
    async (args: unknown) =>
      executeNavigateToLocation(args, locationCommandDeps),
  );
  disposables.push(navigateToSuperMethodCommand);

  const findImplementationsAtLocationCommand = commands.registerCommand(
    FIND_IMPLEMENTATIONS_AT_LOCATION_COMMAND,
    async (args: unknown) =>
      executeFindImplementationsAtLocation(args, locationCommandDeps),
  );
  disposables.push(findImplementationsAtLocationCommand);

  const findReferencesAtLocationCommand = commands.registerCommand(
    FIND_REFERENCES_AT_LOCATION_COMMAND,
    async (args: unknown) =>
      executeFindReferencesAtLocation(args, locationCommandDeps),
  );
  disposables.push(findReferencesAtLocationCommand);

  // Register expression type inspection command (literal kept for manifest.test.ts regex check)
  const showExpressionTypeCommand = commands.registerCommand(
    "groovy.showExpressionType" satisfies typeof SHOW_EXPRESSION_TYPE_COMMAND,
    async () =>
      executeShowExpressionType({
        window,
        getClient,
        requestInitialStart,
        createCancellationTokenSource: () => new CancellationTokenSource(),
      }),
  );
  disposables.push(showExpressionTypeCommand);

  // Register docked documentation panel command (literal kept for manifest.test.ts regex check)
  const showDocsPanelCommand = commands.registerCommand(
    "groovy.showDocsPanel" satisfies typeof SHOW_DOCS_PANEL_COMMAND,
    async (args?: unknown) => {
      if (!docsPanelProvider) {
        return false;
      }
      return docsPanelProvider.showCommand(args);
    },
  );
  disposables.push(showDocsPanelCommand);

  // Register Java-related commands (configureJava, addFoojayResolver)
  registerJavaCommands(context);

  // Add all disposables to context subscriptions
  context.subscriptions.push(...disposables);

  return disposables;
}

/**
 * Initializes the update service with the installed server version (read at
 * every check).
 */
export function initializeUpdateService(
  context: ExtensionContext,
  currentVersion: string | (() => string),
): UpdateService {
  updateService = new UpdateService(currentVersion, context.globalState);
  return updateService;
}

/**
 * Gets the update service instance.
 */
export function getUpdateService(): UpdateService | null {
  return updateService;
}
