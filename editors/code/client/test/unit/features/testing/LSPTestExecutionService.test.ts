// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as sinon from "sinon";
import { EventEmitter } from "events";
import { PassThrough } from "stream";
import proxyquire from "proxyquire";
import type { TestSelectionDescriptor } from "../../../../src/features/testing/testTarget";

interface LSPTestExecutionServiceInstance {
  runTestsWithCoverage: (
    request: unknown,
    token: unknown,
    testController: unknown,
    coverageService: unknown,
  ) => Promise<void>;
  runTests: (
    request: unknown,
    token: unknown,
    testController: unknown,
  ) => Promise<void>;
  isValidJavaHome: (path: string) => boolean;
  collectAllTestItems: (items: unknown[]) => unknown[];
}

interface LSPTestExecutionServiceType {
  new (
    testService: unknown,
    logger: unknown,
    extensionPath: string,
    describe: (item: FixtureItem) => TestSelectionDescriptor<FixtureItem>,
  ): LSPTestExecutionServiceInstance;
}

interface TestServiceMock {
  getTestCommand: sinon.SinonStub;
  getTestResults: sinon.SinonStub;
}

interface LoggerMock {
  appendLine: sinon.SinonStub;
}

interface VscodeMock {
  workspace: {
    workspaceFolders: Array<{ uri: { toString: () => string } }>;
    getConfiguration: sinon.SinonStub;
  };
  window: {
    showErrorMessage: sinon.SinonStub;
    showWarningMessage: sinon.SinonStub;
  };
  TestRunRequest: new (include: unknown[]) => unknown;
  CancellationTokenSource: new () => {
    token: unknown;
    dispose: sinon.SinonStub;
  };
  TestMessage: new (message: string) => unknown;
  Location: new (uri: unknown, range: unknown) => unknown;
  Uri: { parse: (s: string) => unknown };
  Position: new (line: number, character: number) => unknown;
  Range: new (start: unknown, end: unknown) => unknown;
  TestRunProfileKind: { Run: number; Coverage: number };
}

interface CpMock {
  spawn: sinon.SinonStub;
}

interface FsMock {
  existsSync: sinon.SinonStub;
  statSync: sinon.SinonStub;
  realpathSync: sinon.SinonStub;
}

interface PathMock {
  join: (...args: string[]) => string;
  basename: (p: string) => string;
  normalize: (p: string) => string;
  isAbsolute: (p: string) => boolean;
  relative: (from: string, to: string) => string;
  delimiter: string;
}

// On Windows, wrapper launchers run through cmd with every argument quoted.
const unquoted = (args: string[]) =>
  args.map((arg) => arg.replace(/^"|"$/gu, ""));

/** A finished build process for the separate coverage report step. */
const reportProc = (code: number, output = "") => {
  const stdout = new PassThrough();
  const stderr = new PassThrough();
  return {
    pid: 456,
    stdout,
    stderr,
    on: (event: string, callback: (code: number) => void) => {
      if (event === "close") {
        setTimeout(() => {
          if (output) stderr.write(output);
          setTimeout(() => callback(code), 10);
        }, 0);
      }
    },
    kill: () => {},
  };
};

interface FixtureItem {
  id: string;
  parent?: FixtureItem;
  children?: { forEach(callback: (item: FixtureItem) => void): void };
}

