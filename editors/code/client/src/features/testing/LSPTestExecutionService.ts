// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as vscode from "vscode";
import * as cp from "child_process";
import * as path from "path";
import * as fs from "fs";
import { createBoundedLines, pipeBoundedLines } from "../../utils/boundedLines";
import { ITestExecutionService } from "./ITestExecutionService";
import {
  planRunItems,
  RefusalReason,
  RefusedSelection,
  TestSelectionDescriptor,
  TestTarget,
  WidenedSelection,
} from "./testTarget";
import {
  buildProcessInvocation,
  buildToolOf,
  killProcessTree,
  ProcessInvocation,
  withJavaHome,
} from "./processInvocation";
import { TestService, TestCommand, TestResultItem } from "./TestService";
import { TestEventConsumer } from "./TestEventConsumer";
import { CoverageService } from "./CoverageService";
import {
  COVERAGE_REPORT_UNAVAILABLE,
  coverageReportCommand,
  isJacocoPluginMissing,
} from "./coverageReport";

/** How much of a report command's output is kept for diagnostics. */
const REPORT_OUTPUT_LIMIT = 8192;

/** Maximum process output routed into a single VS Code TestRun (256 KiB). */
const TEST_RUN_OUTPUT_LIMIT_BYTES = 256 * 1024;
const TEST_RUN_OUTPUT_TRUNCATED_NOTICE =
  "[Testing] Test output truncated after 256 KiB; see the Groovy Tests output channel for complete logs.\r\n";

function createBoundedRunOutput(
  run: vscode.TestRun,
  maxBytes: number = TEST_RUN_OUTPUT_LIMIT_BYTES,
): (line: string) => void {
  let bytesWritten = 0;
  let truncated = false;
  return (line: string) => {
    if (truncated) return;
    const formatted = `${line.replace(/\r?\n/gu, "\r\n")}\r\n`;
    const byteLength = Buffer.byteLength(formatted, "utf8");
    if (bytesWritten + byteLength > maxBytes) {
      truncated = true;
      run.appendOutput(TEST_RUN_OUTPUT_TRUNCATED_NOTICE);
      return;
    }
    bytesWritten += byteLength;
    run.appendOutput(formatted);
  };
}

interface TestRunOptions {
  withCoverage?: boolean;
  coverageService?: CoverageService;
}

// Note: kept at module scope for potential reuse by other test-related utilities
// in this module. If it remains used only by LSPTestExecutionService long-term,
// it could be moved into the class as a private static helper.
function normalizeTestId(id: string): string {
  return (
    id
      // Replace one or more invalid characters with a single underscore
      .replace(/[^\w.]+/g, "_")
      // Remove leading or trailing underscores
      .replace(/^_+|_+$/g, "")
  );
}

/** Detect fixed ASCII Maven messages with bounded state, even in discarded bytes. */
function createHttpBlockerMatcher(
  found: () => void,
): (chunk: Buffer | string) => void {
  const patterns = [
    "maven-default-http-blocker",
    "blocked mirror for repositories",
  ].map((text) => Buffer.from(text));
  const tables = patterns.map((pattern) => {
    const prefix = new Array<number>(pattern.length).fill(0);
    for (let i = 1, j = 0; i < pattern.length; i++) {
      while (j > 0 && pattern[i] !== pattern[j]) j = prefix[j - 1];
      if (pattern[i] === pattern[j]) j++;
      prefix[i] = j;
    }
    return prefix;
  });
  const states = patterns.map(() => 0);
  return (chunk) => {
    if (!Buffer.isBuffer(chunk)) return;
    for (const value of chunk) {
      const byte = value >= 65 && value <= 90 ? value + 32 : value;
      for (let i = 0; i < patterns.length; i++) {
        const pattern = patterns[i];
        const prefix = tables[i];
        let j = states[i];
        if (byte === 10 || byte === 13) {
          states[i] = 0;
          continue;
        }
        while (j > 0 && byte !== pattern[j]) j = prefix[j - 1];
        if (byte === pattern[j]) j++;
        if (j === pattern.length) {
          found();
          j = prefix[j - 1];
        }
        states[i] = j;
      }
    }
  };
}

/** The build command for a test item cannot be spawned safely. */
class UnrunnableCommandError extends Error {}

const REFUSAL_MESSAGES: Readonly<Record<RefusalReason, string>> = {
  "unrunnable-iteration":
    "A single test iteration cannot be run on its own. Run its whole test instead.",
  "excluded-iteration":
    "An excluded test iteration may belong to it, and a run cannot leave out a single iteration. Exclude the whole test instead.",
  "ambiguous-feature-name":
    "A test with the same name (an overload) is excluded, and tests that share a name cannot be run apart. Run or exclude them together.",
};

