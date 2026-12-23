// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import {
  createStatusItem,
  type Status,
  type StatusAction,
} from "basevsc/status";
import * as vscode from "vscode";
import { onGroovyStatus } from "../server/serverStatus";
import {
  State,
  LanguageClient,
  ProgressType,
} from "vscode-languageclient/node";
import {
  WorkDoneProgressBegin,
  WorkDoneProgressReport,
  WorkDoneProgressEnd,
} from "vscode-languageserver-protocol";
import { getLanguageStatusManager } from "./languageStatus";
import { RETRY_DEPENDENCY_RESOLUTION } from "../commands/constants";

import {
  ServerState,
  ServerHealth,
  GroovyStatusParams,
  determineStateFromStatus,
  inferStateFromMessage,
} from "./statusUtils";
import { showErrorNotification } from "./errorNotificationHandler";
import { GROOVY_DOCUMENT_SELECTOR } from "../constants";

const ITEM_ID = "groovy.serverStatus";

/** Settings values of `groovy.statusBar.clickAction` that replace the menu. */
const CLICK_COMMANDS: Readonly<Record<string, string | undefined>> = {
  logs: "groovy.openLogs",
  restart: "groovy.restartServer",
};

/** How each server state looks in the shared status bar item. */
const STATUS_KINDS: Readonly<Record<ServerState, Status["kind"]>> = {
  stopped: "stopped",
  starting: "busy",
  "resolving-deps": "busy",
  indexing: "busy",
  ready: "ready",
  degraded: "warning",
  error: "error",
};

/**
 * Translates what the server reports into the shared status bar item, which
 * owns the look, the tooltip and the menu.
 */
export class StatusBarManager implements vscode.Disposable {
  private readonly item: ReturnType<typeof createStatusItem>;
  private currentClient: LanguageClient | undefined;
  private currentState: ServerState = "stopped";
  /** Why the server is down, unless somebody stopped it. */
  private failure: string | undefined;
  private currentProgressMessage: string | undefined;
  private activeProgressCount = 0;
  private extensionVersion: string;
  private serverVersion: string = "unknown";
  private outputChannel: vscode.OutputChannel | undefined;

  // Server status notification fields (from groovy/status)
  private quiescent: boolean = true;
  private filesIndexed: number | undefined;
  private filesTotal: number | undefined;
  private serverHealth: ServerHealth = "ok";

  private clientDisposables: vscode.Disposable[] = [];

  constructor(extensionVersion: string) {
    this.extensionVersion = extensionVersion;

    this.item = createStatusItem({
      id: ITEM_ID,
      name: "Groovy",
      priority: 100,
      visible: isVisible,
      click: () =>
        CLICK_COMMANDS[groovySetting("statusBar.clickAction", "menu")],
      actions: () => statusActions(this.currentState),
    });
    this.updateView();
  }

  /**
   * Sets the output channel for "Open Logs" command
   */
  setOutputChannel(channel: vscode.OutputChannel | undefined): void {
    this.outputChannel = channel;
  }

  /**
   * Sets the Language Client and subscribes to its events
   */
  setClient(client: LanguageClient | undefined): void {
    // Clean up previous client subscriptions
    this.clientDisposables.forEach((d) => d.dispose());
    this.clientDisposables = [];

    this.currentClient = client;
    this.currentState = "stopped";
    this.failure = undefined;
    this.currentProgressMessage = undefined;
    this.activeProgressCount = 0;
    this.quiescent = true;
    this.filesIndexed = undefined;
    this.filesTotal = undefined;
    this.serverHealth = "ok";

    if (this.currentClient) {
      // Listen for state changes
      this.clientDisposables.push(
        this.currentClient.onDidChangeState((event) => {
          this.updateStateFromClient(event.newState);
          this.updateView();
        }),
      );

      // Listen for groovy/status notifications (primary status source)
      this.clientDisposables.push(
        this.setupGroovyStatusHandling(this.currentClient),
      );

      // Listen for progress notifications (fallback for generic progress)
      this.clientDisposables.push(
        this.setupProgressHandling(this.currentClient),
      );
    }

    this.updateView();
  }

  /**
   * Shows that the server did not start. Call it after the client is detached,
   * which resets the item; the next attempt clears it.
   */
  showStartFailure(): void {
    this.failure = "The server failed to start.";
    this.updateView();
  }

  /**
   * Sets up handling for groovy/status notifications.
   * This is the primary status source (replaces inference from progress messages).
   */
  private setupGroovyStatusHandling(client: LanguageClient): vscode.Disposable {
    return onGroovyStatus(client, (params) => this.handleGroovyStatus(params));
  }

  /**
   * Handles groovy/status notifications from the server.
   * Based on rust-analyzer's experimental/serverStatus pattern.
   */
  private handleGroovyStatus(params: GroovyStatusParams): void {
    // Update server health
    this.serverHealth = params.health;

    // Update quiescent state
    this.quiescent = params.quiescent;

    // Update file counts
    this.filesIndexed = params.filesIndexed;
    this.filesTotal = params.filesTotal;

    // Update message
    if (params.message) {
      this.currentProgressMessage = params.message;
    } else if (params.quiescent) {
      this.currentProgressMessage = undefined;
    }

    // Show error notification if errorDetails is present
    if (params.errorCode && params.errorDetails) {
      showErrorNotification(
        params.errorCode,
        params.errorDetails,
        this.outputChannel,
        RETRY_DEPENDENCY_RESOLUTION,
      );
    }

    // Map health + quiescent to ServerState
    this.updateStateFromStatus(params);

    this.updateView();
  }