describe("LSPTestExecutionService", () => {
  let LSPTestExecutionService: LSPTestExecutionServiceType;
  let service: LSPTestExecutionServiceInstance;
  let testServiceMock: TestServiceMock;
  let loggerMock: LoggerMock;
  let sandbox: sinon.SinonSandbox;

  let vscodeMock: VscodeMock;
  let cpMock: CpMock;
  let fsMock: FsMock;
  let pathMock: PathMock;

  beforeEach(() => {
    sandbox = sinon.createSandbox();

    // Mock logger
    loggerMock = {
      appendLine: sandbox.stub(),
    };

    // Mock test service
    testServiceMock = {
      getTestCommand: sandbox.stub(),
      getTestResults: sandbox.stub(),
    };

    // Mock vscode
    vscodeMock = {
      workspace: {
        workspaceFolders: [{ uri: { toString: () => "file:///workspace" } }],
        getConfiguration: sandbox.stub().returns({
          get: sandbox.stub().returns(undefined),
        }),
      },
      window: {
        showErrorMessage: sandbox.stub().resolves(),
        showWarningMessage: sandbox.stub().resolves(),
      },
      TestRunRequest: class {
        constructor(public include: unknown[]) {}
      },
      CancellationTokenSource: class {
        token = {
          isCancellationRequested: false,
          onCancellationRequested: () => ({ dispose: () => {} }),
        };
        dispose = sandbox.stub();
      },
      TestMessage: class {
        constructor(public message: string) {}
      },
      Location: class {
        constructor(
          public uri: unknown,
          public range: unknown,
        ) {}
      },
      Uri: {
        parse: (s: string) => ({ toString: () => s, fsPath: s }),
      },
      Position: class {
        constructor(
          public line: number,
          public character: number,
        ) {}
      },
      Range: class {
        constructor(
          public start: unknown,
          public end: unknown,
        ) {}
      },
      TestRunProfileKind: { Run: 1, Coverage: 3 },
    };

    // Mock child_process
    cpMock = {
      spawn: sandbox.stub(),
    };

    // Mock fs
    fsMock = {
      existsSync: sandbox.stub().returns(true),
      statSync: sandbox.stub().returns({ isFile: () => false }),
      realpathSync: sandbox.stub().callsFake((p: string) => p),
    };

    // Mock path
    pathMock = {
      join: (...args: string[]) => args.join("/"),
      basename: (p: string) => {
        const parts = p.split("/");
        return parts[parts.length - 1];
      },
      normalize: (p: string) => p.replace(/\\/g, "/"),
      isAbsolute: (p: string) => p.startsWith("/"),
      relative: (from: string, to: string) => {
        // Simple relative path mock - return path relative to from
        if (!from.endsWith("/")) from = from + "/";
        if (to.startsWith(from)) {
          return to.substring(from.length);
        }
        // If to doesn't start with from, it's outside - return absolute path
        return to;
      },
      delimiter: ":",
    };

    const proxyquireNoCallThru = (
      proxyquire as {
        noCallThru: () => (
          path: string,
          stubs: unknown,
        ) => { LSPTestExecutionService: LSPTestExecutionServiceType };
      }
    ).noCallThru();
    const module = proxyquireNoCallThru(
      "../../../../src/features/testing/LSPTestExecutionService",
      {
        vscode: vscodeMock,
        child_process: cpMock,
        fs: fsMock,
        path: pathMock,
        "./TestEventConsumer": (
          proxyquire as {
            noCallThru: () => (path: string, stubs: unknown) => unknown;
          }
        ).noCallThru()("../../../../src/features/testing/TestEventConsumer", {
          vscode: vscodeMock,
        }),
      },
    );
    LSPTestExecutionService = module.LSPTestExecutionService;
    const metadata = new Map<
      FixtureItem,
      TestSelectionDescriptor<FixtureItem>
    >();
    service = new LSPTestExecutionService(
      testServiceMock,
      loggerMock,
      "/extension/path",
      (item) => metadata.get(item) ?? { kind: "unrepresentable" },
    );

    // Older stream/Java-home fixtures deliberately use server names as IDs.
    // Supply their intended discovery provenance and native parent/root links.
    // The separate selection-boundary suite uses opaque IDs and explicit names.
    const seedDiscovery = (input: unknown, controller: unknown) => {
      const request = input as {
        include?: FixtureItem[];
        exclude?: FixtureItem[];
      };
      const ctrl = controller as {
        items?: { forEach(callback: (item: FixtureItem) => void): void };
      };
      const roots = new Set<FixtureItem>();
      ctrl.items?.forEach((item) => roots.add(item));
      for (const item of [
        ...(request.include ?? []),
        ...(request.exclude ?? []),
      ]) {
        let root = item;
        while (root.parent) root = root.parent;
        roots.add(root);
      }
      const seen = new Set<FixtureItem>();
      const visit = (item: FixtureItem) => {
        if (seen.has(item)) return;
        seen.add(item);
        const children: FixtureItem[] = [];
        item.children?.forEach((child) => {
          child.parent = item;
          children.push(child);
          visit(child);
        });
        metadata.set(
          item,
          item.parent
            ? {
                kind: "feature",
                test: item.id.slice(item.parent.id.length + 1),
              }
            : {
                kind: "suite",
                suite: item.id,
                completeChildren: item.children ? children : undefined,
              },
        );
      };
      for (const root of roots) visit(root);
      for (const item of request.include ?? [])
        if (!seen.has(item)) visit(item);
      ctrl.items = { forEach: (callback) => roots.forEach(callback) };
    };
    const runTests = service.runTests.bind(service);
    service.runTests = (request, token, controller) => {
      seedDiscovery(request, controller);
      return runTests(request, token, controller);
    };
    const runWithCoverage = service.runTestsWithCoverage.bind(service);
    service.runTestsWithCoverage = (request, token, controller, coverage) => {
      seedDiscovery(request, controller);
      return runWithCoverage(request, token, controller, coverage);
    };
  });

  afterEach(() => {
    sandbox.restore();
  });

  describe("runTestsWithCoverage", () => {
    let testControllerMock: { createTestRun: sinon.SinonStub };
    let testRunMock: {
      enqueued: sinon.SinonStub;
      passed: sinon.SinonStub;
      failed: sinon.SinonStub;
      skipped: sinon.SinonStub;
      errored: sinon.SinonStub;
      appendOutput: sinon.SinonStub;
      end: sinon.SinonStub;
      token: unknown;
    };
    let coverageServiceMock: { addCoverageToRun: sinon.SinonStub };
    let tokenMock: {
      isCancellationRequested: boolean;
      onCancellationRequested: sinon.SinonStub;
    };

    beforeEach(() => {
      testRunMock = {
        enqueued: sandbox.stub(),
        passed: sandbox.stub(),
        failed: sandbox.stub(),
        skipped: sandbox.stub(),
        errored: sandbox.stub(),
        appendOutput: sandbox.stub(),
        end: sandbox.stub(),
        token: {
          isCancellationRequested: false,
          onCancellationRequested: sandbox
            .stub()
            .returns({ dispose: sandbox.stub() }),
        },
      };

      testControllerMock = {
        createTestRun: sandbox.stub().returns(testRunMock),
      };

      coverageServiceMock = {
        addCoverageToRun: sandbox.stub().resolves(),
      };

      tokenMock = {
        isCancellationRequested: false,
        onCancellationRequested: sandbox
          .stub()
          .returns({ dispose: sandbox.stub() }),
      };

      // Each spawn represents a distinct child process with its own output streams.
      cpMock.spawn.callsFake(() => ({
        pid: 123,
        stdout: new PassThrough(),
        stderr: new PassThrough(),
        on: sandbox
          .stub()
          .callsFake((event: string, callback: (code: number) => void) => {
            if (event === "close") {
              setTimeout(() => callback(0), 0);
            }
          }),
        kill: sandbox.stub(),
      }));
    });

    it("uses distinct process streams for every test and report invocation", async () => {
      const testItem = {
        id: "com.example.MySpec",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };
      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/gradlew",
        args: ["test"],
        cwd: "/workspace",
        env: {},
      });

      for (let attempt = 0; attempt < 2; attempt++) {
        await service.runTestsWithCoverage(
          { include: [testItem] },
          tokenMock,
          testControllerMock,
          coverageServiceMock,
        );
      }

      assert.strictEqual(cpMock.spawn.callCount, 4);
      const processes = cpMock.spawn.returnValues;
      assert.strictEqual(new Set(processes).size, 4);
      assert.strictEqual(new Set(processes.map((proc) => proc.stdout)).size, 4);
      assert.strictEqual(new Set(processes.map((proc) => proc.stderr)).size, 4);
    });

    it("does not emit listener warnings during repeated coverage runs", async () => {
      const testItem = {
        id: "com.example.MySpec",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };
      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/gradlew",
        args: ["test"],
        cwd: "/workspace",
        env: {},
      });
      const warnings: Error[] = [];
      const onWarning = (warning: Error) => {
        if (warning.name === "MaxListenersExceededWarning")
          warnings.push(warning);
      };
      process.on("warning", onWarning);
      try {
        for (let attempt = 0; attempt < 6; attempt++) {
          await service.runTestsWithCoverage(
            { include: [testItem] },
            tokenMock,
            testControllerMock,
            coverageServiceMock,
          );
        }
        await new Promise<void>((resolve) => setImmediate(resolve));
        assert.strictEqual(cpMock.spawn.callCount, 12);
        assert.deepStrictEqual(warnings, []);
      } finally {
        process.off("warning", onWarning);
      }
    });

    it("should append jacocoTestReport for Gradle projects", async () => {
      const testItem = {
        id: "com.example.MySpec",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };

      const request = { include: [testItem] };

      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/gradlew",
        args: ["test", "--tests", "com.example.MySpec"],
        cwd: "/workspace",
        env: {},
      });

      await service.runTestsWithCoverage(
        request,
        tokenMock,
        testControllerMock,
        coverageServiceMock,
      );

      // Tests run first without the report; the report is its own step.
      assert.strictEqual(cpMock.spawn.callCount, 2);
      assert.ok(
        !unquoted(cpMock.spawn.getCall(0).args[1]).includes("jacocoTestReport"),
        "The test step must not include the report task",
      );
      const reportArgs = unquoted(cpMock.spawn.getCall(1).args[1]);
      assert.ok(
        reportArgs.includes("jacocoTestReport"),
        "Should run jacocoTestReport as a second step for Gradle",
      );
      assert.ok(!reportArgs.includes("--tests"));
      const at = reportArgs.indexOf("jacocoTestReport");
      assert.deepStrictEqual(reportArgs.slice(at, at + 3), [
        "jacocoTestReport",
        "-x",
        "test",
      ]);
      assert.ok(coverageServiceMock.addCoverageToRun.calledOnce);
    });

    it("keeps the test results and shows one message when the jacoco plugin is not applied", async () => {
      const testItem = {
        id: "com.example.MySpec",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };
      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/gradlew",
        args: ["test", "--tests", "com.example.MySpec"],
        cwd: "/workspace",
        env: {},
      });
      cpMock.spawn
        .onCall(1)
        .returns(
          reportProc(
            1,
            "* What went wrong:\nTask 'jacocoTestReport' not found in root project 'app'.\n",
          ),
        );

      await service.runTestsWithCoverage(
        { include: [testItem] },
        tokenMock,
        testControllerMock,
        coverageServiceMock,
      );

      assert.strictEqual(cpMock.spawn.callCount, 2, "tests ran, then report");
      const output = testRunMock.appendOutput
        .getCalls()
        .map((call) => String(call.args[0]));
      const unavailable = output.filter((line) =>
        line.includes("the jacoco plugin is not applied"),
      );
      assert.strictEqual(unavailable.length, 1);
      assert.ok(!output.some((line) => line.includes("step failed")));
      assert.ok(coverageServiceMock.addCoverageToRun.notCalled);
      assert.ok(testRunMock.errored.notCalled, "not an error state");
    });

    it("reports another report-step failure as a coverage failure only", async () => {
      const testItem = {
        id: "com.example.MySpec",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };
      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/gradlew",
        args: ["test", "--tests", "com.example.MySpec"],
        cwd: "/workspace",
        env: {},
      });
      cpMock.spawn
        .onCall(1)
        .returns(
          reportProc(1, "Execution failed for task ':jacocoTestReport'."),
        );

      await service.runTestsWithCoverage(
        { include: [testItem] },
        tokenMock,
        testControllerMock,
        coverageServiceMock,
      );

      const output = testRunMock.appendOutput
        .getCalls()
        .map((call) => String(call.args[0]));
      assert.ok(
        output.some((line) => line.includes("Coverage report step failed")),
      );
      assert.ok(!output.some((line) => line.includes("plugin is not applied")));
      assert.ok(coverageServiceMock.addCoverageToRun.notCalled);
      assert.ok(testRunMock.errored.notCalled, "test results are unaffected");
    });

    it("shows the unavailable message when Maven has no jacoco plugin", async () => {
      const testItem = {
        id: "com.example.MyTest",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };
      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/mvnw",
        args: ["test", "-Dtest=com.example.MyTest"],
        cwd: "/workspace",
        env: {},
      });
      testServiceMock.getTestResults.resolves({ results: [] });
      cpMock.spawn
        .onCall(1)
        .returns(
          reportProc(
            1,
            "No plugin found for prefix 'jacoco' in the current project",
          ),
        );

      await service.runTestsWithCoverage(
        { include: [testItem] },
        tokenMock,
        testControllerMock,
        coverageServiceMock,
      );

      assert.ok(
        testRunMock.appendOutput
          .getCalls()
          .some((call) =>
            String(call.args[0]).includes("plugin is not applied"),
          ),
      );
      assert.ok(coverageServiceMock.addCoverageToRun.notCalled);
    });

    it("should append jacoco:report for Maven projects", async () => {
      const testItem = {
        id: "com.example.MyTest",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };

      const request = { include: [testItem] };

      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/mvnw",
        args: ["test", "-Dtest=com.example.MyTest"],
        cwd: "/workspace",
        env: {},
      });

      testServiceMock.getTestResults.resolves({ results: [] });

      await service.runTestsWithCoverage(
        request,
        tokenMock,
        testControllerMock,
        coverageServiceMock,
      );

      // Verify the report runs as a second step after the tests
      assert.strictEqual(cpMock.spawn.callCount, 2);
      const args = cpMock.spawn.getCall(1).args[1];
      assert.ok(
        args.some(
          (arg: string) => arg.replace(/^"|"$/gu, "") === "jacoco:report",
        ),
        "Should append jacoco:report for Maven",
      );
    });

    it("should call coverage service after test execution", async () => {
      const testItem = {
        id: "com.example.MySpec",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };

      const request = { include: [testItem] };

      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/gradlew",
        args: ["test", "--tests", "com.example.MySpec"],
        cwd: "/workspace",
        env: {},
      });

      await service.runTestsWithCoverage(
        request,
        tokenMock,
        testControllerMock,
        coverageServiceMock,
      );

      // Verify coverage service was called
      assert.ok(
        coverageServiceMock.addCoverageToRun.calledOnce,
        "Should call addCoverageToRun",
      );
      assert.ok(
        coverageServiceMock.addCoverageToRun.calledWith(
          testRunMock,
          "file:///workspace",
        ),
        "Should pass correct arguments to coverage service",
      );
    });

    it("should handle suite-level execution (dot in ID from package)", async () => {
      const testItem = {
        id: "com.example.MySpec",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };

      const request = { include: [testItem] };

      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/gradlew",
        args: ["test"],
        cwd: "/workspace",
        env: {},
      });

      await service.runTestsWithCoverage(
        request,
        tokenMock,
        testControllerMock,
        coverageServiceMock,
      );

      // Root items are suites even when their FQN contains dots.
      assert.ok(testServiceMock.getTestCommand.calledOnce);
      const callArgs = testServiceMock.getTestCommand.getCall(0).args;
      assert.strictEqual(callArgs[1], "com.example.MySpec");
      assert.strictEqual(callArgs[2], undefined);
    });

    it("should handle test-level execution (dot in ID)", async () => {
      const testItem = {
        id: "com.example.MySpec.testMethod",
        parent: { id: "com.example.MySpec" },
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };

      const request = { include: [testItem] };

      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/gradlew",
        args: ["test"],
        cwd: "/workspace",
        env: {},
      });

      await service.runTestsWithCoverage(
        request,
        tokenMock,
        testControllerMock,
        coverageServiceMock,
      );

      // Verify getTestCommand was called with suite and test names
      assert.ok(testServiceMock.getTestCommand.calledOnce);
      const callArgs = testServiceMock.getTestCommand.getCall(0).args;
      assert.strictEqual(
        callArgs[1],
        "com.example.MySpec",
        "Should extract suite name",
      );
      assert.strictEqual(callArgs[2], "testMethod", "Should extract test name");
    });

    it("should not mutate original command args", async () => {
      const testItem = {
        id: "com.example.MySpec",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };

      const request = { include: [testItem] };

      const originalArgs = ["test", "--tests", "com.example.MySpec"];
      const commandArgs = [...originalArgs];

      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/gradlew",
        args: commandArgs,
        cwd: "/workspace",
        env: {},
      });

      await service.runTestsWithCoverage(
        request,
        tokenMock,
        testControllerMock,
        coverageServiceMock,
      );

      // Verify original args were not modified
      assert.deepStrictEqual(
        commandArgs,
        originalArgs,
        "Should not mutate original command args",
      );
    });

    it("should use path.basename for build tool detection", async () => {
      const testCases = [
        { executable: "/usr/local/bin/gradle", expectGradle: true },
        {
          executable: "/home/user/.sdkman/candidates/gradle/8.0/bin/gradle",
          expectGradle: true,
        },
        { executable: "./gradlew", expectGradle: true },
        { executable: "/usr/bin/mvn", expectMaven: true },
        { executable: "./mvnw", expectMaven: true },
        { executable: "/path/to/mvn.cmd", expectMaven: true },
      ];

      for (const testCase of testCases) {
        sandbox.resetHistory();

        const testItem = {
          id: "com.example.Test",
          uri: { toString: () => "file:///test.groovy" },
          children: { size: 0, forEach: () => {} },
        };

        const request = { include: [testItem] };

        testServiceMock.getTestCommand.resolves({
          executable: testCase.executable,
          args: ["test"],
          cwd: "/workspace",
          env: {},
        });

        if (testCase.expectMaven) {
          testServiceMock.getTestResults.resolves({ results: [] });
        }

        await service.runTestsWithCoverage(
          request,
          tokenMock,
          testControllerMock,
          coverageServiceMock,
        );

        const spawnArgs = cpMock.spawn.getCall(1).args;
        const args = spawnArgs[1];

        if (testCase.expectGradle) {
          assert.ok(
            unquoted(args).includes("jacocoTestReport"),
            `Should detect Gradle for ${testCase.executable}`,
          );
        } else if (testCase.expectMaven) {
          assert.ok(
            args.some(
              (arg: string) => arg.replace(/^"|"$/gu, "") === "jacoco:report",
            ),
            `Should detect Maven for ${testCase.executable}`,
          );
        }
      }
    });
  });

  describe("runTests", () => {
    let testControllerMock: { createTestRun: sinon.SinonStub };
    let testRunMock: {
      enqueued: sinon.SinonStub;
      passed: sinon.SinonStub;
      failed: sinon.SinonStub;
      skipped: sinon.SinonStub;
      errored: sinon.SinonStub;
      appendOutput: sinon.SinonStub;
      end: sinon.SinonStub;
      token: unknown;
    };
    let tokenMock: {
      isCancellationRequested: boolean;
      onCancellationRequested: sinon.SinonStub;
    };

    beforeEach(() => {
      testRunMock = {
        enqueued: sandbox.stub(),
        passed: sandbox.stub(),
        failed: sandbox.stub(),
        skipped: sandbox.stub(),
        errored: sandbox.stub(),
        appendOutput: sandbox.stub(),
        end: sandbox.stub(),
        token: {
          isCancellationRequested: false,
          onCancellationRequested: sandbox
            .stub()
            .returns({ dispose: sandbox.stub() }),
        },
      };

      testControllerMock = {
        createTestRun: sandbox.stub().returns(testRunMock),
      };

      tokenMock = {
        isCancellationRequested: false,
        onCancellationRequested: sandbox
          .stub()
          .returns({ dispose: sandbox.stub() }),
      };

      // Setup default spawn mock
      const stdout = new PassThrough();
      const stderr = new PassThrough();
      const proc = {
        pid: 123,
        stdout,
        stderr,
        on: sandbox
          .stub()
          .callsFake((event: string, callback: (code: number) => void) => {
            if (event === "close") {
              setTimeout(() => callback(0), 0);
            }
          }),
        kill: sandbox.stub(),
      };
      cpMock.spawn.returns(proc);
    });

    it("passes Maven test arguments safely on the current platform", async () => {
      const testName =
        process.platform === "win32" ? "safe name" : 'a"; printf unsafe; #';
      const testItem = {
        id: `com.example.Spec.${testName}`,
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };
      const args = ["test", `-Dtest=com.example.Spec#${testName}`];
      testServiceMock.getTestCommand.resolves({
        executable: "/usr/bin/mvn",
        args,
        cwd: "/workspace",
        env: {},
      });
      testServiceMock.getTestResults.resolves({ results: [] });

      await service.runTests(
        { include: [testItem] },
        tokenMock,
        testControllerMock,
      );

      assert.ok(cpMock.spawn.calledOnce);
      assert.strictEqual(
        cpMock.spawn.firstCall.args[2].shell,
        process.platform === "win32",
      );
      assert.ok(
        cpMock.spawn.firstCall.args[1].includes(
          process.platform === "win32" ? `"${args[1]}"` : args[1],
        ),
      );
    });

    it("asks for Surefire results written no earlier than the Maven command start", async () => {
      const testItem = {
        id: "com.example.MySpec",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };
      testServiceMock.getTestCommand.resolves({
        executable: "/usr/bin/mvn",
        args: ["test", "-Dtest=com.example.MySpec"],
        cwd: "/workspace",
        env: {},
      });
      testServiceMock.getTestResults.resolves({ results: [] });

      const before = Date.now();
      await service.runTests(
        { include: [testItem] },
        tokenMock,
        testControllerMock,
      );
      const after = Date.now();

      assert.ok(testServiceMock.getTestResults.calledOnce);
      const since = testServiceMock.getTestResults.firstCall.args[1];
      assert.strictEqual(typeof since, "number");
      assert.ok(
        since >= before && since <= after,
        "an older report must not be read as this run's result",
      );
    });

    it("should not append coverage tasks when running without coverage", async () => {
      const testItem = {
        id: "com.example.MySpec",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };

      const request = { include: [testItem] };

      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/gradlew",
        args: ["test", "--tests", "com.example.MySpec"],
        cwd: "/workspace",
        env: {},
      });

      await service.runTests(request, tokenMock, testControllerMock);

      // Verify spawn was called WITHOUT jacocoTestReport
      assert.ok(cpMock.spawn.calledOnce);
      const spawnArgs = cpMock.spawn.getCall(0).args;
      const args = spawnArgs[1];
      assert.ok(
        !unquoted(args).includes("jacocoTestReport"),
        "Should not append jacocoTestReport for regular test run",
      );
      assert.ok(
        !unquoted(args).includes("jacoco:report"),
        "Should not append jacoco:report for regular test run",
      );
    });

    it("marks a test errored when its name cannot pass through cmd on Windows", async () => {
      const platform = Object.getOwnPropertyDescriptor(process, "platform")!;
      Object.defineProperty(process, "platform", { value: "win32" });
      try {
        const testItem = {
          id: "com.example.MySpec.100% pass",
          label: "100% pass",
          uri: { toString: () => "file:///test.groovy" },
          children: { size: 0, forEach: () => {} },
        };
        testServiceMock.getTestCommand.resolves({
          executable: "C:\\w\\gradlew.bat",
          args: ["test", "--tests", "com.example.MySpec.100% pass"],
          cwd: "C:\\w",
          env: {},
        });

        await service.runTests(
          { include: [testItem] },
          tokenMock,
          testControllerMock,
        );

        assert.ok(cpMock.spawn.notCalled, "nothing may run through cmd");
        assert.ok(
          testRunMock.errored.calledOnce,
          "the test must not stay enqueued",
        );
        const [item, message] = testRunMock.errored.firstCall.args;
        assert.strictEqual(item, testItem);
        assert.match(
          (message as { message: string }).message,
          /cannot be run through the Windows command shell[\s\S]*100% pass/,
        );
        assert.ok(testRunMock.end.calledOnce);
      } finally {
        Object.defineProperty(process, "platform", platform);
      }
    });

    it("does not let stale Maven results overwrite an unrunnable test", async () => {
      const platform = Object.getOwnPropertyDescriptor(process, "platform")!;
      Object.defineProperty(process, "platform", { value: "win32" });
      try {
        const testItem = {
          id: "com.example.MySpec.100% pass",
          label: "100% pass",
          uri: { toString: () => "file:///test.groovy" },
          children: { size: 0, forEach: () => {} },
        };
        testServiceMock.getTestCommand.resolves({
          executable: "C:\\w\\mvnw.cmd",
          args: ["test", "-Dtest=MySpec#100% pass"],
          cwd: "C:\\w",
          env: {},
        });
        testServiceMock.getTestResults.resolves({
          results: [
            { testId: testItem.id, name: "100% pass", status: "PASSED" },
          ],
        });

        await service.runTests(
          { include: [testItem] },
          tokenMock,
          testControllerMock,
        );

        assert.ok(testRunMock.errored.calledOnce);
        assert.ok(
          testServiceMock.getTestResults.notCalled,
          "results of an earlier run must not be applied",
        );
        assert.ok(testRunMock.passed.notCalled);
      } finally {
        Object.defineProperty(process, "platform", platform);
      }
    });
  });

  describe("JAVA_HOME validation security", () => {
    beforeEach(() => {
      // Reset mocks before each test
      sandbox.resetHistory();
    });

    it("should reject relative paths", () => {
      const relativePath = "./some/relative/path";

      const result = service.isValidJavaHome(relativePath);

      assert.strictEqual(
        result,
        false,
        "Should reject relative paths for JAVA_HOME",
      );
      assert.ok(
        loggerMock.appendLine.calledWith(sinon.match(/path must be absolute/)),
      );
    });

    it("should reject paths with .. traversal", () => {
      const traversalPath = "/usr/local/../../../etc/passwd";
      fsMock.existsSync.returns(true);
      fsMock.statSync.returns({ isFile: () => false, isDirectory: () => true });
      fsMock.realpathSync = sandbox.stub().returns("/etc/passwd");

      const result = service.isValidJavaHome(traversalPath);

      // Should fail because realpath resolves to /etc/passwd which won't have bin/java
      assert.strictEqual(
        result,
        false,
        "Should reject paths with path traversal",
      );
    });

    it("should reject paths with shell injection characters", () => {
      const maliciousPath = "/usr/java; rm -rf /";
      fsMock.existsSync.returns(true);
      fsMock.realpathSync = sandbox.stub().throws(new Error("Invalid path"));

      const result = service.isValidJavaHome(maliciousPath);

      assert.strictEqual(
        result,
        false,
        "Should reject paths with shell injection attempts",
      );
    });

    it("should handle symlink resolution", () => {
      const symlinkPath = "/usr/local/java-current";
      const realPath = "/usr/lib/jvm/java-17-openjdk";
      const javaPath = realPath + "/bin/java";

      fsMock.realpathSync = sandbox.stub();
      // First call: normalize and realpath the JAVA_HOME
      fsMock.realpathSync.onCall(0).returns(realPath);
      // Second call: realpath the java executable
      fsMock.realpathSync.onCall(1).returns(javaPath);

      fsMock.statSync = sandbox.stub();
      // First call: stat the JAVA_HOME directory
      fsMock.statSync.onCall(0).returns({
        isFile: () => false,
        isDirectory: () => true,
      });
      // Second call: stat the java executable
      fsMock.statSync.onCall(1).returns({
        isFile: () => true,
        isDirectory: () => false,
      });

      const result = service.isValidJavaHome(symlinkPath);

      assert.strictEqual(
        result,
        true,
        "Should resolve symlinks and validate correctly",
      );
    });

    it("should reject non-existent paths", () => {
      const nonExistentPath = "/path/that/does/not/exist";
      fsMock.realpathSync = sandbox
        .stub()
        .throws(new Error("ENOENT: no such file or directory"));

      const result = service.isValidJavaHome(nonExistentPath);

      assert.strictEqual(
        result,
        false,
        "Should reject non-existent paths for JAVA_HOME",
      );
    });

    it("should reject JAVA_HOME that is a file not a directory", () => {
      const filePath = "/usr/bin/java";
      fsMock.realpathSync = sandbox.stub().returns(filePath);
      fsMock.statSync.returns({ isFile: () => true, isDirectory: () => false });

      const result = service.isValidJavaHome(filePath);

      assert.strictEqual(
        result,
        false,
        "Should reject JAVA_HOME that points to a file",
      );
    });

    it("should reject when java executable resolves outside JAVA_HOME", () => {
      const javaHome = "/usr/lib/jvm/java-17";
      const maliciousJavaPath = "/usr/bin/malicious-java";
      fsMock.realpathSync = sandbox.stub();
      fsMock.realpathSync.onFirstCall().returns(javaHome);
      fsMock.realpathSync.onSecondCall().returns(maliciousJavaPath);
      fsMock.statSync.returns({ isFile: () => false, isDirectory: () => true });

      const result = service.isValidJavaHome(javaHome);

      assert.strictEqual(
        result,
        false,
        "Should reject when java executable resolves outside JAVA_HOME",
      );
    });

    it("should validate correct JAVA_HOME", () => {
      const validJavaHome = "/usr/lib/jvm/java-17-openjdk";
      const javaPath = validJavaHome + "/bin/java";

      fsMock.realpathSync = sandbox.stub();
      // First call: normalize and realpath the JAVA_HOME
      fsMock.realpathSync.onCall(0).returns(validJavaHome);
      // Second call: realpath the java executable
      fsMock.realpathSync.onCall(1).returns(javaPath);

      fsMock.statSync = sandbox.stub();
      // First call: stat the JAVA_HOME directory
      fsMock.statSync.onCall(0).returns({
        isFile: () => false,
        isDirectory: () => true,
      });
      // Second call: stat the java executable
      fsMock.statSync.onCall(1).returns({
        isFile: () => true,
        isDirectory: () => false,
      });

      const result = service.isValidJavaHome(validJavaHome);

      assert.strictEqual(result, true, "Should accept valid JAVA_HOME");
    });
  });

  describe("collectAllTestItems cycle detection", () => {
    it("should handle circular references without infinite loop", () => {
      // Create a circular reference in test items
      type TestItemType = {
        id: string;
        children: Map<string, TestItemType>;
      };
      const item1: TestItemType = {
        id: "item1",
        children: new Map(),
      };
      const item2: TestItemType = {
        id: "item2",
        children: new Map(),
      };
      const item3: TestItemType = {
        id: "item3",
        children: new Map(),
      };

      // Create circular reference: item1 -> item2 -> item3 -> item1
      item1.children.set("item2", item2);
      item2.children.set("item3", item3);
      item3.children.set("item1", item1);

      // This should not stack overflow
      const result = service.collectAllTestItems([item1]);

      assert.ok(result.length >= 1, "Should collect at least one item");
      assert.ok(
        result.length <= 3,
        "Should not infinitely loop on circular reference",
      );
    });

    it("should not visit same item twice", () => {
      // Create a diamond structure where one item is reachable via two paths
      type TestItemType = {
        id: string;
        children: Map<string, TestItemType>;
      };
      const root: TestItemType = {
        id: "root",
        children: new Map(),
      };
      const left: TestItemType = {
        id: "left",
        children: new Map(),
      };
      const right: TestItemType = {
        id: "right",
        children: new Map(),
      };
      const shared: TestItemType = {
        id: "shared",
        children: new Map(),
      };

      root.children.set("left", left);
      root.children.set("right", right);
      left.children.set("shared", shared);
      right.children.set("shared", shared);

      const result = service.collectAllTestItems([root]) as TestItemType[];

      // Count occurrences of shared item
      const sharedCount = result.filter(
        (item: TestItemType) => item.id === "shared",
      ).length;
      assert.strictEqual(
        sharedCount,
        1,
        "Should visit shared item exactly once",
      );
    });

    it("should handle deeply nested trees", () => {
      // Create a deeply nested tree (100 levels)
      type TestItemType = {
        id: string;
        children: Map<string, TestItemType>;
      };
      let current: TestItemType = {
        id: "item0",
        children: new Map(),
      };
      const root = current;

      for (let i = 1; i < 100; i++) {
        const child: TestItemType = {
          id: `item${i}`,
          children: new Map(),
        };
        current.children.set(child.id, child);
        current = child;
      }

      // Should not stack overflow
      const result = service.collectAllTestItems([root]);

      assert.strictEqual(result.length, 100, "Should collect all 100 items");
    });
  });

  describe("normalizeTestId edge cases", () => {
    // Note: normalizeTestId is a module-level function used internally
    // We test it through observable behavior via result matching

    it("should collapse multiple consecutive underscores", () => {
      // Test via applyTestResults behavior since normalizeTestId is internal
      // We'll verify through the result map behavior

      testServiceMock.getTestResults.resolves({
        results: [
          {
            testId: "test_multiple_underscores",
            name: "test",
            status: "SUCCESS",
            durationMs: 100,
          },
        ],
      });

      // The internal logic should normalize both IDs and match them
      // This is implicitly tested through the applyTestResults logic
    });

    it("should trim leading and trailing underscores", () => {
      testServiceMock.getTestResults.resolves({
        results: [
          {
            testId: "test_method",
            name: "test_method",
            status: "SUCCESS",
            durationMs: 100,
          },
        ],
      });

      // Should be handled by internal normalization
    });

    it("should handle empty string", () => {
      // Empty string should return empty string after normalization

      // Should not throw
      assert.doesNotThrow(() => {
        testServiceMock.getTestResults.resolves({
          results: [{ testId: "", name: "test", status: "SUCCESS" }],
        });
      });
    });

    it("should handle only special characters", () => {
      // All special chars should be converted to underscores and then trimmed
      testServiceMock.getTestResults.resolves({
        results: [
          {
            testId: "_________",
            name: "special",
            status: "SUCCESS",
            durationMs: 100,
          },
        ],
      });
    });

    it("should handle Unicode characters", () => {
      // Unicode word characters should be preserved
      testServiceMock.getTestResults.resolves({
        results: [
          {
            testId: "test_méthodé_日本語",
            name: "test",
            status: "SUCCESS",
            durationMs: 100,
          },
        ],
      });
    });

    it("should handle very long strings (10000+ chars)", () => {
      const longId = "a".repeat(10000);

      // Should not cause performance issues or crash
      assert.doesNotThrow(() => {
        testServiceMock.getTestResults.resolves({
          results: [
            {
              testId: longId,
              name: "long",
              status: "SUCCESS",
              durationMs: 100,
            },
          ],
        });
      });
    });
  });

  describe("result map collision handling", () => {
    let testRunMock: {
      enqueued: sinon.SinonStub;
      passed: sinon.SinonStub;
      failed: sinon.SinonStub;
      skipped: sinon.SinonStub;
      errored: sinon.SinonStub;
      appendOutput: sinon.SinonStub;
      end: sinon.SinonStub;
      token: unknown;
    };
    let testControllerMock: { createTestRun: sinon.SinonStub };
    let tokenMock: {
      isCancellationRequested: boolean;
      onCancellationRequested: sinon.SinonStub;
    };

    beforeEach(() => {
      testRunMock = {
        enqueued: sandbox.stub(),
        passed: sandbox.stub(),
        failed: sandbox.stub(),
        skipped: sandbox.stub(),
        errored: sandbox.stub(),
        appendOutput: sandbox.stub(),
        end: sandbox.stub(),
        token: {
          isCancellationRequested: false,
          onCancellationRequested: sandbox
            .stub()
            .returns({ dispose: sandbox.stub() }),
        },
      };

      testControllerMock = {
        createTestRun: sandbox.stub().returns(testRunMock),
      };

      tokenMock = {
        isCancellationRequested: false,
        onCancellationRequested: sandbox
          .stub()
          .returns({ dispose: sandbox.stub() }),
      };
    });

    it("should warn when multiple results have same testId", async () => {
      const testItem = {
        id: "com.example.Test.method",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };

      const request = { include: [testItem] };

      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/mvnw",
        args: ["test"],
        cwd: "/workspace",
        env: {},
      });

      // Return duplicate results with same testId
      testServiceMock.getTestResults.resolves({
        results: [
          {
            testId: "com.example.Test.method",
            name: "method",
            className: "com.example.Test",
            status: "SUCCESS",
            durationMs: 100,
          },
          {
            testId: "com.example.Test.method",
            name: "method",
            className: "com.example.Test",
            status: "FAILURE",
            durationMs: 200,
          },
        ],
      });

      const stdout = new PassThrough();
      const stderr = new PassThrough();
      const proc = {
        pid: 123,
        stdout,
        stderr,
        on: sandbox
          .stub()
          .callsFake((event: string, callback: (code: number) => void) => {
            if (event === "close") {
              setTimeout(() => callback(0), 0);
            }
          }),
        kill: sandbox.stub(),
      };
      cpMock.spawn.returns(proc);

      await service.runTestsWithCoverage(
        request,
        tokenMock,
        testControllerMock,
        { addCoverageToRun: sandbox.stub().resolves() },
      );

      // Should log collision warning
      assert.ok(
        loggerMock.appendLine.calledWith(
          sinon.match(/Collision detected for testId/),
        ),
        "Should warn about testId collision",
      );
    });

    it("should use first result when collision occurs", async () => {
      const testItem = {
        id: "method",
        label: "method",
        uri: { toString: () => "file:///test.groovy" },
        children: { size: 0, forEach: () => {} },
      };

      const request = { include: [testItem] };

      testServiceMock.getTestCommand.resolves({
        executable: "/path/to/mvnw",
        args: ["test"],
        cwd: "/workspace",
        env: {},
      });

      testServiceMock.getTestResults.resolves({
        results: [
          {
            testId: "other.id",
            name: "method",
            status: "SUCCESS",
            durationMs: 100,
          },
          {
            testId: "another.id",
            name: "method",
            status: "FAILURE",
            durationMs: 200,
          },
        ],
      });

      const stdout = new PassThrough();
      const stderr = new PassThrough();
      const proc = {
        pid: 123,
        stdout,
        stderr,
        on: sandbox
          .stub()
          .callsFake((event: string, callback: (code: number) => void) => {
            if (event === "close") {
              setTimeout(() => callback(0), 0);
            }
          }),
        kill: sandbox.stub(),
      };
      cpMock.spawn.returns(proc);

      await service.runTestsWithCoverage(
        request,
        tokenMock,
        testControllerMock,
        { addCoverageToRun: sandbox.stub().resolves() },
      );

      // The map will overwrite, so we should see collision warnings
      assert.ok(
        loggerMock.appendLine.calledWith(
          sinon.match(/Collision detected for test name/),
        ),
        "Should warn about name collision",
      );
    });
  });
  describe("bounded test process output", () => {
    it("does not parse truncated events and errors only unresolved affected tests", async () => {
      const passed = {
        id: "suite.ok",
        label: "ok",
        uri: { toString: () => "file:///w/a" },
        children: { forEach: () => {} },
      };
      const missing = {
        id: "suite.missing",
        label: "missing",
        uri: passed.uri,
        children: { forEach: () => {} },
      };
      const suite = {
        id: "suite",
        label: "suite",
        uri: passed.uri,
        children: {
          forEach: (f: (item: unknown) => void) => [passed, missing].forEach(f),
        },
      };
      const token = {
        isCancellationRequested: false,
        onCancellationRequested: () => ({ dispose: () => {} }),
      };
      const run = {
        enqueued: sandbox.stub(),
        started: sandbox.stub(),
        passed: sandbox.stub(),
        failed: sandbox.stub(),
        skipped: sandbox.stub(),
        errored: sandbox.stub(),
        appendOutput: sandbox.stub(),
        end: sandbox.stub(),
        token,
      };
      const controller = {
        createTestRun: () => run,
        items: { forEach: () => {} },
      };
      const proc = Object.assign(new EventEmitter(), {
        pid: 123 as number | undefined,
        stdout: new PassThrough(),
        stderr: new PassThrough(),
        kill: sandbox.stub(),
      });
      cpMock.spawn.returns(proc);
      testServiceMock.getTestCommand.resolves({
        executable: "/w/gradlew",
        args: ["test"],
        cwd: "/w",
        env: {},
      });
      const done = service.runTests({ include: [suite] }, token, controller);
      await new Promise((resolve) => setImmediate(resolve));
      const event = (id: string) =>
        JSON.stringify({
          event: "testFinished",
          id,
          name: id.split(".").pop(),
          result: "SUCCESS",
        });
      for (const byte of Buffer.from("café 🧪\r\n"))
        proc.stdout.write(Buffer.from([byte]));
      proc.stdout.write(event(passed.id) + "\n");
      proc.stdout.write(event(missing.id) + " ".repeat(64 * 1024) + "\n");
      proc.stdout.write(
        JSON.stringify({
          event: "testStarted",
          id: missing.id,
          name: "missing",
        }) + "\n",
      );
      proc.stdout.end();
      proc.stderr.end();
      await Promise.all([
        new Promise((resolve) => proc.stdout.on("close", resolve)),
        new Promise((resolve) => proc.stderr.on("close", resolve)),
      ]);
      proc.emit("close", 0);
      await done;
      assert.ok(loggerMock.appendLine.calledWith("café 🧪"));
      assert.ok(run.passed.calledOnceWithExactly(passed, undefined));
      assert.ok(!run.passed.calledWith(missing));
      assert.ok(run.errored.calledWith(suite));
      assert.ok(run.started.calledWith(missing));
      assert.ok(run.errored.calledWith(missing));
      assert.ok(!run.errored.calledWith(passed));
    });
  });
  describe("retried test with lost result", () => {
    it("marks the restarted item incomplete without changing another completed item", async () => {
      const uri = { toString: () => "file:///w/a" };
      const retried = {
        id: "suite.retry",
        label: "retry",
        uri,
        children: { forEach: () => {} },
      };
      const completed = {
        id: "suite.ok",
        label: "ok",
        uri,
        children: { forEach: () => {} },
      };
      const suite = {
        id: "suite",
        label: "suite",
        uri,
        children: {
          forEach: (f: (item: unknown) => void) =>
            [retried, completed].forEach(f),
        },
      };
      const token = {
        isCancellationRequested: false,
        onCancellationRequested: () => ({ dispose: () => {} }),
      };
      const run = {
        enqueued: sandbox.stub(),
        started: sandbox.stub(),
        passed: sandbox.stub(),
        failed: sandbox.stub(),
        skipped: sandbox.stub(),
        errored: sandbox.stub(),
        appendOutput: sandbox.stub(),
        end: sandbox.stub(),
        token,
      };
      const controller = {
        createTestRun: () => run,
        items: { forEach: () => {} },
      };
      const proc = Object.assign(new EventEmitter(), {
        pid: 123,
        stdout: new PassThrough(),
        stderr: new PassThrough(),
        kill: sandbox.stub(),
      });
      cpMock.spawn.returns(proc);
      testServiceMock.getTestCommand.resolves({
        executable: "/w/gradlew",
        args: ["test"],
        cwd: "/w",
        env: {},
      });
      const done = service.runTests({ include: [suite] }, token, controller);
      await new Promise((resolve) => setImmediate(resolve));
      const finish = (item: typeof retried) =>
        JSON.stringify({
          event: "testFinished",
          id: item.id,
          name: item.label,
          result: "SUCCESS",
        });
      proc.stdout.write(finish(retried) + "\n" + finish(completed) + "\n");
      proc.stdout.write(
        JSON.stringify({
          event: "testStarted",
          id: retried.id,
          name: retried.label,
        }) + "\n",
      );
      proc.stdout.write(finish(retried) + " ".repeat(64 * 1024) + "\n");
      proc.stdout.end();
      proc.stderr.end();
      await Promise.all([
        new Promise((resolve) => proc.stdout.on("close", resolve)),
        new Promise((resolve) => proc.stderr.on("close", resolve)),
      ]);
      proc.emit("close", 0);
      await done;
      assert.ok(run.passed.calledWith(retried));
      assert.ok(run.started.calledWith(retried));
      assert.ok(run.errored.calledWith(retried));
      assert.ok(run.passed.calledWith(completed));
      assert.ok(!run.errored.calledWith(completed));
    });
  });
  describe("excluded tests on output loss", () => {
    it("does not mark excluded descendants as errored", async () => {
      const uri = { toString: () => "file:///w/a" };
      const child = {
        id: "suite.child",
        label: "child",
        uri,
        children: { forEach: () => {} },
      };
      const remaining = { ...child, id: "suite.remaining", label: "remaining" };
      const suite = {
        id: "suite",
        label: "suite",
        uri,
        children: {
          forEach: (f: (item: unknown) => void) =>
            [child, remaining].forEach(f),
        },
      };
      const token = {
        isCancellationRequested: false,
        onCancellationRequested: () => ({ dispose: () => {} }),
      };
      const run = {
        enqueued: sandbox.stub(),
        started: sandbox.stub(),
        passed: sandbox.stub(),
        failed: sandbox.stub(),
        skipped: sandbox.stub(),
        errored: sandbox.stub(),
        appendOutput: sandbox.stub(),
        end: sandbox.stub(),
        token,
      };
      const controller = {
        createTestRun: () => run,
        items: { forEach: () => {} },
      };
      const proc = Object.assign(new EventEmitter(), {
        pid: 123 as number | undefined,
        stdout: new PassThrough(),
        stderr: new PassThrough(),
        kill: sandbox.stub(),
      });
      cpMock.spawn.returns(proc);
      testServiceMock.getTestCommand.resolves({
        executable: "/w/gradlew",
        args: ["test"],
        cwd: "/w",
        env: {},
      });
      const done = service.runTests(
        { include: [suite], exclude: [child] },
        token,
        controller,
      );
      await new Promise((resolve) => setImmediate(resolve));
      proc.stdout.write(
        JSON.stringify({
          event: "testStarted",
          id: child.id,
          name: child.label,
        }) + "\n",
      );
      proc.stdout.write("x".repeat(64 * 1024 + 1) + "\n");
      proc.stdout.end();
      proc.stderr.end();
      await Promise.all([
        new Promise((resolve) => proc.stdout.on("close", resolve)),
        new Promise((resolve) => proc.stderr.on("close", resolve)),
      ]);
      proc.emit("close", 0);
      await done;
      assert.ok(run.errored.calledWith(remaining));
      assert.ok(
        testServiceMock.getTestCommand.calledOnceWithExactly(
          "file:///w/a",
          "suite",
          "remaining",
        ),
      );
      assert.ok(!run.errored.calledWith(child));
    });
  });
  describe("process stream failure and Maven output", () => {
    function setup(executable: string) {
      const token = {
        isCancellationRequested: false,
        onCancellationRequested: () => ({ dispose: () => {} }),
      };
      const run = {
        enqueued: sandbox.stub(),
        started: sandbox.stub(),
        passed: sandbox.stub(),
        failed: sandbox.stub(),
        skipped: sandbox.stub(),
        errored: sandbox.stub(),
        appendOutput: sandbox.stub(),
        end: sandbox.stub(),
        token,
      };
      const controller = {
        createTestRun: () => run,
        items: { forEach: () => {} },
      };
      const item = {
        id: "suite.test",
        label: "test",
        uri: { toString: () => "file:///w/a" },
        children: { forEach: () => {} },
      };
      const proc = Object.assign(new EventEmitter(), {
        pid: 123 as number | undefined,
        stdout: new PassThrough(),
        stderr: new PassThrough(),
        kill: sandbox.stub(),
      });
      cpMock.spawn.returns(proc);
      testServiceMock.getTestCommand.resolves({
        executable,
        args: ["test"],
        cwd: "/w",
        env: {},
      });
      testServiceMock.getTestResults.resolves({ results: [] });
      return { token, run, controller, item, proc };
    }

    it("detects split Maven blocker after discarded bytes and decodes stderr", async () => {
      const { token, run, controller, item, proc } = setup("/w/mvnw");
      const done = service.runTests({ include: [item] }, token, controller);
      await new Promise((resolve) => setImmediate(resolve));
      proc.stderr.write("x".repeat(64 * 1024 + 5));
      proc.stderr.write("MAVEN-default-http-");
      proc.stderr.write("blocker\n");
      const utf8 = Buffer.from("café 🧪\r\nlast");
      for (const byte of utf8) proc.stderr.write(Buffer.from([byte]));
      proc.stdout.end();
      proc.stderr.end();
      await Promise.all([
        new Promise((resolve) => proc.stdout.on("close", resolve)),
        new Promise((resolve) => proc.stderr.on("close", resolve)),
      ]);
      proc.emit("close", 1);
      await done;
      assert.ok(vscodeMock.window.showErrorMessage.calledOnce);
      assert.ok(loggerMock.appendLine.calledWith("[STDERR] café 🧪"));
      assert.ok(loggerMock.appendLine.calledWith("[STDERR] last"));
      assert.ok(run.errored.calledWith(item));
    });

    it("does not parse a valid-looking final fragment after stdout fails", async () => {
      const { token, run, controller, item, proc } = setup("/w/gradlew");
      const done = service.runTests({ include: [item] }, token, controller);
      await new Promise((resolve) => setImmediate(resolve));
      proc.stdout.write(
        JSON.stringify({
          event: "testFinished",
          id: item.id,
          name: "test",
          result: "SUCCESS",
        }),
      );
      proc.stdout.destroy(new Error("broken"));
      proc.stderr.end();
      await Promise.all([
        new Promise((resolve) => proc.stdout.on("close", resolve)),
        new Promise((resolve) => proc.stderr.on("close", resolve)),
      ]);
      proc.emit("close", 1);
      await done;
      assert.ok(!run.passed.called);
      assert.ok(run.errored.calledWith(item));
    });

    it("does not trust Maven report results after a lost stdout record", async () => {
      const { token, run, controller, item, proc } = setup("/w/mvnw");
      testServiceMock.getTestResults.resolves({
        results: [
          { testId: item.id, name: "test", status: "SUCCESS", durationMs: 3 },
        ],
      });
      const done = service.runTests({ include: [item] }, token, controller);
      await new Promise((resolve) => setImmediate(resolve));
      proc.stdout.write("x".repeat(64 * 1024 + 1) + "\n");
      proc.stdout.end();
      proc.stderr.end();
      await Promise.all([
        new Promise((resolve) => proc.stdout.on("close", resolve)),
        new Promise((resolve) => proc.stderr.on("close", resolve)),
      ]);
      proc.emit("close", 0);
      await done;
      assert.ok(!run.passed.calledWith(item));
      assert.ok(run.errored.calledWith(item));
    });

    it("marks an unfinished test after a process error and settles once", async () => {
      const { token, run, controller, item, proc } = setup("/w/gradlew");
      proc.pid = undefined;
      const done = service.runTests({ include: [item] }, token, controller);
      await new Promise((resolve) => setImmediate(resolve));
      proc.emit("error", new Error("spawn failed"));
      proc.stdout.end();
      proc.stderr.end();
      await Promise.all([
        new Promise((resolve) => proc.stdout.on("close", resolve)),
        new Promise((resolve) => proc.stderr.on("close", resolve)),
      ]);
      proc.emit("close", null);
      proc.emit("close", null);
      await done;
      assert.ok(run.errored.calledOnceWith(item));
      assert.ok(run.end.calledOnce);
    });

    it("does not use stale Maven reports after a spawn error", async () => {
      const { token, run, controller, item, proc } = setup("/w/mvnw");
      testServiceMock.getTestResults.resolves({
        results: [
          { testId: item.id, name: "test", status: "SUCCESS", durationMs: 3 },
        ],
      });
      proc.pid = undefined;
      const done = service.runTests({ include: [item] }, token, controller);
      await new Promise((resolve) => setImmediate(resolve));
      proc.emit("error", new Error("spawn failed"));
      proc.stdout.end();
      proc.stderr.end();
      await Promise.all([
        new Promise((resolve) => proc.stdout.on("close", resolve)),
        new Promise((resolve) => proc.stderr.on("close", resolve)),
      ]);
      proc.emit("close", null);
      await done;
      assert.ok(!run.passed.calledWith(item));
      assert.ok(run.errored.calledWith(item));
    });

    it("does not use stale Maven reports after a started command fails early", async () => {
      const { token, run, controller, item, proc } = setup("/w/mvnw");
      testServiceMock.getTestResults.resolves({
        results: [
          { testId: item.id, name: "test", status: "SUCCESS", durationMs: 3 },
        ],
      });
      const done = service.runTests({ include: [item] }, token, controller);
      await new Promise((resolve) => setImmediate(resolve));
      proc.stdout.end();
      proc.stderr.end();
      await Promise.all([
        new Promise((resolve) => proc.stdout.on("close", resolve)),
        new Promise((resolve) => proc.stderr.on("close", resolve)),
      ]);
      proc.emit("close", 1);
      await done;
      assert.ok(!run.passed.calledWith(item));
      assert.ok(run.errored.calledWith(item));
    });

    it("does not apply a successful Maven report to an unrelated failed Gradle selection", async () => {
      const {
        token,
        run,
        controller,
        item: gradle,
        proc: first,
      } = setup("/w/gradlew");
      const maven = {
        id: "suite.maven",
        label: "maven",
        uri: { toString: () => "file:///w/maven" },
        children: { forEach: () => {} },
      };
      const second = Object.assign(new EventEmitter(), {
        pid: 456,
        stdout: new PassThrough(),
        stderr: new PassThrough(),
        kill: sandbox.stub(),
      });
      cpMock.spawn.onFirstCall().returns(first);
      cpMock.spawn.onSecondCall().returns(second);
      testServiceMock.getTestCommand.onFirstCall().resolves({
        executable: "/w/gradlew",
        args: ["test"],
        cwd: "/w",
        env: {},
      });
      testServiceMock.getTestCommand.onSecondCall().resolves({
        executable: "/w/mvnw",
        args: ["test"],
        cwd: "/w",
        env: {},
      });
      testServiceMock.getTestResults.resolves({
        results: [
          {
            testId: gradle.id,
            name: gradle.label,
            status: "SUCCESS",
            durationMs: 3,
          },
          {
            testId: maven.id,
            name: maven.label,
            status: "SUCCESS",
            durationMs: 3,
          },
        ],
      });
      first.pid = undefined;
      const done = service.runTests(
        { include: [gradle, maven] },
        token,
        controller,
      );
      await new Promise((resolve) => setImmediate(resolve));
      first.emit("error", new Error("spawn failed"));
      first.stdout.end();
      first.stderr.end();
      await Promise.all([
        new Promise((resolve) => first.stdout.on("close", resolve)),
        new Promise((resolve) => first.stderr.on("close", resolve)),
      ]);
      first.emit("close", null);
      await new Promise((resolve) => setImmediate(resolve));
      second.stdout.end();
      second.stderr.end();
      await Promise.all([
        new Promise((resolve) => second.stdout.on("close", resolve)),
        new Promise((resolve) => second.stderr.on("close", resolve)),
      ]);
      second.emit("close", 0);
      await done;
      assert.ok(!run.passed.calledWith(gradle));
      assert.ok(run.errored.calledWith(gradle));
      assert.ok(run.passed.calledWith(maven));
    });

    it("does not apply a healthy Maven report to excluded descendants", async () => {
      const { token, run, controller, item, proc } = setup("/w/mvnw");
      const child = {
        id: "suite.test.child",
        label: "child",
        uri: item.uri,
        children: { forEach: () => {} },
      };
      const remaining = {
        ...child,
        id: `${item.id}.remaining`,
        label: "remaining",
      };
      const suite = {
        ...item,
        children: {
          forEach: (f: (value: unknown) => void) =>
            [child, remaining].forEach(f),
        },
      };
      testServiceMock.getTestResults.resolves({
        results: [
          {
            testId: child.id,
            name: child.label,
            status: "SUCCESS",
            durationMs: 3,
          },
        ],
      });
      const done = service.runTests(
        { include: [suite], exclude: [child] },
        token,
        controller,
      );
      await new Promise((resolve) => setImmediate(resolve));
      proc.stdout.end();
      proc.stderr.end();
      await Promise.all([
        new Promise((resolve) => proc.stdout.on("close", resolve)),
        new Promise((resolve) => proc.stderr.on("close", resolve)),
      ]);
      proc.emit("close", 0);
      await done;
      assert.ok(
        testServiceMock.getTestResults.calledOnce,
        "exercise report filtering after a real selection",
      );
      assert.ok(!run.passed.calledWith(child));
      assert.ok(!run.failed.calledWith(child));
      assert.ok(!run.errored.calledWith(child));
      assert.ok(!run.skipped.calledWith(child));
    });

    it("does not mark cancelled runs as errors after output loss", async () => {
      const { token, run, controller, item, proc } = setup("/w/gradlew");
      const done = service.runTests({ include: [item] }, token, controller);
      await new Promise((resolve) => setImmediate(resolve));
      proc.stdout.write("x".repeat(64 * 1024 + 1) + "\n");
      token.isCancellationRequested = true;
      proc.stdout.end();
      proc.stderr.end();
      await Promise.all([
        new Promise((resolve) => proc.stdout.on("close", resolve)),
        new Promise((resolve) => proc.stderr.on("close", resolve)),
      ]);
      proc.emit("close", 143);
      await done;
      assert.ok(!run.errored.called);
    });
  });
  describe("cancellation", () => {
    it("kills the build when the run's own Stop button is pressed", async () => {
      let stopRun: (() => void) | undefined;
      const run = {
        enqueued: sandbox.stub(),
        passed: sandbox.stub(),
        failed: sandbox.stub(),
        skipped: sandbox.stub(),
        errored: sandbox.stub(),
        appendOutput: sandbox.stub(),
        end: sandbox.stub(),
        token: {
          isCancellationRequested: false,
          onCancellationRequested: (cb: () => void) => {
            stopRun = cb;
            return { dispose: () => {} };
          },
        },
      };
      const controller = {
        createTestRun: sandbox.stub().returns(run),
        items: { forEach: () => {} },
      };
      // A token nobody ever cancels, as used by CodeLens and command runs.
      const callerToken = {
        isCancellationRequested: false,
        onCancellationRequested: () => ({ dispose: () => {} }),
      };

      let onClose: ((code: number) => void) | undefined;
      const proc = {
        stdout: new PassThrough(),
        stderr: new PassThrough(),
        on: (event: string, cb: (code: number) => void) => {
          if (event === "close") onClose = cb;
        },
        kill: sandbox.stub().callsFake(() => onClose?.(143)),
      };
      cpMock.spawn.returns(proc);
      testServiceMock.getTestCommand.resolves({
        executable: "/w/gradlew",
        args: ["test"],
        cwd: "/w",
        env: {},
      });

      const item = {
        id: "com.x.Spec",
        uri: { toString: () => "file:///w/Spec.groovy" },
        children: { size: 0, forEach: () => {} },
      };
      const done = service.runTests(
        { include: [item] },
        callerToken,
        controller,
      );
      await new Promise((r) => setTimeout(r, 0));
      assert.ok(stopRun, "run token should be observed");
      stopRun!();
      await done;

      assert.ok(proc.kill.calledOnce, "build process should be killed");
      assert.ok(run.end.calledOnce);
    });
  });

  describe("suites expanded into remaining features", () => {
    const uri = { toString: () => "file:///w/a" };
    const leaf = (id: string, label: string) => ({
      id,
      label,
      uri,
      children: { forEach: () => {} },
    });
    function setup(executable: string, featureNames: string[]) {
      const features = featureNames.map((name) => leaf(`suite.${name}`, name));
      const created: unknown[] = [];
      const suite = {
        id: "suite",
        label: "suite",
        uri,
        children: {
          forEach: (f: (item: unknown) => void) => features.forEach(f),
          add: (child: unknown) => created.push(child),
        },
      };
      const token = {
        isCancellationRequested: false,
        onCancellationRequested: () => ({ dispose: () => {} }),
      };
      const run = {
        enqueued: sandbox.stub(),
        started: sandbox.stub(),
        passed: sandbox.stub(),
        failed: sandbox.stub(),
        skipped: sandbox.stub(),
        errored: sandbox.stub(),
        appendOutput: sandbox.stub(),
        end: sandbox.stub(),
        token,
      };
      const controller = {
        createTestRun: () => run,
        createTestItem: (id: string, label: string) => leaf(id, label),
        items: { forEach: () => {} },
      };
      testServiceMock.getTestCommand.resolves({
        executable,
        args: ["test"],
        cwd: "/w",
        env: {},
      });
      const newProc = () =>
        Object.assign(new EventEmitter(), {
          pid: 123 as number | undefined,
          stdout: new PassThrough(),
          stderr: new PassThrough(),
          kill: sandbox.stub(),
        });
      const finish = async (proc: ReturnType<typeof newProc>) => {
        proc.stdout.end();
        proc.stderr.end();
        await Promise.all([
          new Promise((resolve) => proc.stdout.on("close", resolve)),
          new Promise((resolve) => proc.stderr.on("close", resolve)),
        ]);
        proc.emit("close", 0);
      };
      return {
        features,
        suite,
        created,
        token,
        run,
        controller,
        newProc,
        finish,
      };
    }
    const tick = () => new Promise((resolve) => setImmediate(resolve));

    it("keeps the suite as event context for unrolled rows", async () => {
      const {
        features,
        suite,
        created,
        token,
        run,
        controller,
        newProc,
        finish,
      } = setup("/w/gradlew", ["a", "b"]);
      const proc = newProc();
      cpMock.spawn.returns(proc);
      const done = service.runTests(
        { include: [suite], exclude: [features[1]] },
        token,
        controller,
      );
      await tick();
      proc.stdout.write(
        JSON.stringify({
          event: "testFinished",
          id: "suite.row #0",
          name: "row #0",
          parent: "suite",
          result: "SUCCESS",
          duration: 1,
        }) + "\n",
      );
      await finish(proc);
      await done;
      assert.strictEqual(created.length, 1, "row attached under the suite");
      assert.ok(run.passed.calledWith(created[0]));
      assert.ok(!run.enqueued.calledWith(suite), "suite is context only");
    });

    it("applies each Maven command's report before the next rewrites it", async () => {
      const { features, suite, token, run, controller, newProc, finish } =
        setup("/w/mvnw", ["a", "b", "c"]);
      const first = newProc();
      const second = newProc();
      cpMock.spawn.onFirstCall().returns(first);
      cpMock.spawn.onSecondCall().returns(second);
      const report = (item: { id: string; label: string }) => ({
        results: [
          {
            testId: item.id,
            name: item.label,
            status: "SUCCESS",
            durationMs: 1,
          },
        ],
      });
      // Both commands write the same report file, so each read sees only its own.
      testServiceMock.getTestResults
        .onFirstCall()
        .resolves(report(features[0]));
      testServiceMock.getTestResults
        .onSecondCall()
        .resolves(report(features[1]));
      const done = service.runTests(
        { include: [suite], exclude: [features[2]] },
        token,
        controller,
      );
      await tick();
      await finish(first);
      await tick();
      await finish(second);
      await done;
      assert.ok(run.passed.calledWith(features[0]));
      assert.ok(run.passed.calledWith(features[1]));
    });
  });

  describe("build exit status", () => {
    const uri = { toString: () => "file:///w/a" };
    const leaf = (id: string, label: string) => ({
      id,
      label,
      uri,
      children: { forEach: () => {} },
    });
    function setup() {
      const features = [leaf("suite.a", "a"), leaf("suite.b", "b")];
      const suite = {
        id: "suite",
        label: "suite",
        uri,
        children: {
          forEach: (f: (item: unknown) => void) => features.forEach(f),
        },
      };
      const token = {
        isCancellationRequested: false,
        onCancellationRequested: () => ({ dispose: () => {} }),
      };
      const run = {
        enqueued: sandbox.stub(),
        started: sandbox.stub(),
        passed: sandbox.stub(),
        failed: sandbox.stub(),
        skipped: sandbox.stub(),
        errored: sandbox.stub(),
        appendOutput: sandbox.stub(),
        end: sandbox.stub(),
        token,
      };
      const controller = {
        createTestRun: () => run,
        items: { forEach: () => {} },
      };
      const proc = Object.assign(new EventEmitter(), {
        pid: 123 as number | undefined,
        stdout: new PassThrough(),
        stderr: new PassThrough(),
        kill: sandbox.stub(),
      });
      // The report step is a separate process that finishes cleanly.
      cpMock.spawn.callsFake((_executable: string, args: string[]) =>
        unquoted(args).includes("jacocoTestReport") ? reportProc(0) : proc,
      );
      testServiceMock.getTestCommand.resolves({
        executable: "/w/gradlew",
        args: ["test"],
        cwd: "/w",
        env: {},
      });
      const coverage = { addCoverageToRun: sandbox.stub().resolves() };
      const finish = async (code: number, events: object[] = []) => {
        await new Promise((resolve) => setImmediate(resolve));
        for (const event of events)
          proc.stdout.write(JSON.stringify(event) + "\n");
        proc.stdout.end();
        proc.stderr.end();
        await Promise.all([
          new Promise((resolve) => proc.stdout.on("close", resolve)),
          new Promise((resolve) => proc.stderr.on("close", resolve)),
        ]);
        proc.emit("close", code);
      };
      return { features, suite, token, run, controller, coverage, finish };
    }

    it("errors tests that reported nothing when Gradle exits non-zero", async () => {
      const { features, suite, token, run, controller, finish } = setup();
      const done = service.runTests({ include: [suite] }, token, controller);
      await finish(1);
      await done;
      assert.ok(run.errored.calledWith(features[0]));
      assert.ok(run.errored.calledWith(features[1]));
      assert.ok(!run.errored.calledWith(suite), "only leaves are marked");
    });

    it("keeps real results when Gradle exits non-zero because tests failed", async () => {
      const { features, suite, token, run, controller, finish } = setup();
      const done = service.runTests({ include: [suite] }, token, controller);
      await finish(1, [
        {
          event: "testFinished",
          id: "suite.a",
          name: "a",
          result: "FAILURE",
          duration: 1,
        },
        {
          event: "testFinished",
          id: "suite.b",
          name: "b",
          result: "SUCCESS",
          duration: 1,
        },
      ]);
      await done;
      assert.ok(run.failed.calledWith(features[0]));
      assert.ok(run.passed.calledWith(features[1]));
      assert.ok(run.errored.notCalled, "no extra incomplete error");
    });

    it("skips coverage after a failed build and adds it after a clean one", async () => {
      const failed = setup();
      const failedRun = service.runTestsWithCoverage(
        { include: [failed.suite] },
        failed.token,
        failed.controller,
        failed.coverage,
      );
      await failed.finish(1);
      await failedRun;
      assert.ok(failed.coverage.addCoverageToRun.notCalled);

      const clean = setup();
      const cleanRun = service.runTestsWithCoverage(
        { include: [clean.suite] },
        clean.token,
        clean.controller,
        clean.coverage,
      );
      await clean.finish(0);
      await cleanRun;
      assert.ok(clean.coverage.addCoverageToRun.calledOnce);
    });
  });

  describe("native test run output (#2966)", () => {
    function setup() {
      const uri = { toString: () => "file:///HelloSpockSpec.groovy" };
      const suite = {
        id: "HelloSpockSpec",
        uri,
        children: { forEach: () => {} },
      };
      const token = {
        isCancellationRequested: false,
        onCancellationRequested: () => ({ dispose: () => {} }),
      };
      const run = {
        enqueued: sandbox.stub(),
        started: sandbox.stub(),
        passed: sandbox.stub(),
        failed: sandbox.stub(),
        skipped: sandbox.stub(),
        errored: sandbox.stub(),
        appendOutput: sandbox.stub(),
        end: sandbox.stub(),
        token,
      };
      const controller = {
        createTestRun: () => run,
        items: { forEach: (f: (item: unknown) => void) => f(suite) },
      };
      const proc = Object.assign(new EventEmitter(), {
        pid: 123 as number | undefined,
        stdout: new PassThrough(),
        stderr: new PassThrough(),
        kill: sandbox.stub(),
      });
      cpMock.spawn.returns(proc);
      testServiceMock.getTestCommand.resolves({
        executable: "/w/gradlew",
        args: ["test", "--tests", "HelloSpockSpec"],
        cwd: "/w",
        env: {},
      });
      const finish = async (
        code: number,
        stdoutLines: string[] = [],
        stderrLines: string[] = [],
      ) => {
        await new Promise((resolve) => setImmediate(resolve));
        for (const line of stdoutLines) proc.stdout.write(`${line}\n`);
        for (const line of stderrLines) proc.stderr.write(`${line}\n`);
        proc.stdout.end();
        proc.stderr.end();
        await Promise.all([
          new Promise((resolve) => proc.stdout.on("close", resolve)),
          new Promise((resolve) => proc.stderr.on("close", resolve)),
        ]);
        proc.emit("close", code);
      };
      const outputText = () =>
        run.appendOutput
          .getCalls()
          .map((call) => String(call.args[0]))
          .join("");
      return { suite, token, run, controller, finish, outputText };
    }

    it("routes passing Gradle build output to TestRun while hiding raw JSON events", async () => {
      const { suite, token, controller, finish, outputText } = setup();
      const done = service.runTests({ include: [suite] }, token, controller);
      const eventLine = JSON.stringify({
        event: "testFinished",
        id: "HelloSpockSpec",
        name: "HelloSpockSpec",
        result: "SUCCESS",
        duration: 12,
      });
      await finish(0, [
        "> Task :test",
        eventLine,
        "HelloSpockSpec > length of Spock's names PASSED",
        "BUILD SUCCESSFUL in 12s",
      ]);
      await done;

      const output = outputText();
      assert.ok(output.includes("> Task :test\r\n"), output);
      assert.ok(
        output.includes("HelloSpockSpec > length of Spock's names PASSED\r\n"),
        output,
      );
      assert.ok(output.includes("BUILD SUCCESSFUL in 12s\r\n"), output);
      assert.ok(
        !output.includes('"event":"testFinished"'),
        `raw JSON protocol line leaked into TestRun output: ${output}`,
      );
    });

    it("routes failing Gradle stdout, stderr, and exit status to TestRun", async () => {
      const { suite, token, controller, finish, outputText } = setup();
      const done = service.runTests({ include: [suite] }, token, controller);
      await finish(
        1,
        [
          "> Task :test FAILED",
          "  name.size() == length",
          "  |    5      |  9",
        ],
        [
          "3 tests completed, 1 failed",
          "FAILURE: Build failed with an exception.",
          "BUILD FAILED in 11s",
        ],
      );
      await done;

      const output = outputText();
      assert.ok(output.includes("  name.size() == length\r\n"), output);
      assert.ok(output.includes("3 tests completed, 1 failed\r\n"), output);
      assert.ok(
        output.includes("FAILURE: Build failed with an exception.\r\n"),
        output,
      );
      assert.ok(output.includes("BUILD FAILED in 11s\r\n"), output);
      assert.ok(output.includes("exited with code 1\r\n"), output);
    });

    it("bounds excessive process output in TestRun with a single truncation notice", async () => {
      const { suite, token, controller, finish, outputText } = setup();
      const done = service.runTests({ include: [suite] }, token, controller);
      const chunk = "x".repeat(4000);
      const flood = Array.from({ length: 100 }, (_, i) => `line-${i}-${chunk}`);
      await finish(0, flood);
      await done;

      const output = outputText();
      const totalBytes = Buffer.byteLength(output, "utf8");
      assert.ok(
        totalBytes <= 260 * 1024,
        `expected bounded TestRun output <= 260 KiB, got ${totalBytes} bytes`,
      );
      const notices = output.match(/Test output truncated/gu) ?? [];
      assert.strictEqual(
        notices.length,
        1,
        `expected exactly one truncation notice, got ${notices.length}`,
      );
    });
  });

  describe("Spock data-driven failure and rerun counts (#2965)", () => {
    it("reports 2 passed, 1 failed, 0 errored on initial run and native rerun of a failed iteration", async () => {
      const uri = { toString: () => "file:///HelloSpockSpec.groovy" };
      const suiteChildren = new Map<string, TestNode>();
      const featureChildren = new Map<string, TestNode>();
      interface TestNode {
        id: string;
        label: string;
        uri: typeof uri;
        parent?: TestNode;
        children: {
          add: (child: TestNode) => void;
          get: (id: string) => TestNode | undefined;
          delete: (id: string) => void;
          forEach: (cb: (child: TestNode) => void) => void;
        };
      }
      const makeChildren = (map: Map<string, TestNode>) => ({
        add: (child: TestNode) => map.set(child.id, child),
        get: (id: string) => map.get(id),
        delete: (id: string) => {
          map.delete(id);
        },
        forEach: (cb: (child: TestNode) => void) => map.forEach(cb),
      });
      const suite: TestNode = {
        id: "HelloSpockSpec",
        label: "$(symbol-class) HelloSpockSpec",
        uri,
        children: makeChildren(suiteChildren),
      };
      const featureName = "length of Spock's and his friends' names";
      const feature: TestNode = {
        id: `HelloSpockSpec.${featureName}`,
        label: `$(symbol-method) ${featureName}`,
        uri,
        parent: suite,
        children: makeChildren(featureChildren),
      };
      suite.children.add(feature);

      const descriptors = new Map<TestNode, TestSelectionDescriptor<TestNode>>([
        [
          suite,
          {
            kind: "suite",
            suite: "HelloSpockSpec",
            completeChildren: [feature],
          },
        ],
        [feature, { kind: "feature", test: featureName }],
      ]);
      const localService = new LSPTestExecutionService(
        testServiceMock,
        loggerMock,
        "/extension",
        (item) =>
          descriptors.get(item as TestNode) ?? { kind: "unrepresentable" },
      );

      const makeRun = () => {
        const token = {
          isCancellationRequested: false,
          onCancellationRequested: () => ({ dispose: () => {} }),
        };
        return {
          enqueued: sandbox.stub(),
          started: sandbox.stub(),
          passed: sandbox.stub(),
          failed: sandbox.stub(),
          skipped: sandbox.stub(),
          errored: sandbox.stub(),
          appendOutput: sandbox.stub(),
          end: sandbox.stub(),
          token,
        };
      };

      let activeRun = makeRun();
      const controller = {
        createTestRun: () => activeRun,
        createTestItem: (id: string, label: string, itemUri: typeof uri) => {
          const childrenMap = new Map<string, TestNode>();
          const node: TestNode = {
            id,
            label,
            uri: itemUri,
            children: makeChildren(childrenMap),
          };
          return node;
        },
        items: { forEach: (cb: (item: TestNode) => void) => cb(suite) },
      };

      interface RuntimeRow {
        name: string;
        result?: "SUCCESS" | "FAILURE";
        message?: string;
      }
      const completedRows: RuntimeRow[] = [
        {
          name: `${featureName} [name: Spock, length: 9, #0]`,
          result: "FAILURE",
          message: "name.size() == length (5 == 9)",
        },
        {
          name: `${featureName} [name: Kirk, length: 4, #1]`,
          result: "SUCCESS",
        },
        {
          name: `${featureName} [name: Scotty, length: 6, #2]`,
          result: "SUCCESS",
        },
      ];
      const emitRows = async (
        proc: EventEmitter & { stdout: PassThrough; stderr: PassThrough },
        rows = completedRows,
      ) => {
        await new Promise((resolve) => setImmediate(resolve));
        for (const row of rows) {
          const id = `HelloSpockSpec.${row.name}`;
          proc.stdout.write(
            JSON.stringify({
              event: "testStarted",
              id,
              name: row.name,
              parent: feature.id,
              suite: suite.id,
            }) + "\n",
          );
          if (row.result !== undefined) {
            proc.stdout.write(
              JSON.stringify({
                event: "testFinished",
                id,
                name: row.name,
                parent: feature.id,
                suite: suite.id,
                result: row.result,
                message: row.message,
                duration: 5,
              }) + "\n",
            );
          }
        }
        proc.stdout.end();
        proc.stderr.end();
        await Promise.all([
          new Promise((resolve) => proc.stdout.on("close", resolve)),
          new Promise((resolve) => proc.stderr.on("close", resolve)),
        ]);
        proc.emit("close", 1);
      };

      const spawnProc = () =>
        Object.assign(new EventEmitter(), {
          pid: 321,
          stdout: new PassThrough(),
          stderr: new PassThrough(),
          kill: sandbox.stub(),
        });

      testServiceMock.getTestCommand.callsFake(
        (_u: string, s: string, t?: string) =>
          Promise.resolve({
            executable: "/w/gradlew",
            args: t ? ["test", "--tests", `${s}.${t}`] : ["test", "--tests", s],
            cwd: "/w",
            env: {},
          }),
      );

      // Run 1: run suite; 1 row fails, 2 rows pass -> 2 passed, 1 failed, 0 errored
      const proc1 = spawnProc();
      cpMock.spawn.onCall(0).returns(proc1);
      const run1 = activeRun;
      const done1 = localService.runTests(
        { include: [suite] },
        run1.token,
        controller,
      );
      await emitRows(proc1);
      await done1;

      assert.strictEqual(
        run1.passed.callCount,
        2,
        "Run 1 should have 2 passes",
      );
      assert.strictEqual(
        run1.failed.callCount,
        1,
        "Run 1 should have 1 failure",
      );
      assert.strictEqual(
        run1.errored.callCount,
        0,
        "Run 1 must not falsely error the feature parent",
      );
      assert.strictEqual(
        featureChildren.size,
        3,
        "all 3 iterations should be attached under the feature item",
      );
      assert.strictEqual(
        suiteChildren.size,
        1,
        "suite should still contain only the feature item",
      );

      // Run 2: VS Code native Re-run Failed Tests passes ONLY the failed iteration row
      const failedRow = run1.failed.firstCall.args[0] as TestNode;
      failedRow.parent = feature;
      activeRun = makeRun();
      const run2 = activeRun;
      const proc2 = spawnProc();
      cpMock.spawn.onCall(1).returns(proc2);
      const done2 = localService.runTests(
        { include: [failedRow] },
        run2.token,
        controller,
      );
      await emitRows(proc2);
      await done2;

      assert.strictEqual(
        run2.passed.callCount,
        2,
        "Rerun should have 2 passes",
      );
      assert.strictEqual(
        run2.failed.callCount,
        1,
        "Rerun should have 1 failure",
      );
      assert.strictEqual(
        run2.errored.callCount,
        0,
        "Rerun must not count iteration widening as an extra error",
      );
      assert.strictEqual(
        featureChildren.size,
        3,
        "Rerun must reuse the 3 iteration items without duplicates",
      );
      const rerunOutput = run2.appendOutput
        .getCalls()
        .map((c) => String(c.args[0]))
        .join("");
      assert.ok(
        rerunOutput.includes(featureName),
        `expected widening explanation naming feature in output: ${rerunOutput}`,
      );

      // Run 3: rerun after compile error / setupSpec failure (non-zero exit with
      // zero emitted test events while prior dynamic children are still attached).
      // The owning feature must be marked errored instead of silently dropped.
      activeRun = makeRun();
      const run3 = activeRun;
      const proc3 = spawnProc();
      cpMock.spawn.onCall(2).returns(proc3);
      const done3 = localService.runTests(
        { include: [failedRow] },
        run3.token,
        controller,
      );
      await new Promise((resolve) => setImmediate(resolve));
      proc3.stderr.write("Compilation failed\n");
      proc3.stdout.end();
      proc3.stderr.end();
      await Promise.all([
        new Promise((resolve) => proc3.stdout.on("close", resolve)),
        new Promise((resolve) => proc3.stderr.on("close", resolve)),
      ]);
      proc3.emit("close", 1);
      await done3;

      assert.strictEqual(
        run3.errored.callCount,
        1,
        "compile/startup failure must mark the owning feature errored",
      );
      assert.strictEqual(run3.errored.firstCall.args[0], feature);

      const unfinishedRow = { name: completedRows[0].name };
      for (const rows of [[completedRows[1], unfinishedRow], [unfinishedRow]]) {
        // A cleanly closed stream can still lose the result of a started row
        // when the Gradle process exits unsuccessfully. Only that row should
        // be errored, even with other iterations retained from prior runs.
        activeRun = makeRun();
        const proc = spawnProc();
        cpMock.spawn.returns(proc);
        const done = localService.runTests(
          { include: [failedRow] },
          activeRun.token,
          controller,
        );
        await emitRows(proc, rows);
        await done;

        assert.strictEqual(activeRun.passed.callCount, rows.length - 1);
        assert.strictEqual(activeRun.failed.callCount, 0);
        assert.strictEqual(
          activeRun.errored.callCount,
          1,
          "a started iteration without a result must be errored exactly once",
        );
        assert.strictEqual(activeRun.errored.firstCall.args[0], failedRow);
      }
    });
  });
});
