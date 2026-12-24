import * as vscode from "vscode";
import { LSPErrorCodes } from "vscode-languageserver-protocol";
import { getClient, onClientStarted } from "../../server/client";
import {
  DependencySourceService,
  SOURCE_SCHEME,
  SourceResolveResult,
  SourceSelection,
} from "./DependencySourceService";

export { SOURCE_SCHEME } from "./DependencySourceService";

/** Read-only presentation and command routing; all source resolution is server-owned. */
export function registerDependencySourceFeatures(
  context: vscode.ExtensionContext,
): void {
  const service = new DependencySourceService(getClient);
  context.subscriptions.push(
    onClientStarted(() => {
      const capabilities: unknown =
        getClient()?.initializeResult?.capabilities.experimental;
      const supported =
        typeof capabilities === "object" &&
        capabilities !== null &&
        "groovySourceBrowser" in capabilities &&
        typeof capabilities.groovySourceBrowser === "object" &&
        capabilities.groovySourceBrowser !== null &&
        "version" in capabilities.groovySourceBrowser &&
        capabilities.groovySourceBrowser.version === 1;
      void vscode.commands.executeCommand(
        "setContext",
        "groovy.sourceBrowser",
        supported,
      );
    }),
    vscode.workspace.registerTextDocumentContentProvider(SOURCE_SCHEME, {
      async provideTextDocumentContent(uri, token) {
        await waitForActivation(() => context.extension.activate(), token);
        const result = await service.content(uri.toString(), token);
        if (token.isCancellationRequested) throw new vscode.CancellationError();
        if (!result)
          throw new Error(
            "This dependency source is unavailable. Retry navigation from the original document.",
          );
        return result.content;
      },
    }),
    vscode.languages.registerDefinitionProvider(
      { scheme: SOURCE_SCHEME },
      {
        async provideDefinition(document, position, token) {
          if (token.isCancellationRequested) return [];
          const result = await service.definition(
            document.uri.toString(),
            position,
            token,
          );
          if (token.isCancellationRequested) return [];
          return result.map((link) => ({
            targetUri: vscode.Uri.parse(link.targetUri),
            targetRange: range(link.targetRange),
            targetSelectionRange: range(link.targetSelectionRange),
            originSelectionRange: link.originSelectionRange
              ? range(link.originSelectionRange)
              : undefined,
          }));
        },
      },
    ),
    vscode.commands.registerCommand("groovy.source.showDetails", async () => {
      const document = vscode.window.activeTextEditor?.document;
      if (!document) return;
      const details = await service.details(document.uri.toString());
      if (!details) {
        await vscode.window.showInformationMessage(
          "The active document is not a managed dependency source.",
        );
        return;
      }
      await vscode.window.showInformationMessage(
        details.displayName + " — " + details.originLabel,
        {
          modal: true,
          detail: [
            ...(details.contextLabel ? ["From: " + details.contextLabel] : []),
            "Archive SHA-256: " + details.sourceDigest,
          ].join("\n"),
        },
      );
    }),
    vscode.commands.registerCommand(
      "groovy.source.copyToWorkspace",
      async () => {
        const document = vscode.window.activeTextEditor?.document;
        if (!document) return;
        const details = await service.details(document.uri.toString());
        if (!details) {
          await vscode.window.showInformationMessage(
            "The active document is not a managed dependency source.",
          );
          return;
        }
        const folder = vscode.workspace.workspaceFolders?.[0];
        const destination = await vscode.window.showSaveDialog({
          defaultUri: folder
            ? vscode.Uri.joinPath(folder.uri, details.suggestedFileName)
            : undefined,
          saveLabel: "Copy source",
        });
        if (!destination) return;
        if (
          destination.scheme !== "file" ||
          (await service.isManaged(destination.toString()))
        ) {
          await vscode.window.showWarningMessage(
            "Choose a destination outside managed dependency sources.",
          );
          return;
        }
        if (
          vscode.workspace.textDocuments.some(
            (target) =>
              target.uri.toString() === destination.toString() &&
              target.isDirty,
          )
        ) {
          await vscode.window.showWarningMessage(
            "Save or close the destination's unsaved edits before copying source there.",
          );
          return;
        }
        // Preserve user edits in portable viewing copies.
        await vscode.workspace.fs.writeFile(
          destination,
          Buffer.from(document.getText(), "utf8"),
        );
        await vscode.window.showTextDocument(destination);
      },
    ),
    vscode.commands.registerCommand("groovy.source.retry", async () => {
      await runSourceCommand(async () => {
        const selected = selection();
        if (selected) await resolve(selected, false);
      });
    }),
    vscode.commands.registerCommand("groovy.source.download", async () => {
      await runSourceCommand(async () => {
        const selected = selection();
        if (selected) await resolve(selected, true);
      });
    }),
    vscode.commands.registerCommand("groovy.source.attach", async () => {
      await runSourceCommand(async () => {
        const selected = selection();
        if (selected) await attach(selected);
      });
    }),
  );

  function selection(): CapturedSelection | undefined {
    const editor = vscode.window.activeTextEditor;
    if (
      !editor ||
      !["groovy", "jenkinsfile"].includes(editor.document.languageId)
    )
      return;
    return {
      document: editor.document,
      request: {
        documentUri: editor.document.uri.toString(),
        documentVersion: editor.document.version,
        position: {
          line: editor.selection.active.line,
          character: editor.selection.active.character,
        },
      },
    };
  }

  async function current(selected: CapturedSelection): Promise<boolean> {
    // A version belongs to one TextDocument lifetime; reopening a URI can restart it.
    if (
      !selected.document.isClosed &&
      selected.document.version === selected.request.documentVersion &&
      vscode.workspace.textDocuments.find(
        (document) => document.uri.toString() === selected.request.documentUri,
      ) === selected.document
    )
      return true;
    await vscode.window.showInformationMessage(
      "The original document changed or closed. Run source navigation again from that document.",
    );
    return false;
  }

  async function openResult(result: SourceResolveResult): Promise<boolean> {
    if (result.status === "FILE_ONLY" && result.fileUri) {
      await vscode.window.showTextDocument(vscode.Uri.parse(result.fileUri), {
        preview: true,
      });
      await vscode.window.showInformationMessage(
        result.message ??
          "Opened the matching source file; its declaration location is unavailable.",
      );
      return true;
    }
    if (result.status !== "LOCATED") return false;
    const location = result.locations[0];
    await vscode.window.showTextDocument(vscode.Uri.parse(location.targetUri), {
      selection: range(location.targetSelectionRange),
      preview: true,
    });
    return true;
  }

  async function resolve(
    selected: CapturedSelection,
    allowDownload: boolean,
  ): Promise<void> {
    if (!(await current(selected))) return;
    const result = await delayedProgress(
      "Finding dependency sources",
      (token) => service.resolve(selected.request, allowDownload, token),
    );
    if (!(await current(selected))) return;
    if (await openResult(result)) return;
    if (result.status !== "UNAVAILABLE") {
      await vscode.window.showInformationMessage(
        result.message ??
          "Source navigation is unavailable for this context. Retry from the original document.",
      );
      return;
    }
    const actions = allowDownload
      ? ["Attach Sources"]
      : ["Download Sources", "Attach Sources"];
    const action = await vscode.window.showInformationMessage(
      result.message ?? "Source is unavailable for this symbol.",
      ...actions,
    );
    // Preserve this selection while dialogs are open; never read a newly focused editor as the request's origin.
    if (action === "Download Sources") await resolve(selected, true);
    else if (action === "Attach Sources") await attach(selected);
  }

  async function attach(selected: CapturedSelection): Promise<void> {
    if (!(await current(selected))) return;
    const files = await vscode.window.showOpenDialog({
      canSelectMany: false,
      canSelectFolders: false,
      filters: { "Source archives": ["jar", "zip"] },
      openLabel: "Attach Sources",
    });
    if (!files?.[0] || files[0].scheme !== "file") return;
    if (!(await current(selected))) return;
    const result = await delayedProgress(
      "Attaching dependency sources",
      (token) => service.attach(selected.request, files[0].toString(), token),
    );
    if (!(await current(selected))) return;
    if (!(await openResult(result))) {
      await vscode.window.showInformationMessage(
        result.message ?? "The archive does not provide this source.",
      );
    }
  }
}