function itemName(item: vscode.TestItem): string {
  return item.label || item.id;
}

export class LSPTestExecutionService implements ITestExecutionService {
  private readonly initScriptPath: string;

  constructor(
    private readonly testService: TestService,
    private readonly logger: vscode.OutputChannel,
    extensionPath: string,
    private readonly describeItem: (
      item: vscode.TestItem,
    ) => TestSelectionDescriptor<vscode.TestItem>,
  ) {
    this.initScriptPath = path.join(
      extensionPath,
      "resources",
      "test-events.init.gradle",
    );
  }

  async runTests(
    request: vscode.TestRunRequest,
    token: vscode.CancellationToken,
    testController: vscode.TestController,
  ): Promise<void> {
    return this.runTestsInternal(request, token, testController, {});
  }

  async runTestsWithCoverage(
    request: vscode.TestRunRequest,
    token: vscode.CancellationToken,
    testController: vscode.TestController,
    coverageService: CoverageService,
  ): Promise<void> {
    return this.runTestsInternal(request, token, testController, {
      withCoverage: true,
      coverageService,
    });
  }

  private async runTestsInternal(
    request: vscode.TestRunRequest,
    token: vscode.CancellationToken,
    testController: vscode.TestController,
    options: TestRunOptions = {},
  ): Promise<void> {
    const run = testController.createTestRun(request);
    // Runs started from commands or CodeLens pass a token nobody cancels;
    // the run's own token is what Test Explorer's Stop button cancels.
    const tokens = [token, run.token];
    const isCancelled = () => tokens.some((t) => t.isCancellationRequested);
    let consumer: TestEventConsumer | undefined;
    const cancellationSubscriptions: vscode.Disposable[] = [];
    try {
      if (isCancelled()) return;
      const plan = planRunItems(
        request.include,
        request.exclude,
        testController.items,
        this.describeItem,
      );
      if (plan.kind === "unsupported") {
        const message =
          plan.reason === "incomplete-suite"
            ? "Cannot run this selection: discovery has not established all suite children. Refresh tests and try again."
            : "Cannot run this selection exactly: the test tree changed or contradicts discovery. Refresh tests and try again.";
        // Mark the cause only when the user asked to run it; an excluded or
        // stale item keeps its status and is named in the output instead.
        const requested: vscode.TestItem[] = [];
        if (request.include) requested.push(...request.include);
        else testController.items.forEach((item) => requested.push(item));
        if (requested.includes(plan.item)) {
          this.markErrored(run, plan.item, message);
        }
        this.reportPlanningFailure(
          run,
          `${message} Nothing was run. Cause: ${itemName(plan.item)}`,
        );
        return;
      }
      this.reportRefusedSelections(run, plan.refused);
      this.reportWidenedSelections(run, plan.widened);
      if (plan.selections.length === 0) return;
      // Validate the entire selection before requesting any command. IDs are
      // opaque UI identity; targets were bound from discovery metadata.
      const targets: {
        item: vscode.TestItem;
        target: Readonly<TestTarget>;
        uri: string;
      }[] = [];
      for (const { item, target } of plan.selections) {
        const uri = item.uri?.toString();
        if (!uri) {
          this.reportPlanningFailure(
            run,
            "Cannot run this selection: a test has no source URI. Refresh tests and try again.",
          );
          return;
        }
        targets.push({ item, target, uri });
      }

      const prepared: {
        item: vscode.TestItem;
        command: TestCommand;
        invocation: ProcessInvocation;
      }[] = [];
      // Stop must release the UI run even when command generation does not
      // settle. Promise.race also observes a losing lookup's later rejection.
      const lookupCancelled = Symbol("cancelled test command lookup");
      const cancelled = new Promise<typeof lookupCancelled>((resolve) => {
        for (const cancellationToken of tokens) {
          cancellationSubscriptions.push(
            cancellationToken.onCancellationRequested(() =>
              resolve(lookupCancelled),
            ),
          );
        }
      });
      for (const { item, target, uri } of targets) {
        if (isCancelled()) return;
        const command = await Promise.race([
          this.testService.getTestCommand(uri, target.suite, target.test),
          cancelled,
        ]);
        if (command === lookupCancelled || isCancelled()) return;
        if (!command) {
          const message =
            "No test execution command was returned. The entire selection was cancelled before starting any tests.";
          run.errored(item, new vscode.TestMessage(message));
          this.reportPlanningFailure(run, message);
          return;
        }
        // Coverage runs the tests alone; the report is a separate step below.
        const executableCommand = { ...command, args: [...command.args] };
        try {
          prepared.push({
            item,
            command: executableCommand,
            invocation: this.prepareInvocation(executableCommand),
          });
        } catch (error) {
          if (!(error instanceof UnrunnableCommandError)) throw error;
          run.errored(item, new vscode.TestMessage(error.message));
          this.reportPlanningFailure(run, error.message);
          return;
        }
      }
      if (isCancelled()) return;
      const testsToRun = prepared.map(({ item }) => item);
      consumer = new TestEventConsumer(run, this.logger, testController);
      for (const item of this.collectAllTestItems(testsToRun)) {
        consumer.registerTestItem(item.id, item);
      }
      // A suite expanded into its remaining features is not itself a target,
      // but events for unrolled rows name it as their parent. Register the
      // ancestors as event context only; they are not enqueued or executed.
      const contextSeen = new Set<vscode.TestItem>();
      for (const item of testsToRun) {
        for (
          let ancestor = item.parent;
          ancestor && !contextSeen.has(ancestor);
          ancestor = ancestor.parent
        ) {
          contextSeen.add(ancestor);
          consumer.registerTestItem(ancestor.id, ancestor);
        }
      }
      for (const item of testsToRun) run.enqueued(item);

      // Get workspace URI for LSP requests
      const workspaceFolder = vscode.workspace.workspaceFolders?.[0];
      const workspaceUri = workspaceFolder?.uri.toString() || "";

      const affectedByLoss = new Set<vscode.TestItem>();
      // Leaves of commands that exited non-zero with a readable stream: tests
      // that reported nothing (compile error, bad filter) get an error below.
      const failedExitLeaves = new Set<vscode.TestItem>();
      // Coverage is only meaningful when every command ran to a clean exit.
      let allCommandsSucceeded = true;
      const excluded = new Set(this.collectAllTestItems(request.exclude ?? []));
      const appendRunOutput = createBoundedRunOutput(run);

      for (const { item, command, invocation } of prepared) {
        if (isCancelled()) break;
        const isMaven = buildToolOf(command.executable) === "maven";

        const outcome = await this.executeCommand(
          command,
          invocation,
          consumer,
          tokens,
          appendRunOutput,
        );
        if (outcome.incomplete || outcome.failedExit || !outcome.spawned) {
          allCommandsSucceeded = false;
        }
        if (outcome.incomplete) {
          for (const affected of this.collectAllTestItems([item]))
            affectedByLoss.add(affected);
        } else if (outcome.failedExit) {
          for (const affected of this.collectAllTestItems([item])) {
            // TODO(#3025): Prune retained runtime rows across runs. Until then,
            // only rows that actually started in this run need a result.
            if (
              this.isStructuralLeaf(affected) ||
              (this.describeItem(affected).kind === "unrepresentable" &&
                consumer.wasStarted(affected))
            ) {
              failedExitLeaves.add(affected);
            }
          }
        }
        // The time filter proves a report is fresh, not that the run passed;
        // do not apply reports to failed or incomplete executions.
        // Apply right after each command: consecutive runs of one suite
        // rewrite the same Surefire report file, so a later command would
        // otherwise replace the earlier command's results before they are read.
        if (
          isMaven &&
          outcome.spawned &&
          !outcome.incomplete &&
          !isCancelled()
        ) {
          await this.applyTestResults(
            workspaceUri,
            run,
            [item],
            consumer,
            affectedByLoss,
            excluded,
            outcome.startedAt,
          );
        }
      }

      if (!isCancelled()) {
        const selected = new Set(testsToRun);
        for (const item of affectedByLoss) {
          if (
            !consumer.isTerminal(item) &&
            !excluded.has(item) &&
            (selected.has(item) || consumer.wasStarted(item))
          ) {
            consumer.markTerminal(item);
            run.errored(
              item,
              new vscode.TestMessage(
                "Test execution or output was incomplete; the result could not be determined.",
              ),
            );
          }
        }
      }

      if (!isCancelled()) {
        for (const item of failedExitLeaves) {
          if (
            consumer.isTerminal(item) ||
            excluded.has(item) ||
            this.hasReportedDescendant(item, consumer)
          ) {
            continue;
          }
          consumer.markTerminal(item);
          run.errored(
            item,
            new vscode.TestMessage(
              "The build exited with a non-zero status before reporting a result for this test. See the output for the cause.",
            ),
          );
        }
      }

      // After all tests complete, fetch and add coverage if requested. The
      // report on disk is the last successful run's when this one failed.
      if (options.withCoverage && options.coverageService && !isCancelled()) {
        if (allCommandsSucceeded) {
          const reported = await this.runCoverageReports(
            prepared.map(({ command }) => command),
            tokens,
            run,
          );
          if (reported && !isCancelled()) {
            await options.coverageService.addCoverageToRun(run, workspaceUri);
          }
        } else {
          const note =
            "[COVERAGE] Skipped: the build failed or was incomplete, so the coverage report on disk would not belong to this run.";
          this.logger.appendLine(note);
          run.appendOutput(`${note}\r\n`);
        }
      }
    } catch (error) {
      this.logger.appendLine(`Test execution error: ${error}`);
      run.appendOutput(`Test execution error: ${error}\r\n`);
    } finally {
      try {
        consumer?.clear();
      } finally {
        try {
          for (const subscription of cancellationSubscriptions)
            subscription.dispose();
        } finally {
          run.end();
        }
      }
    }
  }

