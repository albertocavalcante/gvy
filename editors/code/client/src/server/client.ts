// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { AnalysisUi } from "../analysis/ui";
import * as fs from "fs";
import * as os from "os";
import * as vscode from "vscode";
import { workspace, ExtensionContext, window, commands } from "vscode";
import {
  CloseAction,
  CloseHandlerResult,
  ErrorHandler,
  LanguageClient,
  LanguageClientOptions,
  ServerOptions,
  State,
} from "vscode-languageclient/node";
import {
  type DocumentSymbolParams,
  DocumentSymbolRequest,
  LSPErrorCodes,
  ResponseError,
} from "vscode-languageserver-protocol";
import {
  validateJava,
  showJavaError,
  getJavaExecutable,
} from "../java/validator";
import { expandLeadingTilde } from "../java/pathResolver";
import { setClient, getStatusBarManager } from "../ui/statusBar";
import { getConfiguration } from "../configuration/settings";
import { buildJavaArgs } from "./launchArgs";
import { toProtocolUri } from "./uri";
import { serverEnvironment } from "./serverEnvironment";
import {
  resolveGlobList,
  resolveSettingPath,
} from "../configuration/workspacePaths";
import {
  BackgroundStartup,
  type BackgroundState,
  onGroovyStatus,
  SymbolStartup,
} from "./serverStatus";
import { ServerResolver } from "../services/ServerResolver";
import { pipeServerStderr, pipeServerStdout } from "./stderrRouter";
import {
  ClientDiagnosticSink,
  DiagnosticContext,
} from "../utils/clientDiagnostics";
import {
  buildGroovyHoverClientCapabilities,
  createHoverMiddleware,
  type HoverFeatureSettings,
} from "../features/hover/hoverTrust";

/**
 * Jenkins shared library configuration
 */
interface JenkinsSharedLibrary {
  name: string;
  jar: string;
  sourcesJar?: string;
}

/**
 * LSP Server initialization options.
 *
 * The Groovy LSP expects a flat map of string keys to values (not a nested object).
 * See groovy-lsp `ServerConfiguration.fromMap(...)` / `JenkinsConfiguration.fromMap(...)`.
 */
type LspInitializationOptions = Record<string, unknown>;

// `**/Jenkinsfile` matches the extensionless pipeline file, which
// `*.Jenkinsfile` alone never did.
const GROOVY_FILE_EVENTS_GLOB =
  "{**/*.{groovy,gvy,gy,gsh,gradle,Jenkinsfile},**/Jenkinsfile}";

let client: LanguageClient | undefined;
let symbolStartup: SymbolStartup | undefined;
let backgroundStartup: BackgroundStartup | undefined;
let context: ExtensionContext | undefined;
let diagnostics: ClientDiagnosticSink | undefined;

function reportDiagnostic(context: DiagnosticContext, error: unknown): void {
  try {
    try {
      if (error instanceof Error && error.name === "CancellationError") return;
    } catch {
      // A hostile unknown value still deserves a fixed fallback record.
    }
    diagnostics?.error(context, error);
  } catch {
    // Reporting cannot replace lifecycle errors or break cleanup.
  }
}

function errorMessage(error: unknown): string {
  try {
    return error instanceof Error && typeof error.message === "string"
      ? error.message
      : "Unknown error";
  } catch {
    return "Unknown error";
  }
}
/** Server log channel, remembered so restarts keep writing to the same one. */
let serverOutputChannel: vscode.LogOutputChannel | undefined;
/** Created lazily once; recreating it on every start leaked channels. */
let traceOutputChannel: vscode.LogOutputChannel | undefined;
/** Resources owned by the current client instance (e.g. its file watcher). */
let clientResources: vscode.Disposable[] = [];
/**
 * Start/stop/restart are serialized: vscode-languageclient cannot stop a
 * client that is still starting, so overlapping calls used to orphan a JVM.
 */
let lifecycle: Promise<unknown> = Promise.resolve();

const startedListeners = new Set<() => void | PromiseLike<void>>();

/**
 * Registers a callback that runs after each successful protocol (re)start.
 */
export function onClientStarted(
  listener: () => void | PromiseLike<void>,
): vscode.Disposable {
  startedListeners.add(listener);
  return { dispose: () => startedListeners.delete(listener) };
}

const backgroundListeners = new Set<(state: BackgroundState) => void>();
let backgroundState: BackgroundState = "disconnected";

