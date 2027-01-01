// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import type * as vscode from "vscode";
import { ErrorCodes, ResponseError } from "vscode-languageserver-protocol";
import {
  GROOVY_DOCS_PANEL_VIEW_ID,
  NAVIGATE_TO_LOCATION_COMMAND,
  SHOW_DOCS_PANEL_COMMAND,
} from "../../commands/constants";
import { validateNavigateToLocationArgs } from "../../commands/navigateToLocation";
import { normalizeUriForComparison, toProtocolUri } from "../../server/uri";
import {
  buildDocsPanelHtml,
  defaultGenerateNonce,
  DOCS_PANEL_EMPTY_MESSAGE,
  escapeHtml,
  MAX_DOCS_MARKDOWN_LENGTH,
  MAX_EXTERNAL_URL_LENGTH,
  normalizeHoverPayload,
  renderDocsMarkdownToSafeHtml,
  sanitizeExternalHttpUrl,
  type DocsHistoryEntry,
  type DocsLocation,
  type DocsPanelContent,
  type DocsPanelRenderState,
  type DocsPanelViewStatus,
  type ProvenanceSpan,
  type RenderDocsMarkdownOptions,
} from "./docsPanelHtml";
import {
  GROOVY_HOVER_METHOD,
  type GroovyHoverParams,
  isCancellationOrContentModified,
  type LspRange,
  MAX_HOVER_SELECTION_LINES,
  readGroovyHoverServerCapabilities,
  validateHoverSelection,
} from "./hoverTrust";

export {
  buildDocsPanelHtml,
  DOCS_PANEL_EMPTY_MESSAGE,
  escapeHtml,
  GROOVY_DOCS_PANEL_VIEW_ID,
  MAX_DOCS_MARKDOWN_LENGTH,
  MAX_EXTERNAL_URL_LENGTH,
  normalizeHoverPayload,
  renderDocsMarkdownToSafeHtml,
  sanitizeExternalHttpUrl,
  SHOW_DOCS_PANEL_COMMAND,
};
export type {
  DocsHistoryEntry,
  DocsLocation,
  DocsPanelContent,
  DocsPanelRenderState,
  DocsPanelViewStatus,
  ProvenanceSpan,
  RenderDocsMarkdownOptions,
};

/** Maximum entries retained in the Back / Forward navigation history stack. */
export const MAX_HISTORY_ENTRIES = 50;

/** Debounce interval (ms) for cursor auto-follow updates. */
export const DOCS_PANEL_DEBOUNCE_MS = 200;

export interface DocsPanelClient {
  initializeResult?: unknown;
  isRunning?: () => boolean;
  sendRequest: (
    method: string,
    params: unknown,
    token?: vscode.CancellationToken,
  ) => Promise<unknown>;
}

export interface DocsCancellationTokenSource {
  readonly token: vscode.CancellationToken;
  cancel(): void;
  dispose(): void;
}

export interface DocsPanelDeps {
  window: Pick<
    typeof vscode.window,
    | "activeTextEditor"
    | "onDidChangeActiveTextEditor"
    | "onDidChangeTextEditorSelection"
  > & {
    showInformationMessage?: typeof vscode.window.showInformationMessage;
  };
  workspace: Pick<
    typeof vscode.workspace,
    "workspaceFolders" | "textDocuments"
  >;
  commands: Pick<typeof vscode.commands, "executeCommand">;
  env: Pick<typeof vscode.env, "openExternal">;
  Uri: Pick<typeof vscode.Uri, "parse">;
  getClient: () => DocsPanelClient | undefined;
  requestInitialStart: () => Promise<boolean>;
  createCancellationTokenSource?: () => DocsCancellationTokenSource;
  debounceMs?: number;
  generateNonce?: () => string;
  realpathSync?: (filePath: string) => string;
  platform?: NodeJS.Platform;
}

