// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as sinon from "sinon";
import proxyquire from "proxyquire";

interface GroovyTestControllerType {
  new (
    context: unknown,
    executionService: unknown,
    itemRegistry: unknown,
    testService: unknown,
    coverageService?: unknown,
    initialBackgroundState?: "disconnected" | "pending" | "ready",
  ): {
    dispose: () => void;
    refreshTests: () => void;
    setAutomaticDiscoveryState: (
      state: "disconnected" | "pending" | "ready",
    ) => void;
  };
}

interface ExecutionServiceMock {
  runTests: sinon.SinonStub;
  debugTests: sinon.SinonStub;
  runTestsWithCoverage?: sinon.SinonStub;
}

interface TestServiceMock {
  isReady: sinon.SinonStub;
  discoverTestsInWorkspace: sinon.SinonStub;
}

interface VscodeMock {
  tests: {
    createTestController: sinon.SinonStub;
  };
  TestTag: new (id: string) => { id: string };
  commands: {
    registerCommand: sinon.SinonStub;
    executeCommand: sinon.SinonStub;
  };
  window: {
    showErrorMessage: sinon.SinonStub;
    showWarningMessage: sinon.SinonStub;
    showInformationMessage: sinon.SinonStub;
    visibleTextEditors: unknown[];
    activeTextEditor?: unknown;
  };
  workspace: {
    workspaceFolders: {
      uri: { toString: () => string };
      name: string;
      index: number;
    }[];
    getWorkspaceFolder: sinon.SinonStub;
    createFileSystemWatcher: sinon.SinonStub;
    onDidOpenTextDocument: sinon.SinonStub;
    onDidSaveTextDocument: sinon.SinonStub;
  };
  Range: new (start: unknown, end: unknown) => { start: unknown; end: unknown };
  Position: new (
    line: number,
    character: number,
  ) => { line: number; character: number };
  Uri: { parse: sinon.SinonStub };
  TestRunProfileKind: { Run: number; Debug: number; Coverage: number };
  TestRunRequest: new (include: unknown[]) => { include: unknown[] };
  CancellationTokenSource: new () => {
    token: unknown;
    dispose: sinon.SinonStub;
  };
}

interface TestControllerMock {
  createTestItem: sinon.SinonStub;
  items: {
    add: sinon.SinonStub;
    get: sinon.SinonStub;
    delete: sinon.SinonStub;
    replace: sinon.SinonStub;
    forEach: sinon.SinonStub;
  };
  createRunProfile: sinon.SinonStub;
  resolveHandler?: (item: unknown) => Promise<void>;
  refreshHandler?: () => Promise<void>;
}