/** Replay the current state even when groovy/status arrived before registration. */
export function onClientBackgroundState(
  listener: (state: BackgroundState) => void,
): vscode.Disposable {
  backgroundListeners.add(listener);
  listener(backgroundState);
  return { dispose: () => backgroundListeners.delete(listener) };
}

function publishBackgroundState(state: BackgroundState): void {
  if (backgroundState === state) return;
  backgroundState = state;
  for (const listener of backgroundListeners) {
    try {
      listener(state);
    } catch (error) {
      reportDiagnostic("listener", error);
    }
  }
}

/**
 * Error handler that defers to the client's default (restart a crashed server
 * a few times) until the client is abandoned, after which the closed
 * connection must not respawn the server we just killed.
 */
function isThenable<T>(value: T | PromiseLike<T>): value is PromiseLike<T> {
  return typeof (value as PromiseLike<T> | null)?.then === "function";
}

function abandonableErrorHandler(
  fallback: () => ErrorHandler,
  isAbandoned: () => boolean,
  beforeRestart: () => void = () => undefined,
): ErrorHandler {
  return {
    error: (error, message, count) => fallback().error(error, message, count),
    closed: () => {
      if (isAbandoned()) {
        return { action: CloseAction.DoNotRestart, handled: true };
      }
      const refresh = (result: CloseHandlerResult): CloseHandlerResult => {
        if (result.action === CloseAction.Restart) {
          beforeRestart();
        }
        return result;
      };
      const result = fallback().closed();
      return isThenable(result)
        ? Promise.resolve(result).then(refresh)
        : refresh(result);
    },
  };
}

/**
 * Resolves with `start`, or rejects after `seconds` (0 disables the limit).
 * vscode-languageclient cannot stop a client that is still starting, so
 * without a limit a server that never answers `initialize` would hold the
 * serialized lifecycle, and with it Stop and Restart, forever.
 */
function withStartTimeout(
  start: Promise<void>,
  seconds: number,
): Promise<void> {
  if (!(seconds > 0)) {
    return start;
  }
  let timer: ReturnType<typeof setTimeout> | undefined;
  const timeout = new Promise<never>((_, reject) => {
    timer = setTimeout(
      () =>
        reject(
          new Error(
            `Server did not start within ${seconds} seconds (groovy.server.startTimeoutSeconds)`,
          ),
        ),
      seconds * 1000,
    );
  });
  return Promise.race([start, timeout]).finally(() => clearTimeout(timer));
}

const LATE_SPAWN_POLL_MS = 250;
const LATE_SPAWN_POLL_LIMIT = 120; // 30 s

/**
 * Ends a client whose start timed out. stop() refuses a starting client, so
 * its JVM is killed directly and the closed connection fails the start. The
 * JVM may not exist yet (the client spawns it after resolving its working
 * directory), so a late spawn is killed when it appears, and a start that
 * still completes is stopped.
 */
function abandonStartingClient(
  target: LanguageClient,
  starting: Promise<void>,
): void {
  starting.then(
    () => target.stop().catch(() => undefined),
    () => undefined,
  );
  let polls = 0;
  const killWhenSpawned = () => {
    const proc = target.serverProcess;
    if (proc) {
      proc.kill();
    } else if (
      target.state === State.Starting &&
      ++polls < LATE_SPAWN_POLL_LIMIT
    ) {
      setTimeout(killWhenSpawned, LATE_SPAWN_POLL_MS).unref?.();
    }
  };
  killWhenSpawned();
}

function serialize<T>(operation: () => Promise<T>): Promise<T> {
  const result = lifecycle.then(operation, operation);
  lifecycle = result.catch(() => undefined);
  return result;
}

let testDebugSupported = false;

export function setTestDebugSupported(supported: boolean): void {
  testDebugSupported = supported;
}

export function initializeClient(
  extensionContext: ExtensionContext,
  sink?: ClientDiagnosticSink,
) {
  context = extensionContext;
  diagnostics = sink;
}

/**
 * Gets the current Language Client instance
 */
export function getClient(): LanguageClient | undefined {
  return client;
}

/**
 * Gets the path to the Groovy Language Server JAR
 */
