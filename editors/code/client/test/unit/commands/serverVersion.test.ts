// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as sinon from "sinon";
import proxyquire from "proxyquire";

interface MockClient {
  sendRequest: sinon.SinonStub;
  initializeResult?: {
    serverInfo?: {
      name?: string;
      version?: string;
    };
    capabilities?: {
      executeCommandProvider?: {
        commands?: string[];
      };
    };
  };
}

describe("Server version commands (groovy.showVersion & groovy.reportIssue)", () => {
  function setup(initialClient?: MockClient) {
    let currentClient = initialClient;
    const handlers = new Map<string, () => Promise<void>>();
    const executeCommand = sinon.stub().resolves();
    const buildIssueBody = sinon.stub().returns("issue-body");
    const window = {
      showWarningMessage: sinon.stub(),
      showErrorMessage: sinon.stub(),
      showInformationMessage: sinon.stub(),
      withProgress: sinon.stub().callsFake((_options, task) => task()),
    };
    const vscodeMock = {
      commands: {
        registerCommand: (id: string, handler: () => Promise<void>) => {
          handlers.set(id, handler);
          return { dispose: () => {} };
        },
        executeCommand,
      },
      window,
      Uri: { parse: sinon.stub().callsFake((raw: string) => raw) },
      ProgressLocation: { Notification: 15 },
      version: "1.151.0",
    };

    const mod = proxyquire.noCallThru()("../../../src/commands/index", {
      vscode: vscodeMock,
      "vscode-languageclient": {
        ExecuteCommandRequest: { type: "workspace/executeCommand" },
      },
      "../utils/reportIssue": { buildIssueBody },
      "../server/client": {
        restartClient: sinon.stub().resolves(),
        stopClient: sinon.stub().resolves(),
        getClient: () => currentClient,
      },
      "../features/update/UpdateService": { UpdateService: class {} },
      "../ui/statusBar": {
        showStatusMenu: sinon.stub(),
        getStatusBarManager: () => undefined,
      },
      "./logLevel": {
        toggleDebugLogs: sinon.stub(),
        selectLogLevel: sinon.stub(),
      },
      "../java/commands": { registerJavaCommands: () => {} },
    });

    mod.registerCommands({
      subscriptions: [],
      extension: { packageJSON: { version: "0.5.5" } },
    });

    return {
      showVersion: handlers.get("groovy.showVersion")!,
      reportIssue: handlers.get("groovy.reportIssue")!,
      setClient: (next?: MockClient) => {
        currentClient = next;
      },
      window,
      buildIssueBody,
      executeCommand,
    };
  }

  it("reads initializeResult.serverInfo.version without sending groovy.version", async () => {
    const sendRequest = sinon.stub().resolves("legacy-should-not-be-called");
    const { showVersion, reportIssue, window, buildIssueBody } = setup({
      sendRequest,
      initializeResult: {
        serverInfo: { name: "gls", version: "0.5.5-dev+g1234567" },
        capabilities: {
          executeCommandProvider: { commands: ["groovy.version"] },
        },
      },
    });

    await showVersion();
    assert.ok(
      sendRequest.notCalled,
      "showVersion should not send workspace/executeCommand when serverInfo.version is present",
    );
    assert.ok(
      window.showInformationMessage.calledOnceWithExactly(
        "Groovy Language Server: 0.5.5-dev+g1234567",
        "OK",
      ),
    );

    await reportIssue();
    assert.ok(
      sendRequest.notCalled,
      "reportIssue should not send workspace/executeCommand when serverInfo.version is present",
    );
    assert.strictEqual(
      buildIssueBody.firstCall.args[0].serverVersion,
      "0.5.5-dev+g1234567",
    );
  });

  it("reads the new connection's initializeResult after a server restart", async () => {
    const firstSend = sinon.stub().resolves("first-legacy");
    const secondSend = sinon.stub().resolves("second-legacy");
    const { showVersion, reportIssue, setClient, window, buildIssueBody } =
      setup({
        sendRequest: firstSend,
        initializeResult: {
          serverInfo: { name: "gls", version: "0.5.4" },
        },
      });

    await showVersion();
    assert.ok(
      window.showInformationMessage.calledWithExactly(
        "Groovy Language Server: 0.5.4",
        "OK",
      ),
    );

    // Simulate restart producing a new LanguageClient instance.
    setClient({
      sendRequest: secondSend,
      initializeResult: {
        serverInfo: { name: "gls", version: "0.5.5" },
      },
    });

    await showVersion();
    assert.ok(
      window.showInformationMessage.calledWithExactly(
        "Groovy Language Server: 0.5.5",
        "OK",
      ),
    );

    await reportIssue();
    assert.strictEqual(buildIssueBody.firstCall.args[0].serverVersion, "0.5.5");
    assert.ok(firstSend.notCalled);
    assert.ok(secondSend.notCalled);
  });

  it("falls back to advertised groovy.version command when serverInfo is missing", async () => {
    const sendRequest = sinon.stub().resolves("0.4.8");
    const { showVersion, reportIssue, window, buildIssueBody } = setup({
      sendRequest,
      initializeResult: {
        capabilities: {
          executeCommandProvider: { commands: ["groovy.version"] },
        },
      },
    });

    await showVersion();
    assert.strictEqual(sendRequest.callCount, 1);
    assert.deepStrictEqual(sendRequest.firstCall.args, [
      "workspace/executeCommand",
      { command: "groovy.version", arguments: [] },
    ]);
    assert.ok(
      window.showInformationMessage.calledOnceWithExactly(
        "Groovy Language Server: 0.4.8",
        "OK",
      ),
    );

    await reportIssue();
    assert.strictEqual(sendRequest.callCount, 2);
    assert.strictEqual(buildIssueBody.firstCall.args[0].serverVersion, "0.4.8");
  });

  it("reports explicit unknown without sending groovy.version when neither serverInfo nor legacy command is advertised", async () => {
    const sendRequest = sinon.stub().resolves("should-not-be-called");
    const { showVersion, reportIssue, window, buildIssueBody } = setup({
      sendRequest,
      initializeResult: {
        capabilities: {
          executeCommandProvider: { commands: [] },
        },
      },
    });

    await showVersion();
    assert.ok(sendRequest.notCalled);
    assert.ok(
      window.showInformationMessage.calledOnceWithExactly(
        "Groovy Language Server: Unknown version",
        "OK",
      ),
    );

    await reportIssue();
    assert.ok(sendRequest.notCalled);
    assert.strictEqual(
      buildIssueBody.firstCall.args[0].serverVersion,
      "unknown",
    );
  });

  it("handles legacy groovy.version command failures without crashing reportIssue", async () => {
    const sendRequest = sinon.stub().rejects(new Error("boom"));
    const consoleError = sinon.stub(console, "error");
    try {
      const {
        showVersion,
        reportIssue,
        window,
        buildIssueBody,
        executeCommand,
      } = setup({
        sendRequest,
        initializeResult: {
          capabilities: {
            executeCommandProvider: { commands: ["groovy.version"] },
          },
        },
      });

      await showVersion();
      assert.ok(
        window.showErrorMessage.calledOnceWithExactly(
          "Failed to get server version: boom",
        ),
      );

      await reportIssue();
      assert.strictEqual(
        buildIssueBody.firstCall.args[0].serverVersion,
        "unknown",
      );
      assert.ok(executeCommand.calledOnceWith("vscode.open"));
    } finally {
      consoleError.restore();
    }
  });
});