describe("GroovyTestController", () => {
  let GroovyTestController: GroovyTestControllerType;
  let contextMock: { subscriptions: { push: sinon.SinonStub } };
  let executionServiceMock: ExecutionServiceMock;
  let itemRegistry: {
    registerSuite: sinon.SinonStub;
    registerFeature: sinon.SinonStub;
  };
  let testServiceMock: TestServiceMock;
  let vscodeMock: VscodeMock;
  let testControllerMock: TestControllerMock;
  let sandbox: sinon.SinonSandbox;
  let onChildLookup: ((parentId: string, childId: string) => void) | undefined;

  beforeEach(() => {
    sandbox = sinon.createSandbox();
    itemRegistry = {
      registerSuite: sandbox.stub(),
      registerFeature: sandbox.stub(),
    };
    onChildLookup = undefined;

    // Mock test items
    const testItemsMock = new Map();

    // Mock TestController
    testControllerMock = {
      createTestItem: sandbox
        .stub()
        .callsFake((id: string, label: string, uri?: unknown) => {
          const childrenMap = new Map();
          return {
            id,
            label,
            uri,
            range: undefined,
            children: {
              add: sandbox.stub().callsFake((item: { id: string }) => {
                childrenMap.set(item.id, item);
              }),
              get: sandbox.stub().callsFake((childId: string) => {
                const child = childrenMap.get(childId);
                onChildLookup?.(id, childId);
                return child;
              }),
              replace: sandbox.stub().callsFake(() => childrenMap.clear()),
            },
          };
        }),
      items: {
        add: sandbox.stub().callsFake((item: { id: string }) => {
          testItemsMock.set(item.id, item);
        }),
        get: sandbox.stub().callsFake((id: string) => testItemsMock.get(id)),
        delete: sandbox.stub().callsFake((id: string) => {
          testItemsMock.delete(id);
        }),
        replace: sandbox.stub().callsFake(() => {
          testItemsMock.clear();
        }),
        forEach: sandbox
          .stub()
          .callsFake((callback: (item: unknown) => void) => {
            testItemsMock.forEach(callback);
          }),
      },
      createRunProfile: sandbox.stub(),
      resolveHandler: undefined,
      refreshHandler: undefined,
    };

    // Mock VS Code API
    vscodeMock = {
      tests: {
        createTestController: sandbox.stub().returns(testControllerMock),
      },
      TestTag: class TestTag {
        constructor(public id: string) {}
      },
      commands: {
        registerCommand: sandbox
          .stub()
          .callsFake((_command: string, _handler: unknown) => {
            // Store the handler for testing
            return { dispose: sandbox.stub() };
          }),
        executeCommand: sandbox.stub().resolves(),
      },
      window: {
        showErrorMessage: sandbox.stub(),
        showWarningMessage: sandbox.stub(),
        showInformationMessage: sandbox.stub(),
        visibleTextEditors: [],
      },
      workspace: {
        workspaceFolders: [
          {
            uri: { toString: () => "file:///workspace" },
            name: "test-workspace",
            index: 0,
          },
        ],
        // Mock getWorkspaceFolder to return undefined for external URIs
        getWorkspaceFolder: sandbox
          .stub()
          .callsFake((uri: { toString: () => string }) => {
            const uriStr = uri.toString();
            if (uriStr.startsWith("file:///workspace")) {
              return {
                uri: { toString: () => "file:///workspace" },
                name: "test-workspace",
                index: 0,
              };
            }
            return undefined; // External file
          }),
        createFileSystemWatcher: sandbox.stub().returns({
          onDidCreate: sandbox.stub().returns({ dispose: sandbox.stub() }),
          onDidChange: sandbox.stub().returns({ dispose: sandbox.stub() }),
          onDidDelete: sandbox.stub().returns({ dispose: sandbox.stub() }),
          dispose: sandbox.stub(),
        }),
        onDidOpenTextDocument: sandbox
          .stub()
          .returns({ dispose: sandbox.stub() }),
        onDidSaveTextDocument: sandbox
          .stub()
          .returns({ dispose: sandbox.stub() }),
      },
      TestRunProfileKind: {
        Run: 1,
        Debug: 2,
        Coverage: 3,
      },
      Uri: {
        parse: sandbox.stub().callsFake((uri: string) => ({
          toString: () => uri,
          fsPath: uri.replace("file://", ""),
        })),
      },
      Range: class {
        constructor(
          public start: unknown,
          public end: unknown,
        ) {}
      },
      Position: class {
        constructor(
          public line: number,
          public character: number,
        ) {}
      },
      TestRunRequest: class {
        constructor(public include: unknown[]) {}
      },
      CancellationTokenSource: class {
        token = {};
        dispose = sandbox.stub();
      },
    };

    // Mock context
    contextMock = {
      subscriptions: {
        push: sandbox.stub(),
      },
    };

    // Mock execution service
    executionServiceMock = {
      runTests: sandbox.stub().resolves(),
      debugTests: sandbox.stub().resolves(),
      runTestsWithCoverage: sandbox.stub().resolves(),
    };

    // Mock test service
    testServiceMock = {
      isReady: sandbox.stub().returns(true),
      discoverTestsInWorkspace: sandbox.stub().resolves([]),
    };

    // Load GroovyTestController with mocks
    const module = (
      proxyquire as {
        noCallThru: () => (
          path: string,
          stubs: unknown,
        ) => { GroovyTestController: GroovyTestControllerType };
      }
    ).noCallThru()("../../../../src/features/testing/GroovyTestController", {
      vscode: vscodeMock,
    });
    GroovyTestController = module.GroovyTestController;
  });

  afterEach(() => {
    sandbox.restore();
  });

  describe("command input boundary", () => {
    const suite = "example.ExampleSpec";
    const feature = "  keeps v1.2 and   spaces  ";
    const uri = "file:///workspace/ExampleSpec.groovy";
    const modes = ["run", "debug", "runWithCoverage"] as const;
    let controller: { dispose: () => void };
    const coverageService = {};

    beforeEach(() => {
      sandbox.useFakeTimers();
      controller = new GroovyTestController(
        contextMock,
        executionServiceMock,
        itemRegistry,
        testServiceMock,
        coverageService,
      );
    });

    afterEach(() => controller.dispose());

    function handler(mode: (typeof modes)[number]) {
      const registration = vscodeMock.commands.registerCommand
        .getCalls()
        .find((call) => call.args[0] === `groovy.test.${mode}`);
      assert.ok(registration);
      return registration.args[1] as (input?: unknown) => Promise<void>;
    }

    function assertNoExecution() {
      assert.equal(executionServiceMock.runTests.callCount, 0);
      assert.equal(executionServiceMock.debugTests.callCount, 0);
      assert.equal(
        executionServiceMock.runTestsWithCoverage?.callCount ?? 0,
        0,
      );
    }

    async function discoverTests(sourceUri = uri) {
      testServiceMock.discoverTestsInWorkspace.resolves([
        { suite, uri: sourceUri, line: 1, tests: [{ test: feature, line: 2 }] },
      ]);
      assert.ok(testControllerMock.refreshHandler);
      await testControllerMock.refreshHandler();
    }

    it("registers a suite extending a base spec without a complete feature snapshot", async () => {
      testServiceMock.discoverTestsInWorkspace.resolves([
        {
          suite,
          uri,
          line: 1,
          tests: [{ test: feature, line: 2 }],
          inheritsTests: true,
        },
      ]);
      assert.ok(testControllerMock.refreshHandler);
      await testControllerMock.refreshHandler();
      const suiteItem = testControllerMock.items.get(suite);
      assert.ok(
        itemRegistry.registerSuite.calledOnceWithExactly(
          suiteItem,
          suite,
          undefined,
        ),
      );
    });

    it("records raw discovery names and an explicit complete feature snapshot", async () => {
      await discoverTests();
      const suiteItem = testControllerMock.items.get(suite);
      const featureItem = suiteItem.children.get(`${suite}.${feature}`);
      assert.ok(
        itemRegistry.registerFeature.calledOnceWithExactly(
          featureItem,
          feature,
        ),
      );
      assert.ok(
        itemRegistry.registerSuite.calledOnceWithExactly(suiteItem, suite, [
          featureItem,
        ]),
      );
      assert.equal(
        suiteItem.canResolveChildren,
        true,
        "lazy loading is not completeness evidence",
      );
    });

    it("marks an on-the-fly suite incomplete and preserves its literal feature name", async () => {
      await handler("run")({ suite, test: feature, uri });
      const suiteItem = testControllerMock.items.get(suite);
      const featureItem = suiteItem.children.get(`${suite}.${feature}`);
      assert.ok(
        itemRegistry.registerFeature.calledWithExactly(featureItem, feature),
      );
      assert.ok(
        itemRegistry.registerSuite.alwaysCalledWithExactly(
          suiteItem,
          suite,
          undefined,
        ),
      );
    });

    it("invalidates completeness when a command adds an undiscovered feature", async () => {
      await discoverTests();
      await handler("run")({ suite, test: "new literal.name", uri });
      const suiteItem = testControllerMock.items.get(suite);
      assert.ok(
        itemRegistry.registerSuite.calledWithExactly(suiteItem, suite, [
          suiteItem.children.get(`${suite}.${feature}`),
        ]),
      );
      assert.ok(
        itemRegistry.registerSuite.calledWithExactly(
          suiteItem,
          suite,
          undefined,
        ),
      );
    });

    for (const mode of modes) {
      it(`guides a no-argument ${mode} call without selecting the active file`, async () => {
        vscodeMock.window.activeTextEditor = { document: { uri } };
        await handler(mode)();
        assert.equal(vscodeMock.window.showInformationMessage.callCount, 1);
        assert.match(
          vscodeMock.window.showInformationMessage.firstCall.args[0],
          /Test Explorer.*CodeLens/,
        );
        assert.ok(
          vscodeMock.window.showInformationMessage.firstCall.args[0].includes(
            mode === "runWithCoverage"
              ? "Run with Coverage"
              : mode === "debug"
                ? "Debug"
                : "Run",
          ),
        );
        assertNoExecution();
        assert.equal(testServiceMock.discoverTestsInWorkspace.callCount, 0);
      });

      for (const [name, input] of [
        ["null", null],
        ["a primitive", 42],
        ["an array", []],
        ["missing fields", {}],
        ["a numeric suite", { suite: 42, test: "*" }],
        ["a blank suite", { suite: " ", test: "*" }],
        ["a missing test", { suite }],
        ["an object test", { suite, test: {} }],
        ["a blank test", { suite, test: " " }],
        ["a numeric URI", { suite, test: feature, uri: 42 }],
        ["a null URI", { suite, test: feature, uri: null }],
        ["an empty URI", { suite, test: feature, uri: "" }],
      ] as const) {
        it(`rejects ${name} for ${mode} without executing or discovering tests`, async () => {
          await discoverTests();
          testServiceMock.discoverTestsInWorkspace.resetHistory();
          await handler(mode)(input);
          assert.equal(vscodeMock.window.showErrorMessage.callCount, 1);
          assertNoExecution();
          assert.equal(testServiceMock.discoverTestsInWorkspace.callCount, 0);
        });
      }

      it(`handles a URI parsing error for ${mode} without execution`, async () => {
        vscodeMock.Uri.parse
          .withArgs("invalid URI")
          .throws(new Error("Invalid URI"));
        await handler(mode)({ suite, test: feature, uri: "invalid URI" });
        assert.equal(vscodeMock.window.showErrorMessage.callCount, 1);
        assertNoExecution();
      });

      for (const test of [feature, "*"]) {
        it(`preserves the exact ${test === "*" ? "suite" : "Spock feature"} target for ${mode}`, async () => {
          await discoverTests();
          await handler(mode)({
            suite,
            test,
            uri,
            framework: "SPOCK",
            debug: true,
          });
          const expected =
            mode === "run"
              ? executionServiceMock.runTests
              : mode === "debug"
                ? executionServiceMock.debugTests
                : executionServiceMock.runTestsWithCoverage;
          assert.ok(expected);
          assert.equal(expected.callCount, 1);
          const request = expected.firstCall.args[0];
          assert.equal(request.include.length, 1);
          assert.equal(
            request.include[0].id,
            test === "*" ? suite : `${suite}.${feature}`,
          );
          assert.equal(request.include[0].uri.toString(), uri);
          assert.equal(
            executionServiceMock.runTests.callCount,
            mode === "run" ? 1 : 0,
          );
          assert.equal(
            executionServiceMock.debugTests.callCount,
            mode === "debug" ? 1 : 0,
          );
          assert.equal(
            executionServiceMock.runTestsWithCoverage?.callCount,
            mode === "runWithCoverage" ? 1 : 0,
          );
        });
      }
    }

    for (const missing of ["service", "capability"]) {
      it(`refuses coverage when its ${missing} is unavailable`, async () => {
        controller.dispose();
        if (missing === "capability") {
          delete executionServiceMock.runTestsWithCoverage;
        }
        controller = new GroovyTestController(
          contextMock,
          executionServiceMock,
          itemRegistry,
          testServiceMock,
          missing === "service" ? undefined : coverageService,
        );
        await discoverTests();
        const registrations = vscodeMock.commands.registerCommand
          .getCalls()
          .filter((call) => call.args[0] === "groovy.test.runWithCoverage");
        const callback = registrations[registrations.length - 1].args[1];
        await callback({ suite, test: feature, uri });
        assert.equal(vscodeMock.window.showErrorMessage.callCount, 1);
        assertNoExecution();
      });
    }

    for (const cached of [true, false]) {
      for (const test of [feature, "*", "not discovered"]) {
        it(`refuses a different cached URI (${cached ? "before" : "after"} discovery, ${test})`, async () => {
          if (cached) await discoverTests();
          else {
            testServiceMock.discoverTestsInWorkspace.resolves([
              { suite, uri, line: 1, tests: [{ test: feature, line: 2 }] },
            ]);
          }
          const originalSuite = testControllerMock.items.get(suite);
          await handler("runWithCoverage")({
            suite,
            test,
            uri: "file:///workspace/OtherSpec.groovy",
          });
          assert.equal(vscodeMock.window.showErrorMessage.callCount, 1);
          assertNoExecution();
          const currentSuite = testControllerMock.items.get(suite);
          assert.equal(currentSuite.uri.toString(), uri);
          if (cached) assert.equal(currentSuite, originalSuite);
        });
      }
    }

    it("accepts a legacy target without an optional URI", async () => {
      await discoverTests();
      await handler("runWithCoverage")({ suite, test: feature });
      assert.equal(executionServiceMock.runTestsWithCoverage?.callCount, 1);
      assert.equal(vscodeMock.window.showErrorMessage.callCount, 0);
    });

    it("checks the selected child URI as well as its suite URI", async () => {
      await discoverTests();
      const item = testControllerMock.items
        .get(suite)
        .children.get(`${suite}.${feature}`);
      item.uri = vscodeMock.Uri.parse("file:///workspace/OtherSpec.groovy");
      await handler("runWithCoverage")({ suite, test: feature, uri });
      assert.equal(vscodeMock.window.showErrorMessage.callCount, 1);
      assertNoExecution();
    });

    describe("fallback cache ownership", () => {
      for (const timing of ["synchronous", "microtask"]) {
        it(`preserves another discovery's suite at the ${timing} retry boundary`, async () => {
          await discoverTests();
          testServiceMock.discoverTestsInWorkspace.resolves([
            { suite, uri, line: 1, tests: [] },
          ]);
          const replacement = testControllerMock.createTestItem(
            suite,
            "OtherSpec",
            vscodeMock.Uri.parse("file:///workspace/OtherSpec.groovy"),
          );
          let lookups = 0;
          let pendingInstall: Promise<void> | undefined;
          onChildLookup = () => {
            if (++lookups === 2) {
              const install = () => {
                testControllerMock.items.add(replacement);
              };
              if (timing === "microtask")
                pendingInstall = Promise.resolve().then(install);
              else install();
            }
          };
          await handler("runWithCoverage")({ suite, test: "new feature", uri });
          await pendingInstall;
          assert.equal(testControllerMock.items.get(suite), replacement);
          if (timing === "synchronous") {
            assert.equal(vscodeMock.window.showErrorMessage.callCount, 1);
            assertNoExecution();
          }
          for (const call of executionServiceMock.runTestsWithCoverage?.getCalls() ??
            []) {
            assert.equal(call.args[0].include[0].uri.toString(), uri);
          }
        });
      }

      it("refuses a mismatched child installed before fallback reuse", async () => {
        await discoverTests();
        testServiceMock.discoverTestsInWorkspace.resolves([
          { suite, uri, line: 1, tests: [] },
        ]);
        const child = testControllerMock.createTestItem(
          `${suite}.new feature`,
          "new feature",
          vscodeMock.Uri.parse("file:///workspace/OtherSpec.groovy"),
        );
        let lookups = 0;
        onChildLookup = () => {
          if (++lookups === 2) {
            testControllerMock.items.get(suite).children.add(child);
          }
        };
        await handler("runWithCoverage")({ suite, test: "new feature", uri });
        assert.equal(vscodeMock.window.showErrorMessage.callCount, 1);
        assertNoExecution();
        assert.equal(
          testControllerMock.items.get(suite).children.get(child.id),
          child,
        );
      });
    });
  });

  describe("discovery lifecycle", () => {
    let clock: sinon.SinonFakeTimers;
    let controller: InstanceType<GroovyTestControllerType>;

    beforeEach(() => {
      clock = sandbox.useFakeTimers();
    });

    afterEach(() => {
      controller?.dispose();
    });

    function createController() {
      controller = new GroovyTestController(
        contextMock,
        executionServiceMock,
        itemRegistry,
        testServiceMock,
      );
      return controller;
    }

    it("waits for readiness across startup, editor, file and tree discovery", async () => {
      testServiceMock.isReady.returns(false);
      const uri = { fsPath: "/workspace/StartupSpec.groovy" };
      vscodeMock.window.visibleTextEditors = [{ document: { uri } }];
      const errors = sandbox.stub(console, "error");
      createController();

      const watcher = vscodeMock.workspace.createFileSystemWatcher.firstCall
        .returnValue as Record<
        "onDidCreate" | "onDidChange" | "onDidDelete",
        sinon.SinonStub
      >;
      for (const event of [
        watcher.onDidCreate,
        watcher.onDidChange,
        watcher.onDidDelete,
      ]) {
        event.firstCall.args[0]();
      }
      vscodeMock.workspace.onDidOpenTextDocument.firstCall.args[0]({ uri });
      vscodeMock.workspace.onDidSaveTextDocument.firstCall.args[0]({ uri });
      await testControllerMock.resolveHandler!(undefined);
      await testControllerMock.refreshHandler!();
      await clock.tickAsync(3000);

      sinon.assert.notCalled(testServiceMock.discoverTestsInWorkspace);
      sinon.assert.notCalled(testControllerMock.items.replace);
      sinon.assert.notCalled(errors);
      assert.strictEqual(clock.countTimers(), 0);
    });

    it("discovers the workspace after readiness and each successful restart", async () => {
      testServiceMock.isReady.returns(false);
      createController();
      await clock.tickAsync(3000);
      sinon.assert.notCalled(testServiceMock.discoverTestsInWorkspace);

      testServiceMock.isReady.returns(true);
      controller.refreshTests();
      await clock.tickAsync(300);
      sinon.assert.calledOnceWithExactly(
        testServiceMock.discoverTestsInWorkspace,
        "file:///workspace",
      );

      testServiceMock.isReady.returns(false);
      controller.refreshTests();
      await clock.tickAsync(3000);
      sinon.assert.calledOnce(testServiceMock.discoverTestsInWorkspace);
      testServiceMock.isReady.returns(true);
      controller.refreshTests();
      await clock.tickAsync(300);
      sinon.assert.calledTwice(testServiceMock.discoverTestsInWorkspace);
    });

    it("discovers once when the retained Ready state arrives at registration", async () => {
      controller = new GroovyTestController(
        contextMock,
        executionServiceMock,
        itemRegistry,
        testServiceMock,
        undefined,
        "disconnected",
      );
      await clock.tickAsync(300);
      sinon.assert.notCalled(testServiceMock.discoverTestsInWorkspace);
      controller.setAutomaticDiscoveryState("ready");
      controller.setAutomaticDiscoveryState("ready");
      await clock.tickAsync(300);
      sinon.assert.calledOnce(testServiceMock.discoverTestsInWorkspace);
    });

    /** The value that selects the manifest's welcome text for the Testing view. */
    const shownDiscoveryState = (): unknown =>
      vscodeMock.commands.executeCommand
        .getCalls()
        .filter(
          ({ args }) =>
            args[0] === "setContext" && args[1] === "groovy.testDiscovery",
        )
        .at(-1)?.args[2];

    it("coalesces startup editor and file events until semantic readiness", async () => {
      const uri = { fsPath: "/workspace/StartupSpec.groovy" };
      vscodeMock.window.visibleTextEditors = [{ document: { uri } }];
      createController().setAutomaticDiscoveryState("pending");
      const watcher = vscodeMock.workspace.createFileSystemWatcher.firstCall
        .returnValue as Record<
        "onDidCreate" | "onDidChange" | "onDidDelete",
        sinon.SinonStub
      >;
      for (const event of [
        watcher.onDidCreate,
        watcher.onDidChange,
        watcher.onDidDelete,
      ]) {
        event.firstCall.args[0]();
      }
      vscodeMock.workspace.onDidOpenTextDocument.firstCall.args[0]({ uri });
      vscodeMock.workspace.onDidSaveTextDocument.firstCall.args[0]({ uri });
      await testControllerMock.resolveHandler!(undefined);
      await clock.tickAsync(60_000);
      sinon.assert.notCalled(testServiceMock.discoverTestsInWorkspace);
      sinon.assert.notCalled(testControllerMock.items.replace);
      assert.strictEqual(shownDiscoveryState(), "pending");
      controller.setAutomaticDiscoveryState("ready");
      controller.setAutomaticDiscoveryState("ready");
      await clock.tickAsync(300);
      sinon.assert.calledOnce(testServiceMock.discoverTestsInWorkspace);
      assert.strictEqual(shownDiscoveryState(), "ready");
    });

    it("tells the empty Testing view which wait it is in", () => {
      controller = new GroovyTestController(
        contextMock,
        executionServiceMock,
        itemRegistry,
        testServiceMock,
        undefined,
        "disconnected",
      );
      assert.strictEqual(shownDiscoveryState(), "disconnected");
      controller.setAutomaticDiscoveryState("pending");
      assert.strictEqual(shownDiscoveryState(), "pending");
      controller.setAutomaticDiscoveryState("ready");
      assert.strictEqual(shownDiscoveryState(), "ready");
    });

    it("keeps explicit refresh and run available while waiting", async () => {
      const suite = "example.StartupSpec";
      testServiceMock.discoverTestsInWorkspace.resolves([
        {
          suite,
          uri: "file:///workspace/StartupSpec.groovy",
          line: 1,
          tests: [],
        },
      ]);
      createController().setAutomaticDiscoveryState("pending");
      await testControllerMock.refreshHandler!();
      const command = vscodeMock.commands.registerCommand
        .getCalls()
        .find((call) => call.args[0] === "groovy.test.runAll");
      assert.ok(command);
      await command.args[1]();
      sinon.assert.calledTwice(testServiceMock.discoverTestsInWorkspace);
      sinon.assert.calledOnce(executionServiceMock.runTests);
      await clock.tickAsync(60_000);
      sinon.assert.calledTwice(testServiceMock.discoverTestsInWorkspace);
    });

    it("does not apply automatic discovery from a retired connection", async () => {
      let complete!: (suites: unknown[]) => void;
      testServiceMock.discoverTestsInWorkspace.onFirstCall().returns(
        new Promise((resolve) => {
          complete = resolve;
        }),
      );
      createController().refreshTests();
      await clock.tickAsync(300);
      controller.setAutomaticDiscoveryState("disconnected");
      controller.setAutomaticDiscoveryState("pending");
      complete([]);
      await clock.tickAsync(60_000);
      sinon.assert.notCalled(testControllerMock.items.replace);
      controller.setAutomaticDiscoveryState("ready");
      await clock.tickAsync(300);
      sinon.assert.calledTwice(testServiceMock.discoverTestsInWorkspace);
      sinon.assert.calledOnce(testControllerMock.items.replace);
    });

    it("rejects a previous automatic discovery if pending and Ready arrive in the same turn", async () => {
      let complete!: (suites: unknown[]) => void;
      testServiceMock.discoverTestsInWorkspace.onFirstCall().returns(
        new Promise((resolve) => {
          complete = resolve;
        }),
      );
      createController().refreshTests();
      await clock.tickAsync(300);
      controller.setAutomaticDiscoveryState("pending");
      controller.setAutomaticDiscoveryState("ready");
      complete([]);
      await clock.tickAsync(0);
      sinon.assert.notCalled(testControllerMock.items.replace);
      await clock.tickAsync(300);
      sinon.assert.calledTwice(testServiceMock.discoverTestsInWorkspace);
      sinon.assert.calledOnce(testControllerMock.items.replace);
    });

    it("rechecks readiness when a queued refresh runs", async () => {
      createController().refreshTests();
      testServiceMock.isReady.returns(false);
      await clock.tickAsync(300);
      sinon.assert.notCalled(testServiceMock.discoverTestsInWorkspace);
    });

    for (const command of ["runAll", "runCurrentFile"] as const) {
      it(`runs ${command} after slow discovery overtakes a queued refresh`, async () => {
        const uri = "file:///workspace/ExampleSpec.groovy";
        const suite = "example.ExampleSpec";
        const otherSuite = "example.OtherSpec";
        let complete!: (suites: unknown[]) => void;
        testServiceMock.discoverTestsInWorkspace.onFirstCall().returns(
          new Promise((resolve) => {
            complete = resolve;
          }),
        );
        vscodeMock.window.activeTextEditor = {
          document: { uri: vscodeMock.Uri.parse(uri) },
        };
        createController().refreshTests();
        const registration = vscodeMock.commands.registerCommand
          .getCalls()
          .find((call) => call.args[0] === `groovy.test.${command}`);
        assert.ok(registration);

        const run = registration.args[1]();
        sinon.assert.calledOnce(testServiceMock.discoverTestsInWorkspace);
        await clock.tickAsync(300);
        complete([
          { suite, uri, line: 1, tests: [{ test: "works", line: 2 }] },
          {
            suite: otherSuite,
            uri: "file:///workspace/OtherSpec.groovy",
            line: 1,
            tests: [],
          },
        ]);
        await run;

        sinon.assert.calledOnce(executionServiceMock.runTests);
        sinon.assert.calledOnce(testServiceMock.discoverTestsInWorkspace);
        const request = executionServiceMock.runTests.firstCall.args[0];
        assert.deepStrictEqual(
          request.include.map((item: { id: string }) => item.id),
          command === "runAll" ? [suite, otherSuite] : [suite],
        );
        sinon.assert.notCalled(vscodeMock.window.showInformationMessage);
        sinon.assert.notCalled(vscodeMock.window.showWarningMessage);
        assert.strictEqual(clock.countTimers(), 0);
      });
    }

    for (const command of ["runAll", "runCurrentFile"] as const) {
      it(`runs ${command} when a refresh supersedes its in-flight discovery`, async () => {
        const uri = "file:///workspace/ExampleSpec.groovy";
        const suite = "example.ExampleSpec";
        const suites = [
          { suite, uri, line: 1, tests: [{ test: "works", line: 2 }] },
        ];
        let complete!: (suites: unknown[]) => void;
        testServiceMock.discoverTestsInWorkspace.onFirstCall().returns(
          new Promise((resolve) => {
            complete = resolve;
          }),
        );
        testServiceMock.discoverTestsInWorkspace
          .onSecondCall()
          .resolves(suites);
        vscodeMock.window.activeTextEditor = {
          document: { uri: vscodeMock.Uri.parse(uri) },
        };
        createController();
        const registration = vscodeMock.commands.registerCommand
          .getCalls()
          .find((call) => call.args[0] === `groovy.test.${command}`);
        assert.ok(registration);

        const run = registration.args[1]();
        sinon.assert.calledOnce(testServiceMock.discoverTestsInWorkspace);
        // A file event refreshes the tree while the request is in flight.
        controller.refreshTests();
        complete(suites);
        await run;

        sinon.assert.calledTwice(testServiceMock.discoverTestsInWorkspace);
        sinon.assert.calledOnce(executionServiceMock.runTests);
        const request = executionServiceMock.runTests.firstCall.args[0];
        assert.deepStrictEqual(
          request.include.map((item: { id: string }) => item.id),
          [suite],
        );
        sinon.assert.notCalled(vscodeMock.window.showWarningMessage);
      });
    }

    for (const command of ["runAll", "runCurrentFile"] as const) {
      it(`gives up ${command} after three consecutive supersessions`, async () => {
        const uri = "file:///workspace/ExampleSpec.groovy";
        const suite = "example.StaleSpec";
        // Every attempt is superseded by a refresh while its request is in flight.
        testServiceMock.discoverTestsInWorkspace.callsFake(async () => {
          controller.refreshTests();
          return [{ suite, uri, line: 1, tests: [{ test: "works", line: 2 }] }];
        });
        vscodeMock.window.activeTextEditor = {
          document: { uri: vscodeMock.Uri.parse(uri) },
        };
        createController();
        const registration = vscodeMock.commands.registerCommand
          .getCalls()
          .find((call) => call.args[0] === `groovy.test.${command}`);
        assert.ok(registration);

        await registration.args[1]();

        sinon.assert.calledThrice(testServiceMock.discoverTestsInWorkspace);
        sinon.assert.calledOnceWithExactly(
          vscodeMock.window.showWarningMessage,
          "Test discovery was interrupted by repeated refreshes. Try running the tests again.",
        );
        sinon.assert.notCalled(executionServiceMock.runTests);
        assert.strictEqual(
          testControllerMock.items.get(suite),
          undefined,
          "a superseded snapshot must not be applied",
        );
      });
    }

    it("does not retry a disposed discovery for a command", async () => {
      let complete!: (suites: unknown[]) => void;
      testServiceMock.discoverTestsInWorkspace.onFirstCall().returns(
        new Promise((resolve) => {
          complete = resolve;
        }),
      );
      createController();
      const registration = vscodeMock.commands.registerCommand
        .getCalls()
        .find((call) => call.args[0] === "groovy.test.runAll");
      assert.ok(registration);
      const run = registration.args[1]();
      controller.dispose();
      complete([]);
      await run;
      sinon.assert.calledOnce(testServiceMock.discoverTestsInWorkspace);
      sinon.assert.notCalled(executionServiceMock.runTests);
    });

    it("cancels queued discovery and rejects new refreshes after disposal", async () => {
      createController().refreshTests();
      controller.dispose();
      controller.refreshTests();
      await clock.tickAsync(300);
      await testControllerMock.resolveHandler!(undefined);
      sinon.assert.notCalled(testServiceMock.discoverTestsInWorkspace);
      assert.strictEqual(clock.countTimers(), 0);
    });

    it("does not replace the tree after an in-flight discovery is disposed", async () => {
      let complete!: (suites: unknown[]) => void;
      testServiceMock.discoverTestsInWorkspace.returns(
        new Promise((resolve) => {
          complete = resolve;
        }),
      );
      createController();
      const discovery = testControllerMock.resolveHandler!(undefined);
      controller.dispose();
      complete([]);
      await discovery;
      sinon.assert.notCalled(testControllerMock.items.replace);
    });

    it("does not publish a previous discovery after a restart refresh", async () => {
      let complete!: (suites: unknown[]) => void;
      testServiceMock.discoverTestsInWorkspace.onFirstCall().returns(
        new Promise((resolve) => {
          complete = resolve;
        }),
      );
      createController();
      const discovery = testControllerMock.resolveHandler!(undefined);
      controller.refreshTests();
      complete([]);
      await discovery;
      sinon.assert.notCalled(testControllerMock.items.replace);
      await clock.tickAsync(300);
      sinon.assert.calledTwice(testServiceMock.discoverTestsInWorkspace);
      sinon.assert.calledOnce(testControllerMock.items.replace);
    });

    it("reports a failed ready-client request and preserves the previous tree", async () => {
      const failure = new Error("test discovery request failed");
      testServiceMock.discoverTestsInWorkspace.rejects(failure);
      const errors = sandbox.stub(console, "error");
      createController();
      await testControllerMock.resolveHandler!(undefined);
      sinon.assert.calledOnceWithExactly(
        errors,
        "Failed to discover tests:",
        failure,
      );
      sinon.assert.notCalled(testControllerMock.items.replace);
    });

    it("reports server unavailability when a user runs a stale test item", async () => {
      testServiceMock.isReady.returns(false);
      createController();
      testControllerMock.items.get.returns({
        id: "ExampleSpec",
        uri: { toString: () => "file:///workspace/ExampleSpec.groovy" },
      });
      const command = vscodeMock.commands.registerCommand
        .getCalls()
        .find((call) => call.args[0] === "groovy.test.run");
      assert.ok(command);
      await command.args[1]({ suite: "ExampleSpec", test: "*" });
      sinon.assert.calledOnceWithExactly(
        vscodeMock.window.showErrorMessage,
        "Groovy Language Server is not running",
      );
      sinon.assert.notCalled(executionServiceMock.runTests);
    });

    it("does not report an empty workspace or run stale items after discovery fails", async () => {
      const failure = new Error("discovery request failed");
      testServiceMock.discoverTestsInWorkspace.rejects(failure);
      const errors = sandbox.stub(console, "error");
      createController();
      const command = vscodeMock.commands.registerCommand
        .getCalls()
        .find((call) => call.args[0] === "groovy.test.runAll");
      assert.ok(command);
      await command.args[1]();
      sinon.assert.calledOnceWithExactly(
        errors,
        "Failed to discover tests:",
        failure,
      );
      sinon.assert.notCalled(vscodeMock.window.showInformationMessage);
      sinon.assert.notCalled(executionServiceMock.runTests);
    });
  });

  describe("runTestCommand with external files", () => {
    let _controller: { dispose: () => void };

    it("should show warning for external file and not run test", async () => {
      // Arrange
      _controller = new GroovyTestController(
        contextMock,
        executionServiceMock,
        itemRegistry,
        testServiceMock,
      );

      const externalUri =
        "file:///Users/adsc/dev/refs/jenkins-spock/ExternalSpec.groovy";
      const suiteName = "com.example.ExternalSpec";
      const testName = "should work from external file";
      const args = {
        uri: externalUri,
        suite: suiteName,
        test: testName,
      };

      // Get the registered command handler
      const registerCommandCalls =
        vscodeMock.commands.registerCommand.getCalls();
      const runTestCall = registerCommandCalls.find(
        (call: sinon.SinonSpyCall) => call.args[0] === "groovy.test.run",
      );
      assert.ok(runTestCall, "groovy.test.run command should be registered");
      const runTestHandler = runTestCall.args[1];

      // Act
      await runTestHandler(args);

      // Assert
      // Should show warning message for external file (TODO #714)
      assert.ok(
        vscodeMock.window.showWarningMessage.calledOnce,
        "Should show warning message for external file",
      );

      // Should NOT run tests for external files
      assert.ok(
        executionServiceMock.runTests.notCalled,
        "Should not attempt to run tests for external file",
      );
    });

    it("should use existing test item if found in workspace", async () => {
      // Arrange
      _controller = new GroovyTestController(
        contextMock,
        executionServiceMock,
        itemRegistry,
        testServiceMock,
      );

      const workspaceUri =
        "file:///workspace/src/test/groovy/WorkspaceSpec.groovy";
      const suiteName = "com.example.WorkspaceSpec";
      const testName = "should work from workspace";

      // Pre-populate the test tree with a workspace test
      testServiceMock.discoverTestsInWorkspace.resolves([
        {
          uri: workspaceUri,
          suite: suiteName,
          line: 5,
          tests: [{ test: testName, line: 10 }],
        },
      ]);

      // Manually trigger discovery
      if (testControllerMock.resolveHandler) {
        await testControllerMock.resolveHandler(undefined);
      }

      const args = {
        uri: workspaceUri,
        suite: suiteName,
        test: testName,
      };

      // Get the registered command handler
      const registerCommandCalls =
        vscodeMock.commands.registerCommand.getCalls();
      const runTestCall = registerCommandCalls.find(
        (call) => call.args[0] === "groovy.test.run",
      );
      assert.ok(runTestCall, "groovy.test.run command should be registered");
      const runTestHandler = runTestCall.args[1] as (
        args: unknown,
      ) => Promise<void>;

      // Act
      await runTestHandler(args);

      // Assert
      assert.ok(
        vscodeMock.window.showErrorMessage.notCalled,
        "Should not show error message when workspace test is found",
      );

      assert.ok(
        executionServiceMock.runTests.calledOnce,
        "Should call runTests once",
      );
    });

    it("should handle missing suite name gracefully", async () => {
      // Arrange
      _controller = new GroovyTestController(
        contextMock,
        executionServiceMock,
        itemRegistry,
        testServiceMock,
      );

      const externalUri =
        "file:///Users/adsc/dev/refs/jenkins-spock/ExternalSpec.groovy";
      const args = {
        uri: externalUri,
        suite: "",
        test: "should work",
      };

      // Get the registered command handler
      const registerCommandCalls =
        vscodeMock.commands.registerCommand.getCalls();
      const runTestCall = registerCommandCalls.find(
        (call) => call.args[0] === "groovy.test.run",
      );
      assert.ok(runTestCall, "groovy.test.run command should be registered");
      const runTestHandler = runTestCall.args[1] as (
        args: unknown,
      ) => Promise<void>;

      // Act
      await runTestHandler(args);

      // Assert
      assert.ok(
        vscodeMock.window.showErrorMessage.calledOnce,
        "Should show error message for empty suite name",
      );
      assert.ok(
        executionServiceMock.runTests.notCalled,
        "Should not attempt to run tests with empty suite name",
      );
    });

    it("should preserve test suites when external file triggers warning", async () => {
      // Ensure external file warning doesn't affect existing workspace test suites
      // Arrange
      _controller = new GroovyTestController(
        contextMock,
        executionServiceMock,
        itemRegistry,
        testServiceMock,
      );

      const workspaceUri = "file:///workspace/TestA.groovy";
      const externalUri = "file:///external/TestA.groovy";
      const suiteAName = "com.example.TestA";
      const suiteBName = "com.example.TestB";
      const workspaceTestName = "workspace test method";
      const externalTestName = "external test method";

      // Pre-populate test tree with two workspace suites
      testServiceMock.discoverTestsInWorkspace.resolves([
        {
          uri: workspaceUri,
          suite: suiteAName,
          line: 5,
          tests: [{ test: workspaceTestName, line: 10 }],
        },
        {
          uri: "file:///workspace/TestB.groovy",
          suite: suiteBName,
          line: 8,
          tests: [{ test: "other test", line: 20 }],
        },
      ]);

      // Trigger discovery to populate both suites
      if (testControllerMock.resolveHandler) {
        await testControllerMock.resolveHandler(undefined);
      }

      // Verify both suites exist before attempting external test
      const suiteABefore = testControllerMock.items.get(suiteAName);
      const suiteBBefore = testControllerMock.items.get(suiteBName);
      assert.ok(
        suiteABefore,
        "Suite A should exist before external test attempt",
      );
      assert.ok(
        suiteBBefore,
        "Suite B should exist before external test attempt",
      );
      assert.strictEqual(
        suiteABefore.uri.toString(),
        workspaceUri,
        "Suite A should have workspace URI",
      );

      // Try to run test from external file
      const args = {
        uri: externalUri,
        suite: suiteAName,
        test: externalTestName,
      };

      const registerCommandCalls =
        vscodeMock.commands.registerCommand.getCalls();
      const runTestCall = registerCommandCalls.find(
        (call) => call.args[0] === "groovy.test.run",
      );
      assert.ok(runTestCall, "groovy.test.run command should be registered");
      const runTestHandler = runTestCall.args[1] as (
        args: unknown,
      ) => Promise<void>;

      // Act
      await runTestHandler(args);

      // Assert - Should show warning for external file
      assert.ok(
        vscodeMock.window.showWarningMessage.calledOnce,
        "Should show warning for external file",
      );

      // Both suites should still exist (warning should not modify test tree)
      const suiteAAfter = testControllerMock.items.get(suiteAName);
      const suiteBAfter = testControllerMock.items.get(suiteBName);
      assert.ok(
        suiteAAfter,
        "Suite A should still exist after external file warning",
      );
      assert.ok(
        suiteBAfter,
        "Suite B should still exist after external file warning",
      );

      // Suite A should retain original workspace URI
      assert.strictEqual(
        suiteAAfter.uri.toString(),
        workspaceUri,
        "Suite A URI should remain unchanged",
      );

      // Should NOT have run any tests
      assert.ok(
        executionServiceMock.runTests.notCalled,
        "Should not run tests for external file",
      );
    });
  });

  describe("runTestCommand with wildcard", () => {
    let _controller: { dispose: () => void };

    it('should run entire suite when test is "*" (wildcard)', async () => {
      // Arrange: Set up a suite with tests discovered
      const suiteUri = "file:///workspace/MySpec.groovy";
      const suiteName = "com.example.MySpec";
      testServiceMock.discoverTestsInWorkspace.resolves([
        {
          uri: suiteUri,
          suite: suiteName,
          line: 3,
          tests: [
            { test: "test one", line: 10 },
            { test: "test two", line: 20 },
          ],
        },
      ]);

      _controller = new GroovyTestController(
        contextMock,
        executionServiceMock,
        itemRegistry,
        testServiceMock,
      );

      // Trigger discovery
      assert.ok(
        testControllerMock.resolveHandler,
        "resolveHandler should be set",
      );
      await testControllerMock.resolveHandler(undefined);

      // Reset the mock to track only the run call
      executionServiceMock.runTests.resetHistory();

      // Act: Run with wildcard (simulating CodeLens "Run All Tests" click)
      const runCommand = vscodeMock.commands.registerCommand.args.find(
        (args: unknown[]) => args[0] === "groovy.test.run",
      ) as [string, (args: unknown) => Promise<void>] | undefined;
      assert.ok(runCommand, "groovy.test.run command should be registered");

      if (runCommand && runCommand[1]) {
        await runCommand[1]({ suite: suiteName, test: "*", uri: suiteUri });
      }

      // Assert: Should run without errors
      assert.ok(
        !vscodeMock.window.showErrorMessage.called,
        "Should not show error for wildcard test",
      );

      // STRICT ASSERTION: Should run the SUITE item, not a wildcard item
      assert.ok(
        executionServiceMock.runTests.calledOnce,
        "Should call runTests",
      );

      const runRequest = executionServiceMock.runTests.firstCall.args[0];
      const runItem = runRequest.include[0];

      // This assertion ensures we are running the actual suite item found in the tree
      // and NOT creating a new on-the-fly item with id "suite.*"
      assert.strictEqual(
        runItem.id,
        suiteName,
        `Should run the suite item (id=${suiteName}), but ran item with id=${runItem.id}`,
      );
    });

    it("should not show error message for valid test names", async () => {
      // Arrange
      const suiteUri = "file:///workspace/MySpec.groovy";
      const suiteName = "com.example.MySpec";
      const testName = "test one";
      testServiceMock.discoverTestsInWorkspace.resolves([
        {
          uri: suiteUri,
          suite: suiteName,
          line: 3,
          tests: [{ test: testName, line: 10 }],
        },
      ]);

      _controller = new GroovyTestController(
        contextMock,
        executionServiceMock,
        itemRegistry,
        testServiceMock,
      );

      // Trigger discovery
      assert.ok(
        testControllerMock.resolveHandler,
        "resolveHandler should be set",
      );
      await testControllerMock.resolveHandler(undefined);

      // Act: Run specific test
      const runCommand = vscodeMock.commands.registerCommand.args.find(
        (args: unknown[]) => args[0] === "groovy.test.run",
      ) as [string, (args: unknown) => Promise<void>] | undefined;
      if (runCommand && runCommand[1]) {
        await runCommand[1]({
          suite: suiteName,
          test: testName,
          uri: suiteUri,
        });
      }

      // Assert
      assert.ok(
        !vscodeMock.window.showErrorMessage.called,
        "Should not show error for valid test name",
      );
    });
  });

  describe("suite range positioning (gutter icon location)", () => {
    let _controller: { dispose: () => void };

    it("should position suite gutter icon at actual class line, not estimated from test methods", async () => {
      // Regression test for gutter icon positioning bug
      // The class is at line 8, but the first test method is at line 19
      // The suite gutter icon should be at line 8 (0-indexed: 7), not line 14 (19 - 5)
      const suiteUri = "file:///workspace/PublishReportsStepTests.groovy";
      const suiteName = "PublishReportsStepTests";
      const classLine = 8; // Class declared at line 8
      const firstTestLine = 19; // First test method at line 19

      testServiceMock.discoverTestsInWorkspace.resolves([
        {
          uri: suiteUri,
          suite: suiteName,
          line: classLine, // LSP now provides actual class line
          tests: [
            { test: "test_without_trusted_infra", line: firstTestLine },
            { test: "test_with_trusted_infra", line: 35 },
          ],
        },
      ]);

      _controller = new GroovyTestController(
        contextMock,
        executionServiceMock,
        itemRegistry,
        testServiceMock,
      );

      // Trigger discovery
      assert.ok(
        testControllerMock.resolveHandler,
        "resolveHandler should be set",
      );
      await testControllerMock.resolveHandler(undefined);

      // Get the suite item
      const suiteItem = testControllerMock.items.get(suiteName);
      assert.ok(suiteItem, "Suite item should be created");

      // Verify the suite range uses the actual class line (1-indexed to 0-indexed)
      // Line 8 (1-indexed) should become Position(7, 0) (0-indexed)
      const expectedLine = classLine - 1; // Convert 1-indexed to 0-indexed
      assert.strictEqual(
        suiteItem.range.start.line,
        expectedLine,
        `Suite range should start at line ${expectedLine} (0-indexed from class line ${classLine}), ` +
          `not ${suiteItem.range.start.line}`,
      );
    });

    it("should position test method gutter icon at correct line", async () => {
      const suiteUri = "file:///workspace/MySpec.groovy";
      const suiteName = "com.example.MySpec";
      const testMethodLine = 15;

      testServiceMock.discoverTestsInWorkspace.resolves([
        {
          uri: suiteUri,
          suite: suiteName,
          line: 3,
          tests: [{ test: "should work", line: testMethodLine }],
        },
      ]);

      _controller = new GroovyTestController(
        contextMock,
        executionServiceMock,
        itemRegistry,
        testServiceMock,
      );

      // Trigger discovery
      assert.ok(
        testControllerMock.resolveHandler,
        "resolveHandler should be set",
      );
      await testControllerMock.resolveHandler(undefined);

      // Get the test item
      const suiteItem = testControllerMock.items.get(suiteName);
      const testItem = suiteItem.children.get(`${suiteName}.should work`);

      assert.ok(testItem, "Test item should be created");

      // Test line should be converted from 1-indexed to 0-indexed
      const expectedLine = testMethodLine - 1;
      assert.strictEqual(
        testItem.range.start.line,
        expectedLine,
        `Test range should start at line ${expectedLine} (0-indexed from test line ${testMethodLine})`,
      );
    });
  });

  describe("debug capability gating (#2957)", () => {
    it("omits the Debug run profile when executionService.debugTests is unavailable", () => {
      const noDebugExecution = {
        runTests: sandbox.stub().resolves(),
        runTestsWithCoverage: sandbox.stub().resolves(),
      };
      const controller = new GroovyTestController(
        contextMock,
        noDebugExecution,
        itemRegistry,
        testServiceMock,
        {},
      );
      try {
        const kinds = testControllerMock.createRunProfile
          .getCalls()
          .map((call) => call.args[1]);
        assert.ok(kinds.includes(vscodeMock.TestRunProfileKind.Run));
        assert.ok(
          !kinds.includes(vscodeMock.TestRunProfileKind.Debug),
          `expected Debug profile to be omitted, got kinds=${JSON.stringify(kinds)}`,
        );
      } finally {
        controller.dispose();
      }
    });

    it("warns without invoking debug execution when groovy.test.debug is called without debug support", async () => {
      const noDebugExecution = {
        runTests: sandbox.stub().resolves(),
        runTestsWithCoverage: sandbox.stub().resolves(),
      };
      const controller = new GroovyTestController(
        contextMock,
        noDebugExecution,
        itemRegistry,
        testServiceMock,
        {},
      );
      try {
        const debugHandler = vscodeMock.commands.registerCommand
          .getCalls()
          .find((call) => call.args[0] === "groovy.test.debug")?.args[1] as (
          input?: unknown,
        ) => Promise<void>;
        assert.ok(
          debugHandler,
          "groovy.test.debug command should be registered",
        );
        await debugHandler({
          suite: "HelloSpockSpec",
          test: "length of Spock's and his friends' names",
          uri: "file:///workspace/HelloSpockSpec.groovy",
        });
        assert.ok(
          vscodeMock.window.showWarningMessage.calledOnce,
          "should warn that test debugging is unavailable",
        );
        assert.ok(noDebugExecution.runTests.notCalled);
      } finally {
        controller.dispose();
      }
    });
  });

  describe("Windows URI normalization", () => {
    it("sends decoded protocol URIs and matches mixed-case Windows drive URIs", async () => {
      const originalPlatform = process.platform;
      Object.defineProperty(process, "platform", {
        value: "win32",
        configurable: true,
      });
      try {
        vscodeMock.workspace.workspaceFolders = [
          {
            uri: { toString: () => "file:///c%3A/workspace" },
            name: "test-workspace",
            index: 0,
          },
        ];
        vscodeMock.workspace.getWorkspaceFolder.callsFake(
          (uri: { toString: () => string }) =>
            uri.toString().toLowerCase().includes("workspace")
              ? vscodeMock.workspace.workspaceFolders[0]
              : undefined,
        );
        testServiceMock.discoverTestsInWorkspace.resolves([
          {
            suite: "example.ExampleSpec",
            uri: "file:///C:/workspace/ExampleSpec.groovy",
            line: 1,
            tests: [{ test: "works", line: 2 }],
          },
        ]);

        const controller = new GroovyTestController(
          contextMock,
          executionServiceMock,
          itemRegistry,
          testServiceMock,
          {},
        );
        try {
          vscodeMock.window.activeTextEditor = {
            document: {
              uri: {
                toString: () => "file:///c%3A/workspace/ExampleSpec.groovy",
                fsPath: "c:\\workspace\\ExampleSpec.groovy",
              },
            },
          };

          const runCurrentFile = vscodeMock.commands.registerCommand
            .getCalls()
            .find((call) => call.args[0] === "groovy.test.runCurrentFile")
            ?.args[1] as () => Promise<void>;
          assert.ok(runCurrentFile);
          await runCurrentFile();

          assert.strictEqual(
            testServiceMock.discoverTestsInWorkspace.firstCall.args[0],
            "file:///c:/workspace",
          );
          assert.strictEqual(executionServiceMock.runTests.callCount, 1);

          const runTest = vscodeMock.commands.registerCommand
            .getCalls()
            .find((call) => call.args[0] === "groovy.test.run")?.args[1] as (
            input: unknown,
          ) => Promise<void>;
          assert.ok(runTest);
          await runTest({
            suite: "example.ExampleSpec",
            test: "works",
            uri: "file:///c%3A/workspace/ExampleSpec.groovy",
          });

          assert.strictEqual(executionServiceMock.runTests.callCount, 2);
          assert.strictEqual(vscodeMock.window.showErrorMessage.callCount, 0);
        } finally {
          controller.dispose();
        }
      } finally {
        Object.defineProperty(process, "platform", {
          value: originalPlatform,
          configurable: true,
        });
      }
    });
  });
});