async function getServerJarPath(): Promise<string> {
  if (!context) {
    throw new Error("Extension context not initialized");
  }

  const config = getConfiguration();
  const resolver = new ServerResolver();

  const serverPath = resolveSettingPath(config.serverPath, workspaceRoot(), {
    settingName: "groovy.server.path",
  });
  if (config.serverPath?.trim() && !serverPath) {
    throw new Error(
      `groovy.server.path is the relative path '${config.serverPath}', but no workspace folder is open to resolve it against. Use an absolute path.`,
    );
  }

  try {
    return await resolver.resolve(context, { serverPath });
  } catch (error) {
    const message =
      `Groovy Language Server JAR not found.\n\n` +
      `The JAR should be automatically downloaded during extension installation. ` +
      `If you have a custom path configured, please verify it exists. ` +
      `If this error persists, please report it as an issue.`;

    window.showErrorMessage(message, "Open Issues").then((selection) => {
      if (selection === "Open Issues") {
        commands.executeCommand(
          "vscode.open",
          "https://github.com/albertocavalcante/gvy/issues",
        );
      }
    });

    throw error;
  }
}

function workspaceRoot(): string | undefined {
  return workspace.workspaceFolders?.[0]?.uri.fsPath;
}

/**
 * The server runs outside the workspace so a workspace cannot plant files
 * the JVM or its tools would pick up from the working directory.
 */
function serverWorkingDirectory(): string {
  if (!context) {
    throw new Error("Extension context not initialized");
  }
  const directory = context.globalStorageUri.fsPath;
  fs.mkdirSync(directory, { recursive: true });
  return directory;
}

function currentJavaArgs(jarPath: string, javaVersion?: number): string[] {
  const config = getConfiguration();
  return buildJavaArgs({
    jarPath,
    javaVersion,
    vmArgs: config.serverVmArgs,
    useDefaultVmArgs: config.serverVmArgsDefaults,
    enableBsp: config.bspEnabled,
    trustFromClient: true,
  });
}

/** The args array owned by one client's ServerOptions, and its inputs. */
interface LaunchArgs {
  args: string[];
  jarPath: string;
  javaVersion?: number;
}

/**
 * The languageclient re-reads the (shared) args array each time it respawns
 * a crashed server, so rebuilding it in place makes automatic restarts use
 * the current `groovy.server.vmargs` instead of the activation-time value.
 */
function refreshLaunchArgs(launch: LaunchArgs): void {
  launch.args.splice(
    0,
    launch.args.length,
    ...currentJavaArgs(launch.jarPath, launch.javaVersion),
  );
}

/**
 * Creates server options for launching the Groovy Language Server
 */
async function createServerOptions(): Promise<{
  serverOptions: ServerOptions;
  launch: LaunchArgs;
}> {
  const jarPath = await getServerJarPath();
  const javaValidation = await validateJava();

  if (!javaValidation.isValid) {
    // Non-modal notifications only settle when dismissed; do not hold the
    // start (and therefore activation) hostage to the user.
    // The start failure below owns the diagnostic, even if the notification
    // itself is rejected after this attempt has already ended.
    void showJavaError(javaValidation).catch(() => undefined);
    throw new Error(`Java validation failed: ${javaValidation.error}`);
  }

  const javaExecutable = getJavaExecutable(javaValidation.resolution);
  const cwd = serverWorkingDirectory();
  const env = serverEnvironment(process.env);

  // JVM options (defaults + user-configurable) go before -jar
  const javaVersion = javaValidation.resolution?.version;
  const args = currentJavaArgs(jarPath, javaVersion);
  const launch: LaunchArgs = { args, jarPath, javaVersion };

  // Server launch options
  const serverOptions: ServerOptions = {
    run: {
      command: javaExecutable,
      args: args,
      options: {
        env,
        cwd,
      },
    },
    debug: {
      command: javaExecutable,
      args: args,
      options: {
        env,
        cwd,
      },
    },
  };

  return { serverOptions, launch };
}

/** Resolves relative library jar paths against the workspace folder. */
function resolveSharedLibraries(
  libraries: JenkinsSharedLibrary[],
): JenkinsSharedLibrary[] {
  if (!Array.isArray(libraries)) return libraries;
  const root = workspaceRoot();
  const settingName = "groovy.jenkins.sharedLibraries";
  return libraries.map((library) => {
    if (!library || typeof library !== "object") return library;
    const resolved = { ...library };
    if (typeof library.jar === "string") {
      resolved.jar =
        resolveSettingPath(library.jar, root, { settingName }) ?? library.jar;
    }
    if (typeof library.sourcesJar === "string") {
      resolved.sourcesJar =
        resolveSettingPath(library.sourcesJar, root, { settingName }) ??
        library.sourcesJar;
    }
    return resolved;
  });
}