  /** Explains when a single runtime iteration is widened to its owning feature. */
  private reportWidenedSelections(
    run: vscode.TestRun,
    widened: readonly WidenedSelection<vscode.TestItem>[],
  ): void {
    for (const { item, widenedTo } of widened) {
      const line = `[Testing] ${itemName(item)}: A single test iteration cannot be run on its own; running whole test "${itemName(widenedTo)}" instead.`;
      this.logger.appendLine(line);
      run.appendOutput(`${line}\r\n`);
    }
  }

  /** Marks and names each item the plan could not run exactly; the rest still runs. */
  private reportRefusedSelections(
    run: vscode.TestRun,
    refused: readonly RefusedSelection<vscode.TestItem>[],
  ): void {
    if (refused.length === 0) return;
    for (const { item, reason } of refused) {
      const message = `Not run: ${REFUSAL_MESSAGES[reason]}`;
      this.markErrored(run, item, message);
      const line = `[Testing] ${itemName(item)}: ${message}`;
      this.logger.appendLine(line);
      run.appendOutput(`${line}\r\n`);
    }
    this.reportPlanningFailure(
      run,
      `${refused.length} selected test item(s) cannot be run exactly and were not run. See the test output for each item and reason.`,
    );
  }

  private markErrored(
    run: vscode.TestRun,
    item: vscode.TestItem,
    message: string,
  ): void {
    try {
      run.errored(item, new vscode.TestMessage(message));
    } catch (error) {
      this.logger.appendLine(
        `[Testing] Could not mark ${item.id} errored: ${error}`,
      );
    }
  }

