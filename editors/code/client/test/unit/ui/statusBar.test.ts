// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as sinon from "sinon";
import { assert } from "chai";
import { transformSync } from "esbuild";
import { readFileSync } from "node:fs";
import * as proxyquire from "proxyquire";

interface MarkdownStringStub {
  isTrusted: boolean | { enabledCommands: readonly string[] };
  supportThemeIcons: boolean;
  supportHtml: boolean;
  value: string;
  appendText: sinon.SinonStub;
  appendMarkdown: sinon.SinonStub;
}

interface StatusBarItem {
  text: string;
  tooltip: MarkdownStringStub | undefined;
  backgroundColor: { id: string } | undefined;
  color: unknown;
  command: unknown;
  accessibilityInformation?: { label: string };
  name: string;
  show: sinon.SinonStub;
  hide: sinon.SinonStub;
  dispose: sinon.SinonStub;
}

interface MockVscode {
  window: {
    createStatusBarItem: sinon.SinonStub;
    onDidChangeActiveTextEditor: sinon.SinonStub;
    showQuickPick: sinon.SinonStub;
    activeTextEditor: unknown;
  };
  workspace: {
    getConfiguration: sinon.SinonStub;
    onDidChangeConfiguration: sinon.SinonStub;
  };
  languages: {
    match: sinon.SinonStub;
  };
  commands: {
    registerCommand: sinon.SinonStub;
    executeCommand: sinon.SinonStub;
  };
  StatusBarAlignment: {
    Left: number;
    Right: number;
  };
  QuickPickItemKind: {
    Separator: number;
  };
  ThemeColor: sinon.SinonStub;
  MarkdownString: sinon.SinonStub;
}

interface MockLanguageClient {
  State: {
    Stopped: number;
    Starting: number;
    Running: number;
  };
}

interface ClientStub {
  state: number;
  onDidChangeState: sinon.SinonStub;
  onNotification: sinon.SinonStub;
}

interface StatusBarModule {
  registerStatusBarItem: (
    client?: unknown,
    version?: string,
  ) => { dispose: () => void };
  setClient: (client: unknown) => void;
  getStatusBarManager: () =>
    | {
        setServerVersion: (version: string) => void;
        showStartFailure: () => void;
      }
    | undefined;
  showStatusMenu: () => Promise<void>;
}

interface StatusNotification {
  health: string;
  quiescent: boolean;
  message?: string;
  filesIndexed?: number;
  filesTotal?: number;
  errorCode?: string;
  errorDetails?: unknown;
}

/**
 * The real basevsc/status on top of a mocked `vscode`. It is an ES module, so
 * proxyquire cannot replace its import; compile it to a function that can.
 */
function loadStatusLibrary(vscode: MockVscode): unknown {
  const source = readFileSync(require.resolve("basevsc/status"), "utf8");
  const { code } = transformSync(source, { format: "cjs", target: "node22" });
  const library = { exports: {} };
  new Function("module", "require", code)(library, () => vscode);
  return library.exports;
}

const MENU_COMMAND = "groovy.serverStatus.menu";