/**
 * Builds a flat settings map for the Groovy LSP server.
 *
 * Note: VS Code settings are namespaced under `groovy.*`, but the Groovy LSP uses:
 * - `groovy.*` keys for core server settings
 * - `jenkins.*` keys for Jenkins configuration
 */
export function buildServerSettingsMap(): Record<string, unknown> {
  const config = workspace.getConfiguration("groovy");

  const settings: Record<string, unknown> = {
    "groovy.server.maxNumberOfProblems": config.get<number>(
      "server.maxNumberOfProblems",
      100,
    ),
    "groovy.server.logLevel": config.get<string>("server.logLevel", "info"),
    "groovy.trace.server": config.get<"off" | "messages" | "verbose">(
      "trace.server",
      "off",
    ),

    "groovy.compilation.mode": config.get<"workspace" | "single-file">(
      "compilation.mode",
      "workspace",
    ),
    "groovy.compilation.incrementalThreshold": config.get<number>(
      "compilation.incrementalThreshold",
      50,
    ),
    "groovy.compilation.maxWorkspaceFiles": config.get<number>(
      "compilation.maxWorkspaceFiles",
      500,
    ),
    "groovy.compilation.cacheMaxEntries": config.get<number>(
      "compilation.cacheMaxEntries",
      300,
    ),

    "groovy.codenarc.enabled": config.get<boolean>("codenarc.enabled", true),
    "groovy.codenarc.autoDetect": config.get<boolean>(
      "codenarc.autoDetect",
      true,
    ),
    "groovy.format.enable": config.get<boolean>("format.enable", true),

    "groovy.hover.enabled": config.get<boolean>("hover.enabled", true),
    "groovy.hover.showFullyQualifiedNames": config.get<
      "breadcrumb" | "always" | "never"
    >("hover.showFullyQualifiedNames", "breadcrumb"),
    "groovy.hover.showModifiers": config.get<"minimal" | "all" | "none">(
      "hover.showModifiers",
      "minimal",
    ),
    "groovy.hover.showAnnotations": config.get<boolean>(
      "hover.showAnnotations",
      true,
    ),
    "groovy.hover.showInferredTypes": config.get<boolean>(
      "hover.showInferredTypes",
      true,
    ),
    "groovy.hover.showOverloadCount": config.get<boolean>(
      "hover.showOverloadCount",
      true,
    ),
    "groovy.hover.maxSubstitutionLength": config.get<number>(
      "hover.maxSubstitutionLength",
      28,
    ),
    "groovy.hover.evaluateConstants": config.get<boolean>(
      "hover.evaluateConstants",
      true,
    ),
    "groovy.hover.showAstTransformDetails": config.get<boolean>(
      "hover.showAstTransformDetails",
      true,
    ),
    "groovy.hover.literals": config.get<"contextual" | "all" | "off">(
      "hover.literals",
      "contextual",
    ),
    "groovy.hover.maxDocumentationLines": config.get<number>(
      "hover.maxDocumentationLines",
      6,
    ),
    "groovy.hover.themeColors.enable": config.get<boolean>(
      "hover.themeColors.enable",
      true,
    ),
    "groovy.hover.actions.enable": config.get<boolean>(
      "hover.actions.enable",
      true,
    ),
    "groovy.hover.actions.run.enable": config.get<boolean>(
      "hover.actions.run.enable",
      true,
    ),
    "groovy.hover.actions.gotoTypeDef.enable": config.get<boolean>(
      "hover.actions.gotoTypeDef.enable",
      true,
    ),
    "groovy.hover.actions.superMethod.enable": config.get<boolean>(
      "hover.actions.superMethod.enable",
      true,
    ),
    "groovy.hover.actions.implementations.enable": config.get<boolean>(
      "hover.actions.implementations.enable",
      true,
    ),
    "groovy.hover.actions.references.enable": config.get<boolean>(
      "hover.actions.references.enable",
      true,
    ),
    "groovy.hover.actions.showAst.enable": config.get<boolean>(
      "hover.actions.showAst.enable",
      false,
    ),

    // VS Code supplies the manifest default; the server applies the same default if this is absent.
    "jenkins.filePatterns": config.get<string[]>("jenkins.filePatterns"),
    "jenkins.sharedLibraries": resolveSharedLibraries(
      config.get<JenkinsSharedLibrary[]>("jenkins.sharedLibraries", []),
    ),
    // The server opens these relative to its own directory.
    "jenkins.gdslPaths": resolveGlobList(
      config.get<string[]>("jenkins.gdslPaths", []),
      workspaceRoot(),
      "groovy.jenkins.gdslPaths",
    ),
    "jenkins.gdslExecution.enabled": config.get<boolean>(
      "jenkins.gdslExecution.enabled",
      false,
    ),
    "jenkins.plugins": config.get<string[]>("jenkins.plugins", []),
    "jenkins.includeDefaultPlugins": config.get<boolean>(
      "jenkins.includeDefaultPlugins",
      true,
    ),

    "groovy.gradle.buildStrategy": config.get<"auto" | "gradle" | "maven">(
      "gradle.buildStrategy",
      "auto",
    ),
    "groovy.gradle.targetClasspaths.enabled": config.get<boolean>(
      "gradle.targetClasspaths.enabled",
      false,
    ),
    "groovy.gradle.daemon.idleTimeoutMinutes": config.get<number>(
      "gradle.daemon.idleTimeoutMinutes",
      10,
    ),
  };

  const root = workspaceRoot();
  // The server resolves groovy.codenarc.propertiesFile (relative and file:
  // URIs) and jenkins.pluginsTxtPath against its workspace root, so they are
  // forwarded unchanged. groovy.java.home is client-resolved from
  // groovy.project.javaHome (falling back to deprecated groovy.java.home;
  // groovy.languageServer.javaHome selects the server JVM, not the project JDK).
  const configuredProjectJavaHome = config.get<string>("project.javaHome");
  const hasProjectJavaHome =
    typeof configuredProjectJavaHome === "string" &&
    configuredProjectJavaHome.trim().length > 0;
  const rawJavaHome = hasProjectJavaHome
    ? configuredProjectJavaHome
    : config.get<string>("java.home");
  const javaHomeSettingName = hasProjectJavaHome
    ? "groovy.project.javaHome"
    : "groovy.java.home";
  const expandedJavaHome =
    typeof rawJavaHome === "string"
      ? expandLeadingTilde(rawJavaHome.trim(), os.homedir())
      : undefined;
  const javaHome = resolveSettingPath(expandedJavaHome, root, {
    settingName: javaHomeSettingName,
  });
  if (javaHome) settings["groovy.java.home"] = javaHome;
  for (const [key, setting] of [
    ["groovy.codenarc.propertiesFile", "codenarc.propertiesFile"],
    ["jenkins.pluginsTxtPath", "jenkins.pluginsTxtPath"],
  ] as const) {
    const value = config.get<string>(setting);
    settings[key] =
      typeof value === "string" && value.trim().length > 0 ? value : null;
  }

  return settings;
}