  private reportPlanningFailure(run: vscode.TestRun, message: string): void {
    this.logger.appendLine(`[Testing] ${message}`);
    run.appendOutput(`${message}\r\n`);
    // This non-modal notification must not keep the TestRun open until dismissal.
    void vscode.window
      .showWarningMessage(message)
      .then(undefined, (error: unknown) => {
        this.logger.appendLine(
          `Could not show test selection warning: ${error}`,
        );
      });
  }

  private isStructuralLeaf(item: vscode.TestItem): boolean {
    if (this.describeItem(item).kind === "unrepresentable") {
      return false;
    }
    let hasStructuralChild = false;
    item.children.forEach((child) => {
      if (this.describeItem(child).kind !== "unrepresentable") {
        hasStructuralChild = true;
      }
    });
    return !hasStructuralChild;
  }

  private hasReportedDescendant(
    item: vscode.TestItem,
    consumer: TestEventConsumer,
  ): boolean {
    for (const descendant of this.collectAllTestItems([item])) {
      if (
        descendant !== item &&
        (consumer.isTerminal(descendant) || consumer.wasStarted(descendant))
      ) {
        return true;
      }
    }
    return false;
  }

  /**
   * Collect all test items recursively from a list of items.
   * Includes cycle detection to prevent stack overflow from circular references.
   */
  private collectAllTestItems(
    items: readonly vscode.TestItem[],
  ): vscode.TestItem[] {
    const result: vscode.TestItem[] = [];
    const visited = new Set<vscode.TestItem>();

    const collect = (item: vscode.TestItem) => {
      if (visited.has(item)) {
        // Protect against potential cycles in the test item graph
        return;
      }
      visited.add(item);
      result.push(item);
      item.children.forEach((child) => collect(child));
    };
    items.forEach(collect);
    return result;
  }