export interface ShowForLocationOptions {
  readonly selectionRange?: LspRange;
  readonly documentVersion?: number;
  readonly sourceLocation?: DocsLocation;
  /** Internal flag: true when triggered by cursor auto-follow instead of explicit user action. */
  readonly autoFollow?: boolean;
}

function isGroovyLanguage(languageId: string | undefined): boolean {
  return languageId === "groovy" || languageId === "jenkinsfile";
}

function isNonNegativeInt(value: unknown): value is number {
  return typeof value === "number" && Number.isInteger(value) && value >= 0;
}

function extractValidStartPosition(
  range: unknown,
): { line: number; character: number } | undefined {
  if (!range || typeof range !== "object") {
    return undefined;
  }
  const start = (range as { start?: { line?: unknown; character?: unknown } })
    .start;
  if (isNonNegativeInt(start?.line) && isNonNegativeInt(start?.character)) {
    return { line: start.line, character: start.character };
  }
  return undefined;
}

/**
 * Extracts the first valid target `{ uri, line, character }` from an LSP
 * `textDocument/definition` response (`Location | Location[] | LocationLink[]`).
 * Falls back to `targetRange` when `targetSelectionRange` lacks valid start coordinates.
 */
export function extractDefinitionTarget(
  raw: unknown,
): DocsLocation | undefined {
  const items = Array.isArray(raw) ? raw : raw ? [raw] : [];
  for (const item of items) {
    if (!item || typeof item !== "object") {
      continue;
    }
    const candidate = item as {
      uri?: unknown;
      range?: unknown;
      targetUri?: unknown;
      targetSelectionRange?: unknown;
      targetRange?: unknown;
    };
    if (typeof candidate.uri === "string" && candidate.uri.length > 0) {
      const start = extractValidStartPosition(candidate.range);
      if (start) {
        return {
          uri: candidate.uri,
          line: start.line,
          character: start.character,
        };
      }
    }
    if (
      typeof candidate.targetUri === "string" &&
      candidate.targetUri.length > 0
    ) {
      const start =
        extractValidStartPosition(candidate.targetSelectionRange) ??
        extractValidStartPosition(candidate.targetRange);
      if (start) {
        return {
          uri: candidate.targetUri,
          line: start.line,
          character: start.character,
        };
      }
    }
  }
  return undefined;
}

function rangesEqual(
  a: LspRange | undefined,
  b: LspRange | undefined,
): boolean {
  if (!a && !b) {
    return true;
  }
  if (!a || !b) {
    return false;
  }
  return (
    a.start.line === b.start.line &&
    a.start.character === b.start.character &&
    a.end.line === b.end.line &&
    a.end.character === b.end.character
  );
}

/**
 * Docked `WebviewViewProvider` for the Groovy Documentation panel (`groovy.docsPanel`).
 */