/**
 * Current workspace execution authority for the trust protocol.
 *
 * Grants build execution only when VS Code trusts the workspace and a
 * workspace folder is open; anything else denies execution.
 */
export function currentExecutionAuthority(): "granted" | "denied" {
  return workspace.isTrusted === true && Boolean(workspaceRoot())
    ? "granted"
    : "denied";
}

/**
 * Builds initialization options from workspace configuration
 */
function buildInitializationOptions(
  executionAuthority: "granted" | "denied" = currentExecutionAuthority(),
): LspInitializationOptions {
  return {
    ...buildServerSettingsMap(),
    authority: {
      execution: executionAuthority,
    },
  };
}

/**
 * The trace channel always exists so tracing can be turned on at runtime:
 * vscode-languageclient traces when this channel's log level is Trace, with
 * the verbosity from `groovy.trace.server`.
 */
function getTraceOutputChannel(): vscode.LogOutputChannel {
  if (!traceOutputChannel) {
    traceOutputChannel = window.createOutputChannel(
      "Groovy Language Server Trace",
      { log: true },
    );
    context?.subscriptions.push(traceOutputChannel);
  }
  return traceOutputChannel;
}

function getHoverFeatureSettings(): HoverFeatureSettings {
  const config = workspace.getConfiguration("groovy");
  return {
    enabled: config.get<boolean>("hover.enabled", true),
    themeColors: config.get<boolean>("hover.themeColors.enable", true),
    selectionRange: config.get<boolean>("hover.selectionRange.enable", true),
    actionsEnabled: config.get<boolean>("hover.actions.enable", true),
    runActionsEnabled: config.get<boolean>("hover.actions.run.enable", true),
    testDebugSupported,
    gotoTypeDefEnabled: config.get<boolean>(
      "hover.actions.gotoTypeDef.enable",
      true,
    ),
    superMethodEnabled: config.get<boolean>(
      "hover.actions.superMethod.enable",
      true,
    ),
    implementationsEnabled: config.get<boolean>(
      "hover.actions.implementations.enable",
      true,
    ),
    referencesEnabled: config.get<boolean>(
      "hover.actions.references.enable",
      true,
    ),
    showAstEnabled: config.get<boolean>("hover.actions.showAst.enable", false),
  };
}