  /**
   * Fetch test results from LSP (Surefire XML parsing) and apply to TestRun.
   */
  private async applyTestResults(
    workspaceUri: string,
    run: vscode.TestRun,
    testsToRun: readonly vscode.TestItem[],
    consumer: TestEventConsumer,
    affectedByLoss: ReadonlySet<vscode.TestItem>,
    excluded: ReadonlySet<vscode.TestItem>,
    runStartedAt: number,
  ): Promise<void> {
    try {
      // Only reports this command wrote count; an older matching report must not decide an outcome.
      const results = await this.testService.getTestResults(
        workspaceUri,
        runStartedAt,
      );
      if (results.results.length === 0) {
        this.logger.appendLine(
          "[LSP] No test results found in Surefire reports",
        );
        return;
      }

      this.logger.appendLine(
        `[LSP] Retrieved ${results.results.length} test results from Surefire XML`,
      );

      // Collect all test items (including children) for matching
      const allTestItems = this.collectAllTestItems(testsToRun);

      // Build a map with multiple lookup keys for robust matching
      const resultMap = new Map<string, TestResultItem>();
      for (const result of results.results) {
        // Add exact testId
        if (resultMap.has(result.testId)) {
          this.logger.appendLine(
            `[WARN] Collision detected for testId "${result.testId}". Later result will overwrite earlier one.`,
          );
        }
        resultMap.set(result.testId, result);

        // Add className.name combination
        if (result.className) {
          const classNameKey = `${result.className}.${result.name}`;
          if (resultMap.has(classNameKey)) {
            this.logger.appendLine(
              `[WARN] Collision detected for className.name "${classNameKey}". Later result will overwrite earlier one.`,
            );
          }
          resultMap.set(classNameKey, result);
        }

        // Add normalized testId (spaces replaced with underscores)
        const normalized = normalizeTestId(result.testId);
        if (resultMap.has(normalized)) {
          this.logger.appendLine(
            `[WARN] Collision detected for normalized ID "${normalized}". Later result will overwrite earlier one.`,
          );
        }
        resultMap.set(normalized, result);

        // Add just the test name for loose matching
        if (resultMap.has(result.name)) {
          this.logger.appendLine(
            `[WARN] Collision detected for test name "${result.name}". Later result will overwrite earlier one. Consider using more specific matching keys.`,
          );
        }
        resultMap.set(result.name, result);
      }

      // Apply results to test items using smart matching
      for (const item of allTestItems) {
        // Try multiple matching strategies
        let result = resultMap.get(item.id);

        // If not found, try normalized ID
        if (!result) {
          result = resultMap.get(normalizeTestId(item.id));
        }

        // If not found, try matching by label/name
        if (!result) {
          result = resultMap.get(item.label);
        }

        // If not found, try extracting just the method name from ID
        if (!result && item.id.includes(".")) {
          const methodName = item.id.substring(item.id.lastIndexOf(".") + 1);
          result = resultMap.get(methodName);
        }

        if (
          result &&
          !excluded.has(item) &&
          !affectedByLoss.has(item) &&
          !consumer.isTerminal(item)
        ) {
          this.applyResultToItem(run, item, result);
          consumer.markTerminal(item);
        }
      }
    } catch (error) {
      this.logger.appendLine(`[LSP] Error fetching test results: ${error}`);
    }
  }

  /**
   * Apply a single test result to a test item.
   */
  private applyResultToItem(
    run: vscode.TestRun,
    item: vscode.TestItem,
    result: TestResultItem,
  ): void {
    // Append output if available (CRLF required for VS Code Test Results panel)
    if (result.output) {
      const formattedOutput = result.output.replace(/\r?\n/g, "\r\n");
      run.appendOutput(`--- Output for ${result.name} ---\r\n`);
      run.appendOutput(formattedOutput + "\r\n", undefined, item);
    }

    // Report status
    switch (result.status) {
      case "SUCCESS":
        run.passed(item, result.durationMs);
        break;
      case "FAILURE":
        {
          const message = new vscode.TestMessage(
            result.failureMessage || "Test failed",
          );
          if (result.stackTrace) {
            message.message = `${result.failureMessage || "Test failed"}\n\n${result.stackTrace}`;
          }
          run.failed(item, message, result.durationMs);
        }
        break;
      case "SKIPPED":
        run.skipped(item);
        break;
      case "ERROR":
        {
          const errorMessage = new vscode.TestMessage(
            result.failureMessage || "Test error",
          );
          if (result.stackTrace) {
            errorMessage.message = `${result.failureMessage || "Test error"}\n\n${result.stackTrace}`;
          }
          run.errored(item, errorMessage, result.durationMs);
        }
        break;
    }
  }

  /**
   * Recursively apply results to children of a test item.
   */
  private applyResultsToChildren(
    run: vscode.TestRun,
    item: vscode.TestItem,
    resultMap: Map<string, TestResultItem>,
  ): void {
    item.children.forEach((child) => {
      const result = resultMap.get(child.id);
      if (result) {
        this.applyResultToItem(run, child, result);
      } else {
        // Recurse into children
        this.applyResultsToChildren(run, child, resultMap);
      }
    });
  }