export class GroovyDocsPanelProvider
  implements vscode.WebviewViewProvider, vscode.Disposable
{
  public static readonly viewType = GROOVY_DOCS_PANEL_VIEW_ID;

  private readonly _deps: DocsPanelDeps;
  private readonly _debounceMs: number;
  private readonly _generateNonce: () => string;

  private _view: vscode.WebviewView | undefined;
  private _viewDisposables: vscode.Disposable[] = [];
  private _disposed = false;

  private _pinned = false;
  private _status: DocsPanelViewStatus = "empty";
  private _statusMessage: string | undefined = DOCS_PANEL_EMPTY_MESSAGE;
  private _history: DocsHistoryEntry[] = [];
  private _historyIndex = -1;

  private _generation = 0;
  private _activeTokenSource: DocsCancellationTokenSource | undefined;
  private _debounceTimer: ReturnType<typeof setTimeout> | undefined;
  private _explicitLoadInFlight = 0;
  private _pendingAutoFollowAfterExplicit = false;
  private _inFlightAutoFollow = false;
  private _suppressNextVisibilityAutoFollow = false;
  private _jumpGeneration = 0;

  constructor(deps: DocsPanelDeps) {
    this._deps = deps;
    this._debounceMs = deps.debounceMs ?? DOCS_PANEL_DEBOUNCE_MS;
    this._generateNonce = deps.generateNonce ?? defaultGenerateNonce;
  }

  public isPinned(): boolean {
    return this._pinned;
  }

  public getHistoryState(): {
    readonly entries: readonly DocsHistoryEntry[];
    readonly index: number;
    readonly canGoBack: boolean;
    readonly canGoForward: boolean;
  } {
    return {
      entries: this._history,
      index: this._historyIndex,
      canGoBack: this._canGoBack(),
      canGoForward: this._canGoForward(),
    };
  }

  public resolveWebviewView(webviewView: vscode.WebviewView): void {
    if (this._disposed) {
      return;
    }

    this._disposeViewListeners();
    this._view = webviewView;

    webviewView.webview.options = {
      enableScripts: true,
      localResourceRoots: [],
    };

    this._viewDisposables.push(
      webviewView.webview.onDidReceiveMessage((message: unknown) => {
        void this._handleWebviewMessage(message);
      }),
      webviewView.onDidChangeVisibility(() => {
        if (!this._view || this._disposed) {
          return;
        }
        if (!this._view.visible) {
          this._suppressNextVisibilityAutoFollow = false;
          this._pendingAutoFollowAfterExplicit = false;
          const wasLoading = this._status === "loading";
          this._cancelPendingWork();
          if (wasLoading) {
            this._render();
          }
          return;
        }
        if (this._suppressNextVisibilityAutoFollow) {
          this._suppressNextVisibilityAutoFollow = false;
          return;
        }
        if (this._pinned) {
          return;
        }
        if (this._explicitLoadInFlight > 0) {
          this._pendingAutoFollowAfterExplicit = true;
          return;
        }
        this._scheduleAutoFollowFromEditor(this._deps.window.activeTextEditor);
      }),
      webviewView.onDidDispose(() => {
        this._suppressNextVisibilityAutoFollow = false;
        this._pendingAutoFollowAfterExplicit = false;
        this._cancelPendingWork();
        this._disposeViewListeners();
        this._view = undefined;
      }),
      this._deps.window.onDidChangeTextEditorSelection((event) => {
        if (event.textEditor !== this._deps.window.activeTextEditor) {
          return;
        }
        this._scheduleAutoFollowFromEditor(event.textEditor);
      }),
      this._deps.window.onDidChangeActiveTextEditor((editor) => {
        this._scheduleAutoFollowFromEditor(editor);
      }),
    );

    this._render();

    if (webviewView.visible) {
      if (this._suppressNextVisibilityAutoFollow) {
        this._suppressNextVisibilityAutoFollow = false;
      } else if (!this._pinned) {
        if (this._explicitLoadInFlight > 0) {
          this._pendingAutoFollowAfterExplicit = true;
        } else {
          this._scheduleAutoFollowFromEditor(
            this._deps.window.activeTextEditor,
          );
        }
      }
    }
  }

  /**
   * Handles the `groovy.showDocsPanel` command.
   *
   * - When `args` is provided, strictly validates `{ uri, line?, character? }`
   *   via `validateNavigateToLocationArgs` before focusing and loading.
   * - When `args` is omitted, captures the active Groovy editor cursor/selection
   *   before focusing the panel view.
   */
  public async showCommand(args?: unknown): Promise<boolean> {
    if (this._disposed) {
      return false;
    }

    if (args !== undefined) {
      const validation = validateNavigateToLocationArgs(
        args,
        this._locationValidationContext(),
      );
      if (!validation.valid) {
        return false;
      }

      if (!this._view?.visible) {
        this._suppressNextVisibilityAutoFollow = true;
      }
      await this._focusPanel();
      return this.showForLocation({
        uri: validation.location.uri,
        line: validation.location.line,
        character: validation.location.character,
      });
    }

    // Capture active Groovy editor snapshot BEFORE focusing the panel view
    // because focusing a WebviewView can clear window.activeTextEditor.
    const editorSnapshot = this._captureEditorTarget(
      this._deps.window.activeTextEditor,
    );

    if (!this._view?.visible) {
      this._suppressNextVisibilityAutoFollow = true;
    }
    await this._focusPanel();

    if (!editorSnapshot) {
      this._suppressNextVisibilityAutoFollow = false;
      if (this._historyIndex < 0) {
        this._status = "empty";
        this._statusMessage = DOCS_PANEL_EMPTY_MESSAGE;
        this._render();
      }
      return false;
    }

    return this.showForLocation(editorSnapshot.location, {
      selectionRange: editorSnapshot.selectionRange,
      documentVersion: editorSnapshot.documentVersion,
    });
  }

  /**
   * Loads documentation for `location`. Explicit calls (`autoFollow !== true`)
   * always update the panel even when `pinned === true`.
   */
  public async showForLocation(
    location: DocsLocation,
    options: ShowForLocationOptions = {},
  ): Promise<boolean> {
    if (this._disposed) {
      return false;
    }

    const isAutoFollow = options.autoFollow === true;
    if (isAutoFollow && (!this._view?.visible || this._pinned)) {
      return false;
    }

    this._clearDebounceTimer();
    const generation = ++this._generation;
    this._cancelInFlightToken();
    this._inFlightAutoFollow = isAutoFollow;

    if (!isAutoFollow) {
      this._pendingAutoFollowAfterExplicit = false;
      this._explicitLoadInFlight++;
    }

    const isStillCurrent = (): boolean => {
      if (this._disposed || generation !== this._generation) {
        return false;
      }
      if (isAutoFollow && (!this._view?.visible || this._pinned)) {
        return false;
      }
      return true;
    };

    let tokenSource: DocsCancellationTokenSource | undefined;
    try {
      if (!isAutoFollow || this._historyIndex < 0) {
        this._status = "loading";
        this._statusMessage = "Loading documentation…";
        this._render();
      }

      if (!isAutoFollow) {
        let started: boolean;
        try {
          started = await this._deps.requestInitialStart();
        } catch {
          started = false;
        }
        if (!isStillCurrent()) {
          return false;
        }
        if (!started) {
          this._status = "error";
          this._statusMessage = "Groovy Language Server is not available.";
          this._render();
          return false;
        }
      }

      const client = this._deps.getClient();
      if (!client || (client.isRunning && !client.isRunning())) {
        if (!isAutoFollow) {
          this._status = "error";
          this._statusMessage = "Groovy Language Server is not running.";
          this._render();
        } else {
          this._restoreTerminalStateIfLoading();
        }
        return false;
      }

      tokenSource = this._deps.createCancellationTokenSource?.();
      if (tokenSource) {
        this._activeTokenSource = tokenSource;
      }
      const token = tokenSource?.token;

      const protocolUri = toProtocolUri(location.uri, this._deps.platform);
      const lspPosition = {
        line: location.line,
        character: location.character,
      };
      const serverCaps = readGroovyHoverServerCapabilities(
        client.initializeResult,
      );

      let content: DocsPanelContent | undefined;
      if (options.selectionRange && serverCaps.rangeHover) {
        const rangeParams: GroovyHoverParams = {
          textDocument: { uri: protocolUri },
          position: lspPosition,
          range: options.selectionRange,
        };
        try {
          const rangeHover = await client.sendRequest(
            GROOVY_HOVER_METHOD,
            rangeParams,
            token,
          );
          if (!isStillCurrent()) {
            return false;
          }
          content = normalizeHoverPayload(rangeHover, {
            trustIsolatedParts: serverCaps.trustIsolatedParts,
          });
        } catch (error) {
          if (
            !(error instanceof ResponseError) ||
            error.code !== ErrorCodes.MethodNotFound
          ) {
            throw error;
          }
        }
      }

      if (!isStillCurrent()) {
        return false;
      }

      if (!content) {
        const standardHover = await client.sendRequest(
          "textDocument/hover",
          {
            textDocument: { uri: protocolUri },
            position: lspPosition,
          },
          token,
        );
        if (!isStillCurrent()) {
          return false;
        }
        content = normalizeHoverPayload(standardHover, {
          trustIsolatedParts: serverCaps.trustIsolatedParts,
        });
      }

      if (!content) {
        if (!isAutoFollow || this._historyIndex < 0) {
          this._status = "empty";
          this._statusMessage = isAutoFollow
            ? DOCS_PANEL_EMPTY_MESSAGE
            : "No documentation available at this position.";
          this._render();
        } else {
          this._restoreTerminalStateIfLoading();
        }
        return false;
      }

      // Render immediately without blocking on textDocument/definition;
      // definition lookup runs lazily only when the user clicks Jump to Source.
      this._pushHistory({
        uri: location.uri,
        line: location.line,
        character: location.character,
        selectionRange: options.selectionRange,
        documentVersion: options.documentVersion,
        content,
        sourceLocation: options.sourceLocation,
      });
      this._status = "ready";
      this._statusMessage = undefined;
      this._render();
      return true;
    } catch (error) {
      if (!isStillCurrent()) {
        return false;
      }
      if (isCancellationOrContentModified(error)) {
        this._restoreTerminalStateIfLoading();
        return false;
      }
      if (!isAutoFollow) {
        this._status = "error";
        this._statusMessage = "Failed to load documentation.";
        this._render();
      } else {
        this._restoreTerminalStateIfLoading();
      }
      return false;
    } finally {
      if (generation === this._generation) {
        this._inFlightAutoFollow = false;
      }
      if (!isAutoFollow) {
        this._explicitLoadInFlight = Math.max(
          0,
          this._explicitLoadInFlight - 1,
        );
        if (
          this._explicitLoadInFlight === 0 &&
          this._pendingAutoFollowAfterExplicit
        ) {
          this._pendingAutoFollowAfterExplicit = false;
          this._scheduleAutoFollowFromEditor(
            this._deps.window.activeTextEditor,
          );
        }
      }
      if (tokenSource && this._activeTokenSource === tokenSource) {
        this._activeTokenSource = undefined;
      }
      tokenSource?.dispose();
    }
  }

  public goBack(): boolean {
    if (this._disposed) {
      return false;
    }
    if (this._status !== "ready" && this._historyIndex >= 0) {
      this._cancelPendingWork();
      this._status = "ready";
      this._statusMessage = undefined;
      this._render();
      return true;
    }
    if (this._historyIndex <= 0) {
      return false;
    }
    this._cancelPendingWork();
    this._historyIndex -= 1;
    this._status = "ready";
    this._statusMessage = undefined;
    this._render();
    return true;
  }

  public goForward(): boolean {
    if (this._disposed || !this._canGoForward()) {
      return false;
    }
    this._cancelPendingWork();
    this._historyIndex += 1;
    this._status = "ready";
    this._statusMessage = undefined;
    this._render();
    return true;
  }

  public togglePin(): boolean {
    if (this._disposed) {
      return this._pinned;
    }
    this._pinned = !this._pinned;
    if (this._pinned) {
      this._pendingAutoFollowAfterExplicit = false;
      this._cancelPendingWork();
    }
    this._render();
    if (!this._pinned && this._view?.visible) {
      this._scheduleAutoFollowFromEditor(this._deps.window.activeTextEditor);
    }
    return this._pinned;
  }

  public dispose(): void {
    if (this._disposed) {
      return;
    }
    this._disposed = true;
    this._suppressNextVisibilityAutoFollow = false;
    this._pendingAutoFollowAfterExplicit = false;
    this._cancelPendingWork();
    this._disposeViewListeners();
    this._view = undefined;
  }

  private _canGoBack(): boolean {
    return this._status === "ready"
      ? this._historyIndex > 0
      : this._historyIndex >= 0;
  }

  private _canGoForward(): boolean {
    return (
      this._status === "ready" &&
      this._historyIndex >= 0 &&
      this._historyIndex < this._history.length - 1
    );
  }

  private _matchesCurrentEntry(
    location: DocsLocation,
    selectionRange: LspRange | undefined,
    documentVersion: number | undefined,
  ): boolean {
    if (this._status !== "ready" || this._historyIndex < 0) {
      return false;
    }
    const current = this._history[this._historyIndex];
    if (!current) {
      return false;
    }
    if (
      documentVersion !== undefined &&
      current.documentVersion !== documentVersion
    ) {
      return false;
    }
    return (
      current.line === location.line &&
      current.character === location.character &&
      normalizeUriForComparison(current.uri, this._deps.platform) ===
        normalizeUriForComparison(location.uri, this._deps.platform) &&
      rangesEqual(current.selectionRange, selectionRange)
    );
  }

  private _locationValidationContext() {
    const workspaceRoots = (this._deps.workspace.workspaceFolders ?? []).map(
      (folder) => folder.uri.fsPath,
    );
    const openDocumentUris = (this._deps.workspace.textDocuments ?? []).map(
      (doc) => doc.uri.toString(),
    );
    return {
      workspaceRoots,
      openDocumentUris,
      realpathSync: this._deps.realpathSync,
      platform: this._deps.platform,
    };
  }

  private _isNavigableLocation(target: DocsLocation): boolean {
    return validateNavigateToLocationArgs(
      target,
      this._locationValidationContext(),
    ).valid;
  }

  private _locationsEqual(a: DocsLocation, b: DocsLocation): boolean {
    return (
      a.line === b.line &&
      a.character === b.character &&
      normalizeUriForComparison(a.uri, this._deps.platform) ===
        normalizeUriForComparison(b.uri, this._deps.platform)
    );
  }

  private _canJumpToSource(entry: DocsHistoryEntry | undefined): boolean {
    if (!entry) {
      return false;
    }
    if (
      entry.sourceLocation &&
      this._isNavigableLocation(entry.sourceLocation)
    ) {
      return true;
    }
    return this._isNavigableLocation({
      uri: entry.uri,
      line: entry.line,
      character: entry.character,
    });
  }

  private async _tryNavigateValidated(target: DocsLocation): Promise<boolean> {
    if (!this._isNavigableLocation(target)) {
      return false;
    }
    try {
      const result = await this._deps.commands.executeCommand(
        NAVIGATE_TO_LOCATION_COMMAND,
        {
          uri: target.uri,
          line: target.line,
          character: target.character,
        },
      );
      return result !== false;
    } catch {
      return false;
    }
  }

  private async _jumpToSource(): Promise<void> {
    const entry =
      this._historyIndex >= 0 ? this._history[this._historyIndex] : undefined;
    if (!entry) {
      return;
    }

    const jumpGen = ++this._jumpGeneration;
    let primaryTarget = entry.sourceLocation;
    if (!primaryTarget) {
      const client = this._deps.getClient();
      if (client && (!client.isRunning || client.isRunning())) {
        try {
          const rawDef = await client.sendRequest("textDocument/definition", {
            textDocument: {
              uri: toProtocolUri(entry.uri, this._deps.platform),
            },
            position: {
              line: entry.line,
              character: entry.character,
            },
          });
          if (
            this._disposed ||
            jumpGen !== this._jumpGeneration ||
            this._history[this._historyIndex] !== entry
          ) {
            return;
          }
          primaryTarget = extractDefinitionTarget(rawDef);
        } catch {
          if (
            this._disposed ||
            jumpGen !== this._jumpGeneration ||
            this._history[this._historyIndex] !== entry
          ) {
            return;
          }
        }
      }
    }

    if (primaryTarget && (await this._tryNavigateValidated(primaryTarget))) {
      return;
    }

    const fallbackTarget: DocsLocation = {
      uri: entry.uri,
      line: entry.line,
      character: entry.character,
    };
    if (
      (!primaryTarget ||
        !this._locationsEqual(primaryTarget, fallbackTarget)) &&
      (await this._tryNavigateValidated(fallbackTarget))
    ) {
      return;
    }

    this._deps.window.showInformationMessage?.(
      "Unable to open source location for this symbol.",
    );
  }

  private async _focusPanel(): Promise<void> {
    try {
      await this._deps.commands.executeCommand(
        `${GROOVY_DOCS_PANEL_VIEW_ID}.focus`,
      );
    } catch {
      // View may already be resolved or command unavailable in isolated tests.
    }
  }

  private _captureEditorTarget(editor: vscode.TextEditor | undefined):
    | {
        location: DocsLocation;
        selectionRange?: LspRange;
        documentVersion?: number;
      }
    | undefined {
    if (!editor || !isGroovyLanguage(editor.document.languageId)) {
      return undefined;
    }
    const selection = editor.selection;
    const location: DocsLocation = {
      uri: editor.document.uri.toString(),
      line: selection.active.line,
      character: selection.active.character,
    };
    const documentVersion =
      typeof editor.document.version === "number"
        ? editor.document.version
        : undefined;

    let selectionRange: LspRange | undefined;
    if (!selection.isEmpty) {
      const lineSpan = selection.end.line - selection.start.line + 1;
      if (
        selection.start.line >= 0 &&
        selection.end.line >= selection.start.line &&
        lineSpan <= MAX_HOVER_SELECTION_LINES
      ) {
        const selectedText = editor.document.getText(selection);
        if (
          validateHoverSelection(
            selectedText,
            selection.start.line,
            selection.end.line,
            true,
          ).valid
        ) {
          selectionRange = {
            start: {
              line: selection.start.line,
              character: selection.start.character,
            },
            end: {
              line: selection.end.line,
              character: selection.end.character,
            },
          };
        }
      }
    }

    return { location, selectionRange, documentVersion };
  }

  private _scheduleAutoFollowFromEditor(
    editor: vscode.TextEditor | undefined,
  ): void {
    if (
      this._disposed ||
      !this._view?.visible ||
      this._pinned ||
      this._explicitLoadInFlight > 0
    ) {
      return;
    }
    const target = this._captureEditorTarget(editor);
    if (!target) {
      this._clearDebounceTimer();
      this._cancelInFlightAutoFollow();
      return;
    }
    if (
      this._matchesCurrentEntry(
        target.location,
        target.selectionRange,
        target.documentVersion,
      )
    ) {
      this._clearDebounceTimer();
      this._cancelInFlightAutoFollow();
      return;
    }
    this._clearDebounceTimer();
    this._cancelInFlightAutoFollow();
    this._debounceTimer = setTimeout(() => {
      this._debounceTimer = undefined;
      if (this._disposed || !this._view?.visible || this._pinned) {
        return;
      }
      const activeTarget = this._captureEditorTarget(
        this._deps.window.activeTextEditor,
      );
      if (
        !activeTarget ||
        this._matchesCurrentEntry(
          activeTarget.location,
          activeTarget.selectionRange,
          activeTarget.documentVersion,
        )
      ) {
        return;
      }
      void this.showForLocation(activeTarget.location, {
        selectionRange: activeTarget.selectionRange,
        documentVersion: activeTarget.documentVersion,
        autoFollow: true,
      });
    }, this._debounceMs);
  }

  private _pushHistory(entry: DocsHistoryEntry): void {
    if (this._historyIndex >= 0) {
      const current = this._history[this._historyIndex];
      if (
        current &&
        current.line === entry.line &&
        current.character === entry.character &&
        normalizeUriForComparison(current.uri, this._deps.platform) ===
          normalizeUriForComparison(entry.uri, this._deps.platform)
      ) {
        this._history[this._historyIndex] = entry;
        return;
      }
    }

    if (this._historyIndex < this._history.length - 1) {
      this._history.splice(this._historyIndex + 1);
    }

    this._history.push(entry);
    if (this._history.length > MAX_HISTORY_ENTRIES) {
      this._history.shift();
    }
    this._historyIndex = this._history.length - 1;
  }

  private async _handleWebviewMessage(message: unknown): Promise<void> {
    if (
      this._disposed ||
      !message ||
      typeof message !== "object" ||
      Array.isArray(message)
    ) {
      return;
    }
    const record = message as { type?: unknown; url?: unknown };
    if (typeof record.type !== "string") {
      return;
    }

    try {
      switch (record.type) {
        case "back":
          this.goBack();
          return;
        case "forward":
          this.goForward();
          return;
        case "togglePin":
          this.togglePin();
          return;
        case "jumpToSource":
          await this._jumpToSource();
          return;
        case "focusEditor":
          await this._deps.commands.executeCommand(
            "workbench.action.focusActiveEditorGroup",
          );
          return;
        case "openExternal": {
          if (typeof record.url !== "string") {
            return;
          }
          const safeUrl = sanitizeExternalHttpUrl(record.url);
          if (!safeUrl) {
            return;
          }
          await this._deps.env.openExternal(
            this._deps.Uri.parse(safeUrl, true),
          );
          return;
        }
        default:
          return;
      }
    } catch {
      // Ignore command/navigation errors gracefully so no unhandled rejection escapes.
    }
  }

  private _render(): void {
    if (!this._view || this._disposed) {
      return;
    }
    const currentEntry =
      this._status === "ready" && this._historyIndex >= 0
        ? this._history[this._historyIndex]
        : undefined;
    const state: DocsPanelRenderState = {
      status: this._status,
      pinned: this._pinned,
      canGoBack: this._canGoBack(),
      canGoForward: this._canGoForward(),
      canJumpToSource: this._canJumpToSource(currentEntry),
      entry: currentEntry,
      message: this._statusMessage,
    };
    this._view.webview.html = buildDocsPanelHtml(state, this._generateNonce());
  }

  private _clearDebounceTimer(): void {
    if (this._debounceTimer !== undefined) {
      clearTimeout(this._debounceTimer);
      this._debounceTimer = undefined;
    }
  }

  private _cancelInFlightToken(): void {
    if (this._activeTokenSource) {
      this._activeTokenSource.cancel();
      this._activeTokenSource.dispose();
      this._activeTokenSource = undefined;
    }
  }

  private _restoreTerminalStateIfLoading(): void {
    if (this._status === "loading") {
      if (this._historyIndex >= 0) {
        this._status = "ready";
        this._statusMessage = undefined;
      } else {
        this._status = "empty";
        this._statusMessage = DOCS_PANEL_EMPTY_MESSAGE;
      }
      this._render();
    }
  }

  private _cancelInFlightAutoFollow(): void {
    if (!this._inFlightAutoFollow) {
      return;
    }
    this._inFlightAutoFollow = false;
    this._generation += 1;
    this._cancelInFlightToken();
    this._restoreTerminalStateIfLoading();
  }

  private _cancelPendingWork(): void {
    this._clearDebounceTimer();
    this._inFlightAutoFollow = false;
    this._generation += 1;
    this._cancelInFlightToken();
    if (this._status === "loading") {
      if (this._historyIndex >= 0) {
        this._status = "ready";
        this._statusMessage = undefined;
      } else {
        this._status = "empty";
        this._statusMessage = DOCS_PANEL_EMPTY_MESSAGE;
      }
    }
  }

  private _disposeViewListeners(): void {
    const toDispose = this._viewDisposables;
    this._viewDisposables = [];
    for (const disposable of toDispose) {
      try {
        disposable.dispose();
      } catch {
        // Ignore disposal errors.
      }
    }
  }
}