function createClientOptions(
  fileWatcher: vscode.FileSystemWatcher,
  isCurrentClient: () => boolean,
  startup: SymbolStartup,
  executionAuthority: "granted" | "denied",
  outputChannel?: vscode.LogOutputChannel,
): LanguageClientOptions {
  const pendingSessions = new Map<string, string[]>();
  const symbolRequests = new WeakMap<
    vscode.CancellationToken,
    { uri: string; token: vscode.CancellationToken; isCurrent: () => boolean }
  >();
  const provideHover = createHoverMiddleware({
    getClient: () => client,
    getHoverSettings: getHoverFeatureSettings,
    getActiveTextEditor: () => window.activeTextEditor,
    factories: {
      createMarkdownString: (value) => new vscode.MarkdownString(value),
      createRange: (startLine, startCharacter, endLine, endCharacter) =>
        new vscode.Range(startLine, startCharacter, endLine, endCharacter),
      createHover: (contents, range) => new vscode.Hover(contents, range),
    },
  });
  const clientOptions: LanguageClientOptions = {
    // Register the server for Groovy and Jenkinsfile documents
    documentSelector: [
      { scheme: "file", language: "groovy" },
      { scheme: "file", language: "jenkinsfile" },
      { scheme: "untitled", language: "groovy" },
      { scheme: "untitled", language: "jenkinsfile" },
    ],
    synchronize: {
      // Notify the server about file changes to Groovy files in the workspace
      fileEvents: fileWatcher,
    },
    initializationOptions: buildInitializationOptions(executionAuthority),
    middleware: {
      provideHover,
      // TODO(#3032): Gate resolved debug lenses if the server adds lazy CodeLens resolution.
      provideCodeLenses: async (document, token, next) => {
        const lenses = await next(document, token);
        if (!lenses || testDebugSupported) {
          return lenses;
        }
        return lenses.filter(
          (lens) => lens.command?.command !== "groovy.test.debug",
        );
      },
      provideDocumentSymbols: async (document, token, next) => {
        const version = document.version;
        const sameConnection = startup.captureConnection();
        const isCurrent = () =>
          sameConnection() &&
          isCurrentClient() &&
          !token.isCancellationRequested &&
          !document.isClosed &&
          document.version === version &&
          workspace.textDocuments.includes(document);
        // The SDK awaits document sync before invoking transport middleware.
        // It passes this token through unchanged, even for concurrent requests.
        const requestToken: vscode.CancellationToken = {
          get isCancellationRequested() {
            return token.isCancellationRequested;
          },
          get onCancellationRequested() {
            return token.onCancellationRequested;
          },
        };
        symbolRequests.set(requestToken, {
          uri: toProtocolUri(document.uri.toString()),
          token,
          isCurrent,
        });
        try {
          const result = await next(document, requestToken);
          return isCurrent() ? result : null;
        } finally {
          symbolRequests.delete(requestToken);
        }
      },
      sendRequest: async (type, params, token, next) => {
        const method = typeof type === "string" ? type : type.method;
        if (method !== DocumentSymbolRequest.method)
          return next(type, params, token);
        const request = token && symbolRequests.get(token);
        const uri = (params as DocumentSymbolParams | undefined)?.textDocument
          ?.uri;
        if (!request || request.uri !== uri) return next(type, params, token);
        try {
          return await next(type, params, request.token);
        } catch (error) {
          // The SDK turns ContentModified into an empty outline. Give the same
          // open document one new server request before that result is cached.
          if (
            !(error instanceof ResponseError) ||
            error.code !== LSPErrorCodes.ContentModified ||
            !request.isCurrent()
          ) {
            throw error;
          }
          const result = await startup.retry(
            workspace,
            request.token,
            request.isCurrent,
            error,
            () => next(type, params, request.token),
          );
          if (!request.isCurrent()) throw error;
          return result;
        }
      },
      didOpen: (document, next) => {
        const experimental = client?.initializeResult?.capabilities
          ?.experimental as { groovyDocumentAnalysis?: unknown } | undefined;
        let queued: { uri: string; sessionId: string } | undefined;
        if (experimental?.groovyDocumentAnalysis === true) {
          const sessionId = analysisUi?.beginSession(document);
          if (sessionId) {
            const uri = toProtocolUri(document.uri.toString());
            const queue = pendingSessions.get(uri) ?? [];
            queue.push(sessionId);
            pendingSessions.set(uri, queue);
            queued = { uri, sessionId };
          }
        }
        return next(document).catch((error: unknown) => {
          if (queued) {
            const queue = pendingSessions.get(queued.uri);
            const index = queue?.indexOf(queued.sessionId) ?? -1;
            if (queue && index >= 0) queue.splice(index, 1);
            if (queue?.length === 0) pendingSessions.delete(queued.uri);
          }
          throw error;
        });
      },
      sendNotification: (type, next, params) => {
        const method = typeof type === "string" ? type : type.method;
        if (method !== "textDocument/didOpen") return next(type, params);
        const uri = (params as { textDocument?: { uri?: unknown } } | undefined)
          ?.textDocument?.uri;
        if (typeof uri !== "string") {
          pendingSessions.clear();
          return next(type, params);
        }
        const queue = pendingSessions.get(uri);
        const sessionId = queue?.shift();
        if (queue?.length === 0) pendingSessions.delete(uri);
        if (!sessionId) return next(type, params);
        const sendSession = next as (
          method: string,
          payload: { uri: string; sessionId: string },
        ) => Promise<void>;
        const session = sendSession("groovy/documentAnalysisSession", {
          uri,
          sessionId,
        });
        const opened = next(type, params);
        return Promise.all([session, opened]).then(() => {});
      },
    },
    outputChannel: outputChannel,
    outputChannelName: outputChannel ? undefined : "Groovy Language Server",
    // Keep the server's own log severity: the default logs all stderr as errors.
    stdioOptions: {
      stdout: (input, channel) => pipeServerStdout(input, channel),
      stderr: (input, channel) => pipeServerStderr(input, channel),
    },
    traceOutputChannel: getTraceOutputChannel(),
    // URI converters for Windows compatibility
    uriConverters: {
      code2Protocol: (value) => toProtocolUri(value.toString()),
      protocol2Code: (value) => vscode.Uri.parse(value),
    },
  };

  return clientOptions;
}