  async debugTests(
    _request: vscode.TestRunRequest,
    _token: vscode.CancellationToken,
  ): Promise<void> {
    // TODO: Implement debug using specific LSP command or debug adapter
    this.logger.appendLine("Debug not implemented in LSP service yet.");
    vscode.window.showWarningMessage(
      "Debug support is not yet implemented in the Language Server.",
    );
  }

  private getProjectJavaHome(): string | undefined {
    const config = vscode.workspace.getConfiguration("groovy");
    return config.get<string>("project.javaHome");
  }

  private isValidJavaHome(javaHome: string): boolean {
    try {
      // Must be absolute path
      if (!path.isAbsolute(javaHome)) {
        this.logger.appendLine(
          `[Security] Invalid JAVA_HOME: path must be absolute (${javaHome})`,
        );
        return false;
      }

      // Normalize and resolve symlinks in JAVA_HOME
      const normalizedJavaHome = path.normalize(javaHome);
      const realJavaHome = fs.realpathSync(normalizedJavaHome);
      const javaHomeStat = fs.statSync(realJavaHome);
      if (!javaHomeStat.isDirectory()) {
        this.logger.appendLine(
          `[Security] Invalid JAVA_HOME: not a directory (${realJavaHome})`,
        );
        return false;
      }

      // Must exist and contain bin/java (or bin/java.exe on Windows)
      const javaExecutable = process.platform === "win32" ? "java.exe" : "java";
      const javaPath = path.join(realJavaHome, "bin", javaExecutable);

      // Resolve symlinks for the java executable
      const realJavaPath = fs.realpathSync(javaPath);

      // Ensure the resolved java executable is within the resolved JAVA_HOME directory
      const relativeToHome = path.relative(realJavaHome, realJavaPath);
      if (relativeToHome.startsWith("..") || path.isAbsolute(relativeToHome)) {
        this.logger.appendLine(
          `[Security] Invalid JAVA_HOME: java executable resolves outside JAVA_HOME (${realJavaPath})`,
        );
        return false;
      }

      const javaPathStat = fs.statSync(realJavaPath);
      if (!javaPathStat.isFile()) {
        this.logger.appendLine(
          `[Security] Invalid JAVA_HOME: java executable is not a file (${realJavaPath})`,
        );
        return false;
      }

      return true;
    } catch (err) {
      this.logger.appendLine(
        `[Security] Invalid JAVA_HOME: error while validating (${javaHome}): ${
          err instanceof Error ? err.message : String(err)
        }`,
      );
      return false;
    }
  }

  /** The process environment for a build command, with the configured project JDK applied. */
  private resolveEnvironment(
    env: Record<string, string> | undefined,
  ): NodeJS.ProcessEnv {
    // Get project build JDK from settings
    const projectJavaHome = this.getProjectJavaHome();

    // Build environment with explicit JAVA_HOME if configured
    let resolvedEnv = { ...process.env, ...env };
    if (projectJavaHome) {
      // Validate JAVA_HOME for security
      if (this.isValidJavaHome(projectJavaHome)) {
        resolvedEnv = withJavaHome(resolvedEnv, projectJavaHome);
        this.logger.appendLine(`[Test] Using project JDK: ${projectJavaHome}`);
      } else {
        this.logger.appendLine(
          `[Test] Ignoring invalid JAVA_HOME configuration: ${projectJavaHome}`,
        );
      }
    }
    return resolvedEnv;
  }

  /**
   * Runs the coverage report as its own step after the tests succeeded, once per
   * distinct build command. Returns true when coverage data can be read. A
   * missing JaCoCo plugin yields one clear message; any other failure is
   * reported as a failure of this step only. Test results are never affected.
   */
  private async runCoverageReports(
    testCommands: readonly TestCommand[],
    tokens: readonly vscode.CancellationToken[],
    run: vscode.TestRun,
  ): Promise<boolean> {
    const seen = new Set<string>();
    let ok = true;
    let reportedUnavailable = false;
    const isCancelled = () =>
      tokens.some((token) => token.isCancellationRequested);
    for (const testCommand of testCommands) {
      if (isCancelled()) return false;
      const command = coverageReportCommand(testCommand);
      if (!command) continue;
      const key = `${command.executable}\0${command.cwd}`;
      if (seen.has(key)) continue;
      seen.add(key);
      const outcome = await this.executeReportCommand(command, tokens);
      if (outcome.exitCode === 0) continue;
      // A cancelled run kills the report process; that is not a report failure.
      if (isCancelled()) return false;
      ok = false;
      if (isJacocoPluginMissing(command.executable, outcome.output)) {
        if (!reportedUnavailable) {
          reportedUnavailable = true;
          this.logger.appendLine(COVERAGE_REPORT_UNAVAILABLE);
          run.appendOutput(`${COVERAGE_REPORT_UNAVAILABLE}\r\n`);
        }
      } else {
        const note = `[COVERAGE] Coverage report step failed (${outcome.failure ?? `exit code ${outcome.exitCode}`}). Test results are unaffected.`;
        this.logger.appendLine(note);
        run.appendOutput(`${note}\r\n`);
        if (outcome.output) {
          run.appendOutput(`${outcome.output.replace(/\r?\n/gu, "\r\n")}\r\n`);
        }
      }
    }
    return ok;
  }