  /**
   * Maps groovy/status health and quiescent to our ServerState
   */
  private updateStateFromStatus(params: GroovyStatusParams): void {
    this.currentState = determineStateFromStatus(params);
  }

  /**
   * Sets the server version (from LSP initialization or version command)
   */
  setServerVersion(version: string): void {
    this.serverVersion = version;
    this.updateView();
  }

  /**
   * Sets up handling for LSP progress notifications
   */
  private setupProgressHandling(client: LanguageClient): vscode.Disposable {
    type ProgressValue =
      WorkDoneProgressBegin | WorkDoneProgressReport | WorkDoneProgressEnd;
    const progressType = new ProgressType<ProgressValue>();

    return client.onProgress(progressType, "*", (value: ProgressValue) => {
      this.handleProgress(value);
    });
  }

  /**
   * Handles progress notifications from the LSP
   */
  private handleProgress(
    value: WorkDoneProgressBegin | WorkDoneProgressReport | WorkDoneProgressEnd,
  ): void {
    if (!value) return;

    const kind = value.kind;
    const message = value.message?.toLowerCase() || "";
    const title = "title" in value ? value.title?.toLowerCase() || "" : "";

    if (kind === "begin") {
      this.activeProgressCount++;
      this.currentProgressMessage =
        value.message || ("title" in value ? value.title : undefined);
      this.inferStateFromMessage(message || title);
    } else if (kind === "report") {
      this.currentProgressMessage = value.message;
      this.inferStateFromMessage(message);
    } else if (kind === "end") {
      this.activeProgressCount = Math.max(0, this.activeProgressCount - 1);

      if (this.activeProgressCount === 0) {
        this.currentProgressMessage = undefined;
        if (
          this.currentState === "resolving-deps" ||
          this.currentState === "indexing"
        ) {
          this.currentState = "ready";
        }
      }
    }

    this.updateView();
  }

  /**
   * Infers server state from progress message content.
   * @deprecated This is a fallback for servers that don't send groovy/status.
   *             New servers should use groovy/status notifications instead.
   */
  private inferStateFromMessage(message: string): void {
    const inferred = inferStateFromMessage(message, this.filesTotal);
    if (inferred) {
      this.currentState = inferred;
    }
  }

  /**
   * Maps LSP client state to our server state
   */
  private updateStateFromClient(state: State): void {
    // A wanted stop detaches the client first, so it never gets here.
    this.failure =
      state === State.Running || state === State.Starting
        ? undefined
        : "The server stopped unexpectedly.";
    switch (state) {
      case State.Running:
        if (
          this.currentState === "stopped" ||
          this.currentState === "starting"
        ) {
          this.currentState = "ready";
        }
        break;
      case State.Starting:
        this.currentState = "starting";
        this.currentProgressMessage = undefined;
        this.activeProgressCount = 0;
        break;
      default:
        this.currentState = "stopped";
        this.currentProgressMessage = undefined;
        this.activeProgressCount = 0;
    }
  }

  /**
   * Updates the status bar item view
   */
  private updateView(): void {
    this.item.set({
      kind: this.failure ? "error" : STATUS_KINDS[this.currentState],
      text: this.getStateSuffix(),
      detail: this.getDetail(),
    });

    // Also update Language Status Items
    this.syncLanguageStatus();
  }

  /**
   * Synchronizes state to Language Status Items
   */
  private syncLanguageStatus(): void {
    const langStatus = getLanguageStatusManager();
    if (langStatus) {
      langStatus.updateServerStatus(
        this.currentState,
        this.serverVersion,
        this.currentProgressMessage,
        this.filesIndexed,
        this.filesTotal,
      );
    }
  }

  /**
   * Gets the suffix for the status bar text.
   * Shows file counts during indexing if available.
   */
  private getStateSuffix(): string | undefined {
    switch (this.currentState) {
      case "resolving-deps":
        return "Deps";
      case "indexing":
        // Show file counts if available (e.g., "23/456")
        if (this.filesTotal !== undefined && this.filesTotal > 0) {
          const indexed = this.filesIndexed ?? 0;
          return `${indexed}/${this.filesTotal}`;
        }
        return "Indexing";
      case "starting":
        return "Starting";
      default:
        return undefined;
    }
  }

  /**
   * What the item's icon and text leave out: progress, activity and versions.
   * Screen readers hear these lines as one text.
   */
  private getDetail(): string {
    const activity = this.currentProgressMessage;
    const server =
      this.serverVersion === "unknown" ? "" : `, server v${this.serverVersion}`;
    return [
      this.getStateDetail(),
      activity && `Activity: ${activity}${/[.!?]$/.test(activity) ? "" : "."}`,
      `Extension v${this.extensionVersion}${server}`,
    ]
      .filter(Boolean)
      .join("\n");
  }