/**
 * Starts the Language Client. The output channel, once given, is reused by
 * later restarts.
 */
export function startClient(
  outputChannel?: vscode.LogOutputChannel,
): Promise<void> {
  if (outputChannel) {
    serverOutputChannel = outputChannel;
  }
  return serialize(doStart);
}

/**
 * Stops the Language Client
 */
export function stopClient(): Promise<void> {
  return serialize(doStop);
}

/**
 * Restarts the Language Client
 */
export async function restartClient(): Promise<void> {
  try {
    await serialize(async () => {
      await doStop();
      await doStart();
    });
    window.showInformationMessage(
      "Groovy Language Server restarted successfully",
    );
  } catch (error) {
    const message = `Failed to restart Groovy Language Server: ${errorMessage(error)}`;
    window.showErrorMessage(message);
  }
}

async function doStart(): Promise<void> {
  if (client?.isRunning()) {
    return;
  }
  try {
    await doStop();
    const fileWatcher = workspace.createFileSystemWatcher(
      GROOVY_FILE_EVENTS_GLOB,
    );
    clientResources.push(fileWatcher);
    const { serverOptions, launch } = await createServerOptions();
    const startup = new SymbolStartup();
    symbolStartup = startup;
    let lastSentAuthority = currentExecutionAuthority();
    const clientOptions = createClientOptions(
      fileWatcher,
      () => client === created && created.isRunning(),
      startup,
      lastSentAuthority,
      serverOutputChannel,
    );
    let abandoned = false;
    let defaultErrorHandler: ErrorHandler | undefined;
    clientOptions.errorHandler = abandonableErrorHandler(
      () => (defaultErrorHandler ??= created.createDefaultErrorHandler()),
      () => abandoned,
      () => {
        refreshLaunchArgs(launch);
        lastSentAuthority = currentExecutionAuthority();
        clientOptions.initializationOptions =
          buildInitializationOptions(lastSentAuthority);
      },
    );

    // The id is the configuration section the client reads
    // `<id>.trace.server` from, so it must be "groovy".
    const created = new LanguageClient(
      "groovy",
      "Groovy Language Server",
      serverOptions,
      clientOptions,
    );
    client = created;
    const background = new BackgroundStartup((state) => {
      if (client === created) publishBackgroundState(state);
    });
    backgroundStartup = background;
    clientResources.push(
      onGroovyStatus(created, (status) => {
        if (client !== created) return;
        startup.observe(status);
        background.observe(status);
      }),
    );
    const sendCurrentAuthority = () => {
      if (client !== created || !created.isRunning()) return;
      const next = currentExecutionAuthority();
      if (next === lastSentAuthority) return;
      lastSentAuthority = next;
      void created
        .sendNotification("gvy/authorityChanged", { execution: next })
        .catch((error: unknown) => {
          reportDiagnostic("listener", error);
        });
    };
    clientResources.push(
      created.onDidChangeState(({ newState }) => {
        if (client !== created) return;
        if (newState === State.Running) {
          background.start();
          sendCurrentAuthority();
        } else {
          startup.retireConnection();
          background.retireConnection();
        }
      }),
    );
    created.registerFeature({
      fillClientCapabilities: (capabilities) => {
        capabilities.experimental = {
          ...capabilities.experimental,
          groovyDocumentAnalysis: true,
          groovyHover: buildGroovyHoverClientCapabilities(),
        };
      },
      initialize: () => {},
      getState: () => ({ kind: "static" }),
      clear: () => {},
    });
    analysisUi?.setClient(created);

    // Update status bar with new client
    setClient(client);
    if (serverOutputChannel) {
      getStatusBarManager()?.setOutputChannel(serverOutputChannel);
    }

    if (typeof workspace.onDidGrantWorkspaceTrust === "function") {
      clientResources.push(
        workspace.onDidGrantWorkspaceTrust(sendCurrentAuthority),
      );
    }

    const starting = created.start();
    try {
      await withStartTimeout(starting, getConfiguration().startTimeoutSeconds);
    } catch (error) {
      if (created.state === State.Starting) {
        abandoned = true;
        abandonStartingClient(created, starting);
      }
      throw error;
    }
    if (created.isRunning()) {
      background.start();
      sendCurrentAuthority();
    }
    const version = created.initializeResult?.serverInfo?.version;
    if (version) {
      getStatusBarManager()?.setServerVersion(version);
    }
    startedListeners.forEach((listener) => {
      try {
        const result = listener();
        if (result) {
          void Promise.resolve(result).catch((error: unknown) => {
            if (client === created && created.isRunning()) {
              reportDiagnostic("listener", error);
            }
          });
        }
      } catch (error) {
        reportDiagnostic("listener", error);
      }
    });
  } catch (error) {
    const message = `Failed to start Groovy Language Server: ${errorMessage(error)}`;
    reportDiagnostic("start", error);
    try {
      void Promise.resolve(window.showErrorMessage(message)).catch(
        () => undefined,
      );
    } catch {
      // The notification must not replace the startup failure.
    }
    try {
      await doStop();
      getStatusBarManager()?.showStartFailure();
    } catch (cleanupError) {
      reportDiagnostic("stop", cleanupError);
    }
    throw error;
  }
}

let analysisUi: AnalysisUi | undefined;
export function setAnalysisUi(ui: AnalysisUi): void {
  analysisUi = ui;
}

async function doStop(): Promise<void> {
  analysisUi?.setClient(undefined);
  const current = client;
  client = undefined;
  symbolStartup?.retireConnection();
  symbolStartup = undefined;
  backgroundStartup?.retireConnection();
  backgroundStartup = undefined;
  publishBackgroundState("disconnected");
  const resources = clientResources;
  clientResources = [];
  try {
    setClient(undefined);
    if (current) {
      // Also stop clients that are not Running (start failed after the
      // JVM spawned): the node client kills its server process in
      // stop() even when the protocol shutdown itself throws.
      const wasRunning = current.isRunning();
      await current.stop().catch((error: unknown) => {
        if (current.isRunning()) {
          throw error;
        }
        if (wasRunning) reportDiagnostic("stop", error);
      });
    }
  } catch (error) {
    reportDiagnostic("stop", error);
  } finally {
    resources.forEach((resource) => {
      try {
        resource.dispose();
      } catch (error) {
        reportDiagnostic("stop", error);
      }
    });
  }
}