describe("StatusBar", () => {
  let showErrorNotificationStub: sinon.SinonStub;
  let mockVscode: MockVscode;
  let mockLanguageClient: MockLanguageClient;
  let statusBarModule: StatusBarModule;
  let statusBarItemStub: StatusBarItem;
  let clientStub: ClientStub;

  beforeEach(() => {
    // Create fresh mocks for each test
    statusBarItemStub = {
      text: "",
      tooltip: undefined,
      backgroundColor: undefined,
      color: undefined,
      command: undefined,
      name: "",
      show: sinon.stub(),
      hide: sinon.stub(),
      dispose: sinon.stub(),
    };

    const registered = new Map<string, () => unknown>();
    mockVscode = {
      window: {
        createStatusBarItem: sinon.stub().returns(statusBarItemStub),
        onDidChangeActiveTextEditor: sinon
          .stub()
          .returns({ dispose: sinon.stub() }),
        showQuickPick: sinon.stub().resolves(undefined),
        activeTextEditor: undefined,
      },
      workspace: {
        getConfiguration: sinon.stub().returns({
          get: sinon
            .stub()
            .callsFake((key: string, defaultValue: unknown) => defaultValue),
        }),
        onDidChangeConfiguration: sinon
          .stub()
          .returns({ dispose: sinon.stub() }),
      },
      languages: {
        match: sinon.stub().returns(0), // Default: no match
      },
      commands: {
        registerCommand: sinon
          .stub()
          .callsFake((id: string, run: () => unknown) => {
            registered.set(id, run);
            return { dispose: () => registered.delete(id) };
          }),
        executeCommand: sinon
          .stub()
          .callsFake(async (id: string) => registered.get(id)?.()),
      },
      StatusBarAlignment: {
        Left: 1,
        Right: 2,
      },
      QuickPickItemKind: {
        Separator: -1,
      },
      ThemeColor: sinon.stub().callsFake((id: string) => ({ id })),
      MarkdownString: sinon.stub().callsFake((value: string, icons = false) => {
        const instance: MarkdownStringStub = {
          isTrusted: false,
          supportThemeIcons: icons,
          supportHtml: false,
          value,
          appendText: sinon.stub().callsFake((text: string) => {
            instance.value += text;
            return instance;
          }),
          appendMarkdown: sinon.stub().callsFake((text: string) => {
            instance.value += text;
            return instance;
          }),
        };
        return instance;
      }),
    };

    // Mock State enum
    const State = {
      Stopped: 1,
      Starting: 2,
      Running: 3,
    };

    mockLanguageClient = { State };

    clientStub = {
      state: State.Stopped,
      onDidChangeState: sinon.stub().returns({ dispose: sinon.stub() }),
      // Basic stub required by all tests; individual suites may override with more specific behavior
      onNotification: sinon.stub().returns({ dispose: sinon.stub() }),
    };

    // Mock languageStatus module to avoid transitive vscode import
    const mockLanguageStatus = {
      getLanguageStatusManager: sinon.stub().returns(undefined),
      createLanguageStatusManager: sinon.stub().returns({
        updateServerStatus: sinon.stub(),
        updateJavaRuntime: sinon.stub(),
        updateBuildTool: sinon.stub(),
        dispose: sinon.stub(),
      }),
      disposeLanguageStatusManager: sinon.stub(),
    };

    // Load module with mocked dependencies
    showErrorNotificationStub = sinon.stub();
    statusBarModule = proxyquire.noCallThru()("../../../src/ui/statusBar", {
      vscode: mockVscode,
      "basevsc/status": loadStatusLibrary(mockVscode),
      "vscode-languageclient/node": mockLanguageClient,
      "./languageStatus": mockLanguageStatus,
      "./errorNotificationHandler": {
        showErrorNotification: showErrorNotificationStub,
      },
    }) as StatusBarModule;
  });

  afterEach(() => {
    sinon.restore();
  });

  describe("registerStatusBarItem", () => {
    it("should create status bar item", () => {
      statusBarModule.registerStatusBarItem();

      assert.isTrue(mockVscode.window.createStatusBarItem.calledOnce);
      // With smart visibility, hide is called when no active editor
      assert.isTrue(statusBarItemStub.hide.called);
      assert.isFalse(statusBarItemStub.show.called);
    });

    it("should show status bar when active editor matches Groovy files", () => {
      // Simulate a Groovy file being active
      mockVscode.languages.match.returns(1); // Match found
      mockVscode.window.activeTextEditor = { document: {} };

      statusBarModule.registerStatusBarItem();

      assert.isTrue(statusBarItemStub.show.called);
      assert.isFalse(statusBarItemStub.hide.called);
    });

    it("should return disposable", () => {
      const disposable = statusBarModule.registerStatusBarItem();

      assert.isFunction(disposable.dispose);
    });

    it("should dispose status bar item when disposable is called", () => {
      const disposable = statusBarModule.registerStatusBarItem();

      disposable.dispose();

      assert.isTrue(statusBarItemStub.dispose.calledOnce);
    });

    it("should set client if provided", () => {
      statusBarModule.registerStatusBarItem(clientStub);

      assert.isTrue(clientStub.onDidChangeState.calledOnce);
      assert.isTrue(
        clientStub.onNotification.calledWith("groovy/status", sinon.match.func),
      );
    });
  });

  describe("setClient", () => {
    beforeEach(() => {
      statusBarModule.registerStatusBarItem();
    });

    it("shares one status wire handler and detaches it after the last observer", () => {
      const disposeWire = sinon.stub();
      let receive: ((params: StatusNotification) => void) | undefined;
      clientStub.onNotification.callsFake(
        (_method: string, handler: typeof receive) => {
          receive = handler;
          return { dispose: disposeWire };
        },
      );
      const first = statusBarModule.registerStatusBarItem(clientStub);
      const second = statusBarModule.registerStatusBarItem(clientStub);
      assert.strictEqual(
        clientStub.onNotification.withArgs("groovy/status").callCount,
        1,
      );
      const notice = {
        health: "error",
        quiescent: false,
        errorCode: "FAIL",
        errorDetails: {},
      };
      receive?.(notice);
      assert.strictEqual(showErrorNotificationStub.callCount, 2);
      first.dispose();
      assert.strictEqual(disposeWire.callCount, 0);
      receive?.(notice);
      assert.strictEqual(showErrorNotificationStub.callCount, 3);
      second.dispose();
      assert.strictEqual(disposeWire.callCount, 1);
    });

    it("should clean up previous listeners when setting new client", () => {
      const firstClient = {
        ...clientStub,
        onDidChangeState: sinon.stub().returns({ dispose: sinon.stub() }),
        onNotification: sinon.stub().returns({ dispose: sinon.stub() }),
      };

      statusBarModule.setClient(firstClient);
      const firstStateDisposable = firstClient.onDidChangeState.returnValues[0];
      const firstStatusDisposable = firstClient.onNotification.returnValues[0];

      const secondClient = {
        ...clientStub,
        onDidChangeState: sinon.stub().returns({ dispose: sinon.stub() }),
        onNotification: sinon.stub().returns({ dispose: sinon.stub() }),
      };

      statusBarModule.setClient(secondClient);

      assert.isTrue(firstStateDisposable.dispose.calledOnce);
      assert.isTrue(firstStatusDisposable.dispose.calledOnce);
    });

    it("should subscribe to client state changes", () => {
      statusBarModule.setClient(clientStub);

      assert.isTrue(clientStub.onDidChangeState.calledOnce);
    });

    it("should subscribe to groovy/status notifications", () => {
      statusBarModule.setClient(clientStub);

      assert.isTrue(
        clientStub.onNotification.calledWith("groovy/status", sinon.match.func),
      );
    });

    it("should update status bar text to stopped when client is undefined", () => {
      statusBarModule.setClient(undefined);

      assert.include(statusBarItemStub.text, "$(stop-circle)");
    });

    it("should update status bar text when client state changes", () => {
      statusBarModule.setClient(clientStub);

      // Simulate state change to Running
      const stateChangeHandler = clientStub.onDidChangeState.firstCall.args[0];
      stateChangeHandler({ newState: mockLanguageClient.State.Running });

      assert.include(statusBarItemStub.text, "$(pass-filled)");
    });
  });

  describe("client state transitions", () => {
    let stateChangeHandler: (event: { newState: number }) => void;

    beforeEach(() => {
      statusBarModule.registerStatusBarItem();
      statusBarModule.setClient(clientStub);
      stateChangeHandler = clientStub.onDidChangeState.firstCall.args[0];
    });

    it("should transition to ready when client is Running", () => {
      stateChangeHandler({ newState: mockLanguageClient.State.Running });

      assert.include(statusBarItemStub.text, "$(pass-filled)");
    });

    it("should transition to starting when client is Starting", () => {
      stateChangeHandler({ newState: mockLanguageClient.State.Starting });

      assert.include(statusBarItemStub.text, "$(loading~spin)");
      assert.notInclude(statusBarItemStub.text, "Deps");
      assert.notInclude(statusBarItemStub.text, "Indexing");
    });

    it("shows a server that stopped by itself as an error", () => {
      stateChangeHandler({ newState: mockLanguageClient.State.Running });
      stateChangeHandler({ newState: mockLanguageClient.State.Stopped });

      assert.equal(
        statusBarItemStub.backgroundColor?.id,
        "statusBarItem.errorBackground",
      );
      assert.include(
        statusBarItemStub.accessibilityInformation?.label,
        "The server stopped unexpectedly.",
      );
      assert.include(statusBarItemStub.tooltip?.value, "$(play) Start Server");
    });

    it("shows a failed start as an error until the next attempt", () => {
      statusBarModule.setClient(undefined);
      statusBarModule.getStatusBarManager()?.showStartFailure();

      assert.equal(
        statusBarItemStub.backgroundColor?.id,
        "statusBarItem.errorBackground",
      );
      assert.include(
        statusBarItemStub.accessibilityInformation?.label,
        "The server failed to start.",
      );
      assert.include(statusBarItemStub.tooltip?.value, "$(play) Start Server");

      statusBarModule.setClient(clientStub);
      assert.isUndefined(statusBarItemStub.backgroundColor);
    });

    it("clears the error once the server starts again", () => {
      stateChangeHandler({ newState: mockLanguageClient.State.Stopped });
      stateChangeHandler({ newState: mockLanguageClient.State.Starting });

      assert.isUndefined(statusBarItemStub.backgroundColor);
    });

    it("clears the error when the user then stops the server", () => {
      stateChangeHandler({ newState: mockLanguageClient.State.Stopped });
      statusBarModule.setClient(undefined);

      assert.include(statusBarItemStub.text, "$(stop-circle)");
      assert.isUndefined(statusBarItemStub.backgroundColor);
    });

    it("should preserve granular state when transitioning to Running", () => {
      // First set a granular state via groovy/status
      const statusHandler = clientStub.onNotification.firstCall.args[1];
      statusHandler({
        health: "ok",
        quiescent: false,
        message: "Resolving dependencies",
      });

      // Then transition client to Running
      stateChangeHandler({ newState: mockLanguageClient.State.Running });

      // Should preserve "Deps" state, not transition to ready
      assert.include(statusBarItemStub.text, "Deps");
    });
  });

  describe("background colors", () => {
    beforeEach(() => {
      statusBarModule.registerStatusBarItem();
      statusBarModule.setClient(clientStub);
    });

    it("should set warning background for degraded state", () => {
      clientStub.onNotification.firstCall.args[1]({
        health: "warning",
        quiescent: true,
        message: "Build failed",
      });

      assert.isDefined(statusBarItemStub.backgroundColor);
      assert.equal(
        statusBarItemStub.backgroundColor.id,
        "statusBarItem.warningBackground",
      );
    });

    it("should not color a stopped server, which is often on purpose", () => {
      statusBarModule.setClient(undefined);

      assert.isUndefined(statusBarItemStub.backgroundColor);
    });

    it("should set error background for error state", () => {
      clientStub.onNotification.firstCall.args[1]({
        health: "error",
        quiescent: true,
      });

      assert.isDefined(statusBarItemStub.backgroundColor);
      assert.equal(
        statusBarItemStub.backgroundColor.id,
        "statusBarItem.errorBackground",
      );
    });

    it("should clear background for ready state", () => {
      const stateChangeHandler = clientStub.onDidChangeState.firstCall.args[0];
      stateChangeHandler({ newState: mockLanguageClient.State.Running });

      assert.isUndefined(statusBarItemStub.backgroundColor);
    });
  });

  describe("smart visibility settings", () => {
    it('should always show when setting is "always"', () => {
      mockVscode.workspace.getConfiguration.returns({
        get: sinon.stub().callsFake((key: string, defaultValue: unknown) => {
          if (key === "statusBar.show") return "always";
          return defaultValue;
        }),
      });

      statusBarModule.registerStatusBarItem();

      assert.isTrue(statusBarItemStub.show.called);
      assert.isFalse(statusBarItemStub.hide.called);
    });

    it('should never show when setting is "never"', () => {
      mockVscode.workspace.getConfiguration.returns({
        get: sinon.stub().callsFake((key: string, defaultValue: unknown) => {
          if (key === "statusBar.show") return "never";
          return defaultValue;
        }),
      });
      mockVscode.languages.match.returns(1); // Even with Groovy file
      mockVscode.window.activeTextEditor = { document: {} };

      statusBarModule.registerStatusBarItem();

      assert.isTrue(statusBarItemStub.hide.called);
      assert.isFalse(statusBarItemStub.show.called);
    });

    it('should only show on Groovy files when setting is "onGroovyFile"', () => {
      mockVscode.workspace.getConfiguration.returns({
        get: sinon.stub().callsFake((key: string, defaultValue: unknown) => {
          if (key === "statusBar.show") return "onGroovyFile";
          return defaultValue;
        }),
      });
      mockVscode.languages.match.returns(0); // No match
      mockVscode.window.activeTextEditor = { document: {} };

      statusBarModule.registerStatusBarItem();

      assert.isTrue(statusBarItemStub.hide.called);
      assert.isFalse(statusBarItemStub.show.called);
    });
  });

  describe("click action settings", () => {
    it('should set menu command when clickAction is "menu"', () => {
      mockVscode.workspace.getConfiguration.returns({
        get: sinon.stub().callsFake((key: string, defaultValue: unknown) => {
          if (key === "statusBar.clickAction") return "menu";
          return defaultValue;
        }),
      });

      statusBarModule.registerStatusBarItem();

      assert.equal(statusBarItemStub.command, MENU_COMMAND);
    });

    it('should set logs command when clickAction is "logs"', () => {
      mockVscode.workspace.getConfiguration.returns({
        get: sinon.stub().callsFake((key: string, defaultValue: unknown) => {
          if (key === "statusBar.clickAction") return "logs";
          return defaultValue;
        }),
      });

      statusBarModule.registerStatusBarItem();

      assert.equal(statusBarItemStub.command, "groovy.openLogs");
    });

    it('should set restart command when clickAction is "restart"', () => {
      mockVscode.workspace.getConfiguration.returns({
        get: sinon.stub().callsFake((key: string, defaultValue: unknown) => {
          if (key === "statusBar.clickAction") return "restart";
          return defaultValue;
        }),
      });

      statusBarModule.registerStatusBarItem();

      assert.equal(statusBarItemStub.command, "groovy.restartServer");
    });
  });

  describe("live setting changes", () => {
    let settings: Record<string, string>;

    const changeSetting = (key: string, value: string) => {
      settings[key] = value;
      const event = {
        affectsConfiguration: (section: string) =>
          `groovy.${key}`.startsWith(section),
      };
      for (const [listener] of mockVscode.workspace.onDidChangeConfiguration
        .args) {
        listener(event);
      }
    };

    beforeEach(() => {
      settings = {};
      mockVscode.workspace.getConfiguration.returns({
        get: (key: string, defaultValue: unknown) =>
          settings[key] ?? defaultValue,
      });
      statusBarModule.registerStatusBarItem();
    });

    it("applies a changed click action without a reload", () => {
      assert.equal(statusBarItemStub.command, MENU_COMMAND);
      changeSetting("statusBar.clickAction", "logs");
      assert.equal(statusBarItemStub.command, "groovy.openLogs");
      changeSetting("statusBar.clickAction", "menu");
      assert.equal(statusBarItemStub.command, MENU_COMMAND);
    });

    it("applies a changed visibility without a reload", () => {
      statusBarItemStub.show.resetHistory();
      statusBarItemStub.hide.resetHistory();
      changeSetting("statusBar.show", "always");
      assert.isTrue(statusBarItemStub.show.called);
      assert.isFalse(statusBarItemStub.hide.called);
      statusBarItemStub.show.resetHistory();
      changeSetting("statusBar.show", "never");
      assert.isTrue(statusBarItemStub.hide.called);
      assert.isFalse(statusBarItemStub.show.called);
    });

    it("follows the active editor", () => {
      const editorChanged =
        mockVscode.window.onDidChangeActiveTextEditor.firstCall.args[0];
      statusBarItemStub.show.resetHistory();
      statusBarItemStub.hide.resetHistory();
      mockVscode.languages.match.returns(1);
      mockVscode.window.activeTextEditor = { document: {} };
      editorChanged(mockVscode.window.activeTextEditor);
      assert.isTrue(statusBarItemStub.show.called);
      assert.isFalse(statusBarItemStub.hide.called);
      statusBarItemStub.show.resetHistory();
      mockVscode.window.activeTextEditor = undefined;
      editorChanged(undefined);
      assert.isTrue(statusBarItemStub.hide.called);
      assert.isFalse(statusBarItemStub.show.called);
    });
  });

  describe("status menu", () => {
    interface MenuItem {
      label: string;
      description?: string;
      kind?: number;
    }
    const COMMON = [
      "--- Version",
      "$(info) Show Version",
      "$(cloud-download) Check for Updates",
      "--- Logging",
      "$(bug) Enable Debug Logging",
      "$(settings-gear) Log Level: info",
      "--- Help",
      "$(gear) Open Settings",
      "$(github) Report Issue",
    ];

    const openMenu = async (): Promise<MenuItem[]> => {
      mockVscode.window.showQuickPick.resetHistory();
      await statusBarModule.showStatusMenu();
      return mockVscode.window.showQuickPick.firstCall.args[0] as MenuItem[];
    };
    const outline = async () =>
      (await openMenu()).map(({ label, kind }) =>
        kind === undefined ? label : `--- ${label}`,
      );
    /** What VS Code is asked to run when the user picks this entry. */
    const pick = async (label: string): Promise<unknown[]> => {
      mockVscode.window.showQuickPick.callsFake(async (items: MenuItem[]) =>
        items.find((item) => item.label === label),
      );
      await openMenu();
      return mockVscode.commands.executeCommand.lastCall.args;
    };

    beforeEach(() => {
      statusBarModule.registerStatusBarItem();
      statusBarModule.setClient(clientStub);
    });

    it("offers to start a stopped server", async () => {
      assert.deepEqual(await outline(), [
        "--- Server",
        "$(terminal) Open Logs",
        "$(refresh) Reload Workspace",
        "$(play) Start Server",
        ...COMMON,
      ]);
      assert.deepEqual(await pick("$(play) Start Server"), [
        "groovy.restartServer",
      ]);
    });

    it("offers to restart or stop a running server", async () => {
      clientStub.onDidChangeState.firstCall.args[0]({ newState: 3 });
      assert.deepEqual(await outline(), [
        "--- Server",
        "$(terminal) Open Logs",
        "$(refresh) Reload Workspace",
        "$(debug-restart) Restart Server",
        "$(stop-circle) Stop Server",
        ...COMMON,
      ]);
    });

    it("puts the problems first while degraded", async () => {
      clientStub.onNotification.firstCall.args[1]({
        health: "warning",
        quiescent: true,
      });
      assert.deepEqual((await outline()).slice(0, 2), [
        "$(warning) View Problems",
        "--- Server",
      ]);
    });

    for (const [label, ...command] of [
      ["$(warning) View Problems", "workbench.action.problems.focus"],
      ["$(terminal) Open Logs", "groovy.openLogs"],
      ["$(refresh) Reload Workspace", "groovy.gradle.refresh"],
      ["$(debug-restart) Restart Server", "groovy.restartServer"],
      ["$(stop-circle) Stop Server", "groovy.stopServer"],
      ["$(info) Show Version", "groovy.showVersion"],
      ["$(cloud-download) Check for Updates", "groovy.checkForUpdates"],
      ["$(bug) Enable Debug Logging", "groovy.toggleDebugLogs"],
      ["$(settings-gear) Log Level: info", "groovy.setLogLevel"],
      [
        "$(gear) Open Settings",
        "workbench.action.openSettings",
        "@ext:albertocavalcante.gvy",
      ],
      ["$(github) Report Issue", "groovy.reportIssue"],
    ]) {
      it(`runs ${command.join(" ")} for ${label}`, async () => {
        clientStub.onNotification.firstCall.args[1]({
          health: "warning",
          quiescent: true,
        });
        assert.deepEqual(await pick(label), command);
      });
    }

    it("describes every action", async () => {
      for (const item of await openMenu()) {
        if (item.kind === undefined) {
          assert.isNotEmpty(item.description, item.label);
        }
      }
    });

    it("offers to turn debug logging off while it is on", async () => {
      mockVscode.workspace.getConfiguration.returns({
        get: (key: string, defaultValue: unknown) =>
          key === "server.logLevel" ? "trace" : defaultValue,
      });
      const labels = await outline();
      assert.include(labels, "$(bug) Disable Debug Logging");
      assert.include(labels, "$(settings-gear) Log Level: trace");
    });

    it("runs nothing when it is dismissed", async () => {
      await openMenu();
      assert.deepEqual(mockVscode.commands.executeCommand.args, [
        [MENU_COMMAND],
      ]);
    });
  });

  describe("tooltip content", () => {
    let stateChangeHandler: (event: { newState: number }) => void;

    beforeEach(() => {
      statusBarModule.registerStatusBarItem(undefined, "0.4.8");
      statusBarModule.setClient(clientStub);
      stateChangeHandler = clientStub.onDidChangeState.firstCall.args[0];
    });

    it("should include state description in tooltip", () => {
      stateChangeHandler({ newState: mockLanguageClient.State.Running });

      const tooltip = statusBarItemStub.tooltip;
      assert.isDefined(tooltip);
      assert.isTrue(tooltip.supportThemeIcons);
      // New tooltip format uses "Ready" not "ready"
      assert.include(tooltip.value, "Ready");
    });

    it("reads as separate sentences to a screen reader", () => {
      const statusHandler = clientStub.onNotification.firstCall.args[1];
      statusHandler({
        health: "ok",
        quiescent: false,
        message: "Indexing classes",
      });
      assert.equal(
        statusBarItemStub.accessibilityInformation?.label,
        "Groovy: Working, Indexing. Activity: Indexing classes. Extension v0.4.8",
      );
      statusHandler({
        health: "ok",
        quiescent: false,
        message: "Downloading...",
      });
      assert.include(
        statusBarItemStub.accessibilityInformation?.label,
        "Activity: Downloading... Extension",
      );
    });

    it("names the server version once it is known", () => {
      assert.include(statusBarItemStub.tooltip?.value, "Extension v0.4.8");
      assert.notInclude(statusBarItemStub.tooltip?.value, "unknown");
      statusBarModule.getStatusBarManager()?.setServerVersion("0.5.4");
      assert.include(statusBarItemStub.tooltip?.value, "server v0.5.4");
    });

    it("should include progress message in tooltip when active", () => {
      const statusHandler = clientStub.onNotification.firstCall.args[1];
      statusHandler({
        health: "ok",
        quiescent: false,
        message: "Downloading dependencies...",
      });

      const tooltip = statusBarItemStub.tooltip;
      assert.ok(tooltip, "Tooltip should be defined");
      assert.include(tooltip.value, "Downloading dependencies");
    });

    it("should include restart button in tooltip", () => {
      stateChangeHandler({ newState: mockLanguageClient.State.Running });

      const tooltip = statusBarItemStub.tooltip;
      assert.ok(tooltip, "Tooltip should be defined");
      assert.include(tooltip.value, "groovy.restartServer");
    });

    it("should include reload button when ready", () => {
      stateChangeHandler({ newState: mockLanguageClient.State.Running });

      const tooltip = statusBarItemStub.tooltip;
      assert.ok(tooltip, "Tooltip should be defined");
      // New tooltip has Reload instead of check for updates inline
      assert.include(tooltip.value, "groovy.gradle.refresh");
    });

    it("trusts only the tooltip action commands", () => {
      stateChangeHandler({ newState: mockLanguageClient.State.Running });

      const tooltip = statusBarItemStub.tooltip;
      assert.ok(tooltip, "Tooltip should be defined");
      assert.deepEqual(tooltip.isTrusted, {
        enabledCommands: [
          "groovy.openLogs",
          "groovy.gradle.refresh",
          "groovy.restartServer",
          "groovy.stopServer",
        ],
      });
    });

    for (const [state, name, action, absentAction] of [
      [1, "stopped", "$(play) Start Server", "$(stop-circle) Stop Server"],
      [2, "starting", "$(stop-circle) Stop Server", "$(play) Start Server"],
      [3, "running", "$(stop-circle) Stop Server", "$(play) Start Server"],
    ] as const) {
      it(`preserves the intended action links while ${name}`, () => {
        stateChangeHandler({ newState: state });

        const tooltip = statusBarItemStub.tooltip;
        assert.ok(tooltip, "Tooltip should be defined");
        assert.include(tooltip.value, "Logs](command:groovy.openLogs");
        assert.include(
          tooltip.value,
          "Reload Workspace](command:groovy.gradle.refresh",
        );
        assert.include(tooltip.value, "Server](command:groovy.restartServer");
        assert.include(tooltip.value, action);
        assert.notInclude(tooltip.value, absentAction);
      });
    }
  });

  describe("tooltip literal text boundary", () => {
    const extensionVersion =
      "1.0.0\n[close](command:workbench.action.closeWindow)";
    const serverVersion =
      "1.0.0 [stop](command:groovy.stopServer?%5B%22unexpected%22%5D)";
    const activity =
      "**indexing** $(zap)\n[run](command:unexpected) <b>text</b>";

    beforeEach(() => {
      statusBarModule.registerStatusBarItem(clientStub, extensionVersion);
      statusBarModule.getStatusBarManager()?.setServerVersion(serverVersion);
      const statusHandler = clientStub.onNotification.firstCall.args[1];
      statusHandler({
        health: "ok",
        quiescent: false,
        message: activity,
      });
    });

    for (const [name, value] of [
      ["activity", activity],
      ["extension version", extensionVersion],
      ["server version", serverVersion],
    ]) {
      it(`renders Markdown-shaped ${name} through the literal text API`, () => {
        const tooltip = statusBarItemStub.tooltip;
        assert.ok(tooltip, "Tooltip should be defined");
        assert.isTrue(tooltip.appendText.calledWithMatch(sinon.match(value)));
        for (const call of tooltip.appendMarkdown.getCalls()) {
          assert.notInclude(call.args[0], value);
        }
      });
    }
  });

  describe("groovy/status notification handling", () => {
    let statusHandler: (notification: StatusNotification) => void;

    beforeEach(() => {
      // Add onNotification mock to client
      clientStub.onNotification = sinon
        .stub()
        .callsFake((method: string, handler: unknown) => {
          if (method === "groovy/status") {
            statusHandler = handler as (
              notification: StatusNotification,
            ) => void;
          }
          return { dispose: sinon.stub() };
        });

      statusBarModule.registerStatusBarItem();
      statusBarModule.setClient(clientStub);
    });

    it("shows an actionable notification only when errorCode and errorDetails are present", () => {
      const errorDetails = {
        type: "GRADLE_JDK_INCOMPATIBLE",
        gradleVersion: "7.4",
        jdkVersion: 21,
        suggestions: [],
      };
      statusHandler({
        health: "error",
        quiescent: true,
        errorCode: "GRADLE_JDK_INCOMPATIBLE",
      });
      assert.isTrue(showErrorNotificationStub.notCalled);

      statusHandler({
        health: "error",
        quiescent: true,
        errorCode: "GRADLE_JDK_INCOMPATIBLE",
        errorDetails,
      });
      assert.isTrue(
        showErrorNotificationStub.calledOnceWith(
          "GRADLE_JDK_INCOMPATIBLE",
          errorDetails,
        ),
      );
    });

    it("should register groovy/status notification handler", () => {
      assert.isTrue(
        clientStub.onNotification.calledWith("groovy/status", sinon.match.func),
      );
    });

    it("should transition to ready when health is ok and quiescent is true", () => {
      statusHandler({
        health: "ok",
        quiescent: true,
        message: "Ready",
      });

      assert.include(statusBarItemStub.text, "$(pass-filled)");
    });

    it("should transition to error when health is error", () => {
      statusHandler({
        health: "error",
        quiescent: true,
        message: "Build configuration error",
      });

      assert.include(statusBarItemStub.text, "$(error)");
    });

    it("should transition to degraded when health is warning", () => {
      statusHandler({
        health: "warning",
        quiescent: true,
        message: "Some dependencies could not be resolved",
      });

      assert.include(statusBarItemStub.text, "$(warning)");
    });

    it("should transition to indexing when not quiescent and message contains indexing", () => {
      statusHandler({
        health: "ok",
        quiescent: false,
        message: "Indexing 50/100 files",
        filesIndexed: 50,
        filesTotal: 100,
      });

      // Should show file counts in status bar
      assert.include(statusBarItemStub.text, "50/100");
    });

    it("should transition to resolving-deps when not quiescent and message contains dependencies", () => {
      statusHandler({
        health: "ok",
        quiescent: false,
        message: "Resolving dependencies...",
      });

      assert.include(statusBarItemStub.text, "Deps");
    });

    it("should show file counts during indexing", () => {
      statusHandler({
        health: "ok",
        quiescent: false,
        message: "Indexing 25/50 files",
        filesIndexed: 25,
        filesTotal: 50,
      });

      assert.include(statusBarItemStub.text, "25/50");
    });

    it("should clear file counts when quiescent", () => {
      // First set file counts
      statusHandler({
        health: "ok",
        quiescent: false,
        message: "Indexing 25/50 files",
        filesIndexed: 25,
        filesTotal: 50,
      });

      // Then transition to ready
      statusHandler({
        health: "ok",
        quiescent: true,
        message: "Ready",
      });

      // File counts should not be shown
      assert.notInclude(statusBarItemStub.text, "/");
      assert.include(statusBarItemStub.text, "$(pass-filled)");
    });

    it("should update progress message from groovy/status", () => {
      statusHandler({
        health: "ok",
        quiescent: false,
        message: "Indexing workspace files...",
      });

      const tooltip = statusBarItemStub.tooltip;
      assert.ok(tooltip, "Tooltip should be defined");
      assert.include(tooltip.value, "Indexing workspace files");
    });

    it("should handle missing optional fields", () => {
      // Minimal notification with only required fields
      statusHandler({
        health: "ok",
        quiescent: true,
      });

      assert.include(statusBarItemStub.text, "$(pass-filled)");
    });
  });
});