  /**
   * Describes a state that the shared item does not already name
   */
  private getStateDetail(): string | undefined {
    if (this.failure) return this.failure;
    switch (this.currentState) {
      case "resolving-deps":
        return "Resolving Dependencies...";
      case "indexing":
        if (this.filesTotal !== undefined && this.filesTotal > 0) {
          const indexed = this.filesIndexed ?? 0;
          const pct = Math.round((indexed / this.filesTotal) * 100);
          return `Indexing ${indexed}/${this.filesTotal} files (${pct}%).`;
        }
        return undefined;
      case "degraded":
        return "Degraded.";
      default:
        return undefined;
    }
  }

  dispose(): void {
    this.item.dispose();
    this.clientDisposables.forEach((d) => d.dispose());
  }
}

function groovySetting(key: string, defaultValue: string): string {
  return vscode.workspace.getConfiguration("groovy").get(key, defaultValue);
}

function isVisible(editor: vscode.TextEditor | undefined): boolean {
  switch (groovySetting("statusBar.show", "onGroovyFile")) {
    case "always":
      return true;
    case "never":
      return false;
    default:
      return (
        editor !== undefined &&
        vscode.languages.match(GROOVY_DOCUMENT_SELECTOR, editor.document) > 0
      );
  }
}

/** Everything the menu offers; the tooltip links the ones without `menuOnly`. */
function statusActions(state: ServerState): StatusAction[] {
  const logLevel = groovySetting("server.logLevel", "info");
  const isDebug = logLevel === "debug" || logLevel === "trace";
  const problems: StatusAction = {
    icon: "warning",
    label: "View Problems",
    description: "Show workspace problems",
    command: "workbench.action.problems.focus",
    menuOnly: true,
  };
  const start: StatusAction = {
    icon: "play",
    label: "Start Server",
    description: "Start the language server",
    command: "groovy.restartServer",
    group: "Server",
  };
  const restart: StatusAction = {
    icon: "debug-restart",
    label: "Restart Server",
    description: "Restart the language server",
    command: "groovy.restartServer",
    group: "Server",
  };
  const stop: StatusAction = {
    icon: "stop-circle",
    label: "Stop Server",
    description: "Stop the language server",
    command: "groovy.stopServer",
    group: "Server",
  };
  return [
    ...(state === "degraded" ? [problems] : []),
    {
      icon: "terminal",
      label: "Open Logs",
      description: "View server output",
      command: "groovy.openLogs",
      group: "Server",
    },
    {
      icon: "refresh",
      label: "Reload Workspace",
      description: "Refresh project structure",
      command: "groovy.gradle.refresh",
      group: "Server",
    },
    ...(state === "stopped" ? [start] : [restart, stop]),
    {
      icon: "info",
      label: "Show Version",
      description: "Show server version info",
      command: "groovy.showVersion",
      group: "Version",
      menuOnly: true,
    },
    {
      icon: "cloud-download",
      label: "Check for Updates",
      description: "Check for server updates",
      command: "groovy.checkForUpdates",
      group: "Version",
      menuOnly: true,
    },
    {
      icon: "bug",
      label: isDebug ? "Disable Debug Logging" : "Enable Debug Logging",
      description: isDebug
        ? "Return to normal logging"
        : "Quick toggle for troubleshooting",
      command: "groovy.toggleDebugLogs",
      group: "Logging",
      menuOnly: true,
    },
    {
      icon: "settings-gear",
      label: `Log Level: ${logLevel}`,
      description: "Change server log verbosity",
      command: "groovy.setLogLevel",
      group: "Logging",
      menuOnly: true,
    },
    {
      icon: "gear",
      label: "Open Settings",
      description: "Configure Groovy extension",
      command: "workbench.action.openSettings",
      arguments: ["@ext:albertocavalcante.gvy"],
      group: "Help",
      menuOnly: true,
    },
    {
      icon: "github",
      label: "Report Issue",
      description: "Report a bug or request a feature",
      command: "groovy.reportIssue",
      group: "Help",
      menuOnly: true,
    },
  ];
}

/** Opens the menu whatever a click on the item does. */
export async function showStatusMenu(): Promise<void> {
  await vscode.commands.executeCommand(`${ITEM_ID}.menu`);
}

// =============================================================================
// Legacy API (for backward compatibility)
// =============================================================================

let statusBarManager: StatusBarManager | undefined;

/**
 * Registers the status bar item (legacy API)
 */
export function registerStatusBarItem(
  client?: LanguageClient,
  extensionVersion?: string,
): vscode.Disposable {
  statusBarManager = new StatusBarManager(extensionVersion || "unknown");

  if (client) {
    statusBarManager.setClient(client);
  }

  return statusBarManager;
}

/**
 * Sets the client on the status bar manager (legacy API)
 */
export function setClient(client: LanguageClient | undefined): void {
  statusBarManager?.setClient(client);
}

/**
 * Gets the status bar manager instance
 */
export function getStatusBarManager(): StatusBarManager | undefined {
  return statusBarManager;
}