  /** Runs one report command, keeping only the tail of its output. */
  private async executeReportCommand(
    command: TestCommand,
    tokens: readonly vscode.CancellationToken[],
  ): Promise<{ exitCode: number | null; output: string; failure?: string }> {
    let invocation: ProcessInvocation;
    try {
      invocation = this.prepareInvocation(command);
    } catch (error) {
      if (!(error instanceof UnrunnableCommandError)) throw error;
      return { exitCode: null, output: "", failure: error.message };
    }
    this.logger.appendLine(
      `[LSP] Executing: ${command.executable} ${command.args.join(" ")} (in ${command.cwd})`,
    );
    return new Promise((resolve) => {
      const proc = cp.spawn(invocation.executable, invocation.args, {
        cwd: command.cwd,
        env: this.resolveEnvironment(command.env),
        shell: invocation.shell,
      });
      const subscriptions = tokens.map((token) =>
        token.onCancellationRequested(() => killProcessTree(proc)),
      );
      let output = "";
      const keepTail = (chunk: Buffer | string) => {
        output = (output + chunk.toString()).slice(-REPORT_OUTPUT_LIMIT);
      };
      proc.stdout.on("data", keepTail);
      proc.stderr.on("data", keepTail);
      let failure: string | undefined;
      let settled = false;
      const settle = (code: number | null) => {
        if (settled) return;
        settled = true;
        subscriptions.forEach((subscription) => subscription.dispose());
        resolve({ exitCode: failure ? code || 1 : code, output, failure });
      };
      proc.on("error", (error: Error) => {
        failure = `could not start: ${error.message}`;
        settle(null);
      });
      proc.on("close", settle);
    });
  }

  private prepareInvocation(cmd: TestCommand): ProcessInvocation {
    const { executable, args } = cmd;
    const tool = buildToolOf(executable);
    const isGradle = tool === "gradle";
    const isMaven = tool === "maven";
    let finalArgs = [...args];

    // Inject Gradle Init Script if it's Gradle
    if (isGradle) {
      // Find where to insert --init-script. Usually at start or before 'test' task.
      // LSP likely returns ['test', '--tests', ...]
      // We prepend init script args
      finalArgs = [
        "--init-script",
        this.initScriptPath,
        ...finalArgs,
        "--console=plain", // Ensure parsing works
      ];
    } else if (isMaven) {
      // Ensure quiet/plain output for parsing?
      // Maven output is harder to force to "plain" without affecting build.
      // We'll rely on the default text output.
      // Maybe add '-q' if not present?
      if (!finalArgs.includes("-q") && !finalArgs.includes("--quiet")) {
        finalArgs.push("-q");
      }
    }

    try {
      return buildProcessInvocation(executable, finalArgs);
    } catch (error) {
      throw new UnrunnableCommandError(
        `This test cannot be run through the Windows command shell, which ` +
          `${executable} needs. ${error instanceof Error ? error.message : String(error)}. If that is ` +
          `the test name, rename the test or run its enclosing class; if it ` +
          `is a path, move the project to a path without those characters.`,
      );
    }
  }