interface CapturedSelection {
  document: vscode.TextDocument;
  request: SourceSelection;
}

/** Cancellation is a normal outcome of an explicit progress action; other failures stay visible. */
async function runSourceCommand(action: () => Promise<void>): Promise<void> {
  try {
    await action();
  } catch (error) {
    const cancelled =
      error instanceof vscode.CancellationError ||
      (typeof error === "object" &&
        error !== null &&
        "code" in error &&
        (error.code === LSPErrorCodes.RequestCancelled ||
          error.code === LSPErrorCodes.ServerCancelled));
    if (!cancelled) throw error;
  }
}

/** Restored tabs share the extension's existing activation; cancelling a tab never cancels server startup. */
async function waitForActivation(
  activate: () => Thenable<unknown>,
  token: vscode.CancellationToken,
): Promise<void> {
  if (token.isCancellationRequested) throw new vscode.CancellationError();
  await new Promise<void>((resolve, reject) => {
    const state: { finished: boolean; listener?: vscode.Disposable } = {
      finished: false,
    };
    const settle = (complete: () => void) => {
      if (state.finished) return;
      state.finished = true;
      state.listener?.dispose();
      complete();
    };
    const cancel = () => settle(() => reject(new vscode.CancellationError()));
    state.listener = token.onCancellationRequested(cancel);
    if (state.finished) state.listener.dispose();
    if (token.isCancellationRequested) cancel();
    else
      void Promise.resolve()
        .then(() => (state.finished ? undefined : activate()))
        .then(
          () => settle(() => resolve()),
          (error: unknown) => settle(() => reject(error)),
        );
  });
  if (token.isCancellationRequested) throw new vscode.CancellationError();
}

/** Fast cached operations need no notification; long explicit commands retain a cancellable progress UI. */
async function delayedProgress<T>(
  title: string,
  operation: (token: vscode.CancellationToken) => Promise<T>,
): Promise<T> {
  const cancellation = new vscode.CancellationTokenSource();
  const pending = operation(cancellation.token);
  const timer = setTimeout(() => {
    // The outer await owns the outcome. This second observer only owns the progress window.
    void vscode.window
      .withProgress(
        {
          location: vscode.ProgressLocation.Notification,
          cancellable: true,
          title,
        },
        async (_progress, token) => {
          const listener = token.onCancellationRequested(() =>
            cancellation.cancel(),
          );
          try {
            await pending;
          } finally {
            listener.dispose();
          }
        },
      )
      .then(
        () => undefined,
        () => undefined,
      );
  }, 300);
  try {
    return await pending;
  } finally {
    clearTimeout(timer);
    cancellation.dispose();
  }
}

function range(value: {
  start: { line: number; character: number };
  end: { line: number; character: number };
}): vscode.Range {
  return new vscode.Range(
    value.start.line,
    value.start.character,
    value.end.line,
    value.end.character,
  );
}