  private async executeCommand(
    cmd: TestCommand,
    invocation: ProcessInvocation,
    consumer: TestEventConsumer,
    tokens: readonly vscode.CancellationToken[],
    appendRunOutput: (line: string) => void,
  ): Promise<{
    spawned: boolean;
    incomplete: boolean;
    failedExit: boolean;
    startedAt: number;
  }> {
    const startedAt = Date.now();
    const { executable, args, cwd, env } = cmd;
    const execLine = `[LSP] Executing: ${executable} ${args.join(" ")} (in ${cwd})`;
    this.logger.appendLine(execLine);
    appendRunOutput(execLine);

    const resolvedEnv = this.resolveEnvironment(env);

    // Detect Build Tool by executable name
    const tool = buildToolOf(executable);
    const isMaven = tool === "maven";

    return new Promise((resolve) => {
      const proc = cp.spawn(invocation.executable, invocation.args, {
        cwd,
        env: resolvedEnv,
        shell: invocation.shell,
      });

      // Cancellation
      const cancelSubscriptions = tokens.map((t) =>
        t.onCancellationRequested(() => {
          killProcessTree(proc);
          this.logger.appendLine("Test run cancelled.");
          appendRunOutput("Test run cancelled.");
        }),
      );
      const cancelDis = {
        dispose: () => cancelSubscriptions.forEach((d) => d.dispose()),
      };

      let incomplete = false;
      let spawned = proc.pid !== undefined;
      proc.on("spawn", () => {
        spawned = true;
      });
      let foundHttpBlocker = false;
      const onBlocker = () => {
        foundHttpBlocker = true;
      };
      const stdoutMatcher = createHttpBlockerMatcher(onBlocker);
      const stderrMatcher = createHttpBlockerMatcher(onBlocker);
      if (isMaven) {
        proc.stdout.on("data", stdoutMatcher);
        proc.stderr.on("data", stderrMatcher);
      }
      let stdoutFinished = false;
      const stdoutLines = createBoundedLines(({ text, truncated }) => {
        if (truncated) {
          incomplete = true;
          const line = `${text} [test output line truncated]`;
          this.logger.appendLine(line);
          appendRunOutput(line);
        } else if (!consumer.processLine(text)) {
          appendRunOutput(text);
        }
      });
      const failStdout = (message: string) => {
        if (!stdoutFinished) {
          stdoutFinished = true;
          incomplete = true;
          this.logger.appendLine(message);
          appendRunOutput(message);
        }
      };
      proc.stdout.on("data", (chunk: Buffer | string) => {
        if (stdoutFinished) return;
        if (Buffer.isBuffer(chunk)) stdoutLines.write(chunk);
        else
          failStdout("Reading test stdout failed: Expected a raw byte stream");
      });
      proc.stdout.once("end", () => {
        if (!stdoutFinished) {
          stdoutFinished = true;
          stdoutLines.end();
        }
      });
      proc.stdout.on("error", (error: Error) =>
        failStdout(`Reading test stdout failed: ${error.message}`),
      );
      proc.stdout.once("close", () =>
        failStdout("Reading test stdout failed: stream closed before end"),
      );
      pipeBoundedLines(
        proc.stderr,
        ({ text, truncated }) => {
          const formatted = `${text}${truncated ? " [test output line truncated]" : ""}`;
          this.logger.appendLine(`[STDERR] ${formatted}`);
          appendRunOutput(formatted);
        },
        (error) => {
          const message = `Reading test stderr failed: ${error.message}`;
          this.logger.appendLine(message);
          appendRunOutput(message);
        },
      );

      let processClosed = false;
      proc.on("close", (code) => {
        if (processClosed) return;
        processClosed = true;
        cancelDis.dispose();

        // Maven Error Handling
        if (isMaven && code !== 0 && foundHttpBlocker) {
          vscode.window
            .showErrorMessage(
              "Maven Blocked HTTP Repository",
              {
                modal: true,
                detail: "Maven 3.8.1+ blocks insecure HTTP repositories.",
              },
              "Open pom.xml",
            )
            .then((s) => {
              if (s === "Open pom.xml") {
                const pom = path.join(cwd, "pom.xml");
                if (fs.existsSync(pom))
                  vscode.workspace
                    .openTextDocument(pom)
                    .then((doc) => vscode.window.showTextDocument(doc));
              }
            });
        }

        // Fallback status for Maven (since we don't have rich events like Gradle init script)
        if (isMaven) {
          // If code != 0, we assume things failed.
          // Consumer.markFailed() might be too broad if we do it for all items.
          // But without granular parsing, it's all we have.
          // For now, let the user check output.
          // TODO: Implement Surefire report parsing or finer Maven output parsing.
        }

        if (code !== 0) {
          const message = `Test execution process exited with code ${code}`;
          this.logger.appendLine(message);
          appendRunOutput(message);
        }
        resolve({
          spawned,
          incomplete: incomplete || (isMaven && code !== 0),
          failedExit: code !== 0,
          startedAt,
        });
      });

      proc.on("error", (err) => {
        if (processClosed) return;
        const message = `Process error: ${err}`;
        this.logger.appendLine(message);
        appendRunOutput(message);
        // Node emits close after a spawn error; wait for stream cleanup.
        incomplete = true;
      });
    });
  }
}
