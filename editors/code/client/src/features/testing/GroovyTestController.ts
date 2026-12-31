// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as vscode from "vscode";
import { ITestExecutionService } from "./ITestExecutionService";
import { TestService, TestSuite, Test } from "./TestService";
import { CoverageService } from "./CoverageService";
import type { TestItemRegistry } from "./TestItemRegistry";
import type { BackgroundState } from "../../server/serverStatus";
import { normalizeUriForComparison, toProtocolUri } from "../../server/uri";

/**
 * Tag for runnable test items - enables native Test Explorer play buttons.
 */
export const runnableTag = new vscode.TestTag("runnable");

/**
 * Codicon labels for test items in Test Explorer.
 */
function getCodiconLabel(kind: "suite" | "test"): string {
  return kind === "suite" ? "$(symbol-class)" : "$(symbol-method)";
}

interface TestCommandArgs {
  suite: string;
  test: string;
  uri?: string;
}

function decodeTestCommandArgs(
  input: unknown,
): { args: TestCommandArgs } | { error: string } {
  if (typeof input !== "object" || input === null || Array.isArray(input)) {
    return { error: "A test command requires a suite and test target" };
  }
  if (
    !("suite" in input) ||
    typeof input.suite !== "string" ||
    input.suite.trim() === ""
  ) {
    return { error: "Test suite name must be a non-empty string" };
  }
  if (
    !("test" in input) ||
    typeof input.test !== "string" ||
    input.test.trim() === ""
  ) {
    return { error: "Test name must be a non-empty string" };
  }

  let uri: string | undefined;
  if ("uri" in input && input.uri !== undefined) {
    if (typeof input.uri !== "string" || input.uri.trim() === "") {
      return { error: "Test URI must be a non-empty URI string" };
    }
    try {
      uri = vscode.Uri.parse(input.uri, true).toString();
    } catch {
      return { error: "Test URI must be a valid URI string" };
    }
  }
  return { args: { suite: input.suite, test: input.test, uri } };
}

export class GroovyTestController {
  private readonly ctrl: vscode.TestController;
  private readonly subscriptions: vscode.Disposable[] = [];
  private disposed = false;
  private discoveryVersion = 0;
  private connectionVersion = 0;
  private automaticDiscoveryState: BackgroundState = "ready";

  constructor(
    context: vscode.ExtensionContext,
    // TODO(#715): Using interface for hacky Maven support
    private readonly executionService: ITestExecutionService,
    private readonly itemRegistry: TestItemRegistry,
    private readonly testService?: TestService,
    private readonly coverageService?: CoverageService,
    initialBackgroundState: BackgroundState = "ready",
  ) {
    this.ctrl = vscode.tests.createTestController(
      "groovy-test-controller",
      "Groovy Tests",
    );
    context.subscriptions.push(this.ctrl);
    this.setAutomaticDiscoveryState(initialBackgroundState);

    this.setupRunProfiles();
    this.setupResolveHandler();
    this.setupFileWatchers();
    this.setupDocumentHandlers();
    this.processVisibleEditors();
    this.registerCommands(context);

    // Cleanup subscriptions on dispose
    context.subscriptions.push({ dispose: () => this.dispose() });
  }

  /**
   * Dispose of subscriptions and watchers.
   */
  dispose(): void {
    this.disposed = true;
    this.discoveryVersion++;
    this.clearQueuedRefresh();
    this.subscriptions.forEach((s) => s.dispose());
    this.subscriptions.length = 0;
  }

  /**
   * Setup file system watchers for test files.
   * Triggers LSP discovery when test files are created/changed/deleted.
   */
  private setupFileWatchers(): void {
    const watcher = vscode.workspace.createFileSystemWatcher(
      "**/*{Spec,Test}.groovy",
    );
    this.subscriptions.push(watcher);

    this.subscriptions.push(
      watcher.onDidCreate(() => this.refreshTests()),
      watcher.onDidChange(() => this.refreshTests()),
      watcher.onDidDelete(() => this.refreshTests()),
    );
  }

  /**
   * Setup document event handlers for live test discovery.
   */
  private setupDocumentHandlers(): void {
    this.subscriptions.push(
      vscode.workspace.onDidOpenTextDocument((doc) => {
        if (this.isTestFile(doc.uri)) {
          this.refreshTests();
        }
      }),
      vscode.workspace.onDidSaveTextDocument((doc) => {
        if (this.isTestFile(doc.uri)) {
          this.refreshTests();
        }
      }),
    );
  }

  /**
   * Schedule discovery for any visible test editors.
   */
  private processVisibleEditors(): void {
    vscode.window.visibleTextEditors.forEach((editor) => {
      if (this.isTestFile(editor.document.uri)) {
        this.refreshTests();
      }
    });
  }

  /**
   * Check if a URI is a test file based on naming convention.
   */
  private isTestFile(uri: vscode.Uri): boolean {
    const path = uri.fsPath;
    return path.endsWith("Spec.groovy") || path.endsWith("Test.groovy");
  }

  setAutomaticDiscoveryState(state: BackgroundState): void {
    if (this.disposed || state === this.automaticDiscoveryState) return;
    this.automaticDiscoveryState = state;
    if (state === "disconnected") this.connectionVersion++;
    this.showDiscoveryState(state);
    if (state === "ready") {
      this.refreshTests();
    } else {
      this.clearQueuedRefresh();
    }
  }

  /**
   * Selects the welcome text that package.json contributes to the Testing view.
   * VS Code hides a controller that has no tests, so its label cannot say this.
   */
  private showDiscoveryState(state: BackgroundState): void {
    vscode.commands
      .executeCommand("setContext", "groovy.testDiscovery", state)
      .then(undefined, () => {
        // Only the explanatory text is lost; discovery does not depend on it.
      });
  }

  /**
   * Refresh tests with debouncing to avoid excessive LSP calls.
   */
  private refreshTimeout: ReturnType<typeof setTimeout> | undefined;
  /** Re-runs (debounced) discovery, e.g. once the language server is up. */
  refreshTests(): void {
    if (this.disposed || this.automaticDiscoveryState !== "ready") {
      return;
    }
    // A refresh after a restart supersedes any previous client's result.
    this.discoveryVersion++;
    this.clearQueuedRefresh();
    if (!this.testService?.isReady()) {
      return;
    }
    this.refreshTimeout = setTimeout(() => {
      this.refreshTimeout = undefined;
      void this.discoverTests(true);
    }, 300);
  }

  private clearQueuedRefresh(): void {
    if (this.refreshTimeout !== undefined) {
      clearTimeout(this.refreshTimeout);
      this.refreshTimeout = undefined;
    }
  }

  private registerCommands(context: vscode.ExtensionContext) {
    context.subscriptions.push(
      vscode.commands.registerCommand("groovy.test.run", (args) =>
        this.runTestCommand(args, false),
      ),
      vscode.commands.registerCommand("groovy.test.debug", (args) =>
        this.runTestCommand(args, true),
      ),
      vscode.commands.registerCommand("groovy.test.runWithCoverage", (args) =>
        this.runTestCommand(args, false, true),
      ),
      vscode.commands.registerCommand("groovy.test.runAll", () =>
        this.runAllTests(),
      ),
      vscode.commands.registerCommand("groovy.test.runCurrentFile", () =>
        this.runCurrentFileTests(),
      ),
    );
  }

  private async runAllTests(): Promise<void> {
    if (!this.canRunTests()) {
      return;
    }
    if (!(await this.discoverForRun())) {
      return;
    }
    const items: vscode.TestItem[] = [];
    this.ctrl.items.forEach((item) => items.push(item));
    if (items.length === 0) {
      vscode.window.showInformationMessage("No tests found in workspace");
      return;
    }
    const request = new vscode.TestRunRequest(items);
    const tokenSource = new vscode.CancellationTokenSource();
    try {
      await this.executionService.runTests(
        request,
        tokenSource.token,
        this.ctrl,
      );
    } finally {
      tokenSource.dispose();
    }
  }

  private async runCurrentFileTests(): Promise<void> {
    const editor = vscode.window.activeTextEditor;
    if (!editor || !this.isTestFile(editor.document.uri)) {
      vscode.window.showWarningMessage("No test file is currently open");
      return;
    }
    if (!this.canRunTests()) {
      return;
    }

    // Ensure tests are discovered for this file
    if (!(await this.discoverForRun())) {
      return;
    }

    const fileUri = normalizeUriForComparison(editor.document.uri.toString());
    const items: vscode.TestItem[] = [];
    this.ctrl.items.forEach((item) => {
      // Check if the item's URI matches the current file
      // Note: item.uri might be undefined for some items, handle safely
      if (
        item.uri &&
        normalizeUriForComparison(item.uri.toString()) === fileUri
      ) {
        items.push(item);
      }
    });

    if (items.length === 0) {
      vscode.window.showWarningMessage("No tests found in current file");
      return;
    }

    const request = new vscode.TestRunRequest(items);
    const tokenSource = new vscode.CancellationTokenSource();
    try {
      await this.executionService.runTests(
        request,
        tokenSource.token,
        this.ctrl,
      );
    } finally {
      tokenSource.dispose();
    }
  }

  private setupRunProfiles() {
    this.ctrl.createRunProfile(
      "Run",
      vscode.TestRunProfileKind.Run,
      (request, token) =>
        this.executionService.runTests(request, token, this.ctrl),
      true,
    );

    if (this.executionService.debugTests) {
      this.ctrl.createRunProfile(
        "Debug",
        vscode.TestRunProfileKind.Debug,
        (request, token) => this.executionService.debugTests!(request, token),
        false,
      );
    }

    // Coverage profile requires CoverageService and execution service support
    if (this.coverageService && this.executionService.runTestsWithCoverage) {
      this.ctrl.createRunProfile(
        "Run with Coverage",
        vscode.TestRunProfileKind.Coverage,
        (request, token) =>
          this.executionService.runTestsWithCoverage!(
            request,
            token,
            this.ctrl,
            this.coverageService!,
          ),
        false,
      );
    }
  }

  private setupResolveHandler() {
    // VS Code may resolve the initial root automatically when the view opens.
    this.ctrl.resolveHandler = async (item) => {
      if (!this.testService) {
        return; // No LSP client, skip discovery
      }

      if (item === undefined) {
        // Root-level resolution can be automatic; the refresh handler and
        // explicit run commands remain available while startup is pending.
        await this.discoverTests(true);
      }
      // Individual items don't need resolution - children were added during discovery
    };

    // Also add a refresh handler
    this.ctrl.refreshHandler = async (_token) => {
      if (this.testService) {
        await this.discoverTests();
      }
    };
  }

  /**
   * Discover tests from the LSP and populate the TestItem tree.
   */
  private async discoverTests(automatic = false): Promise<boolean> {
    return (await this.discoverOnce(automatic)) === "ok";
  }

  /**
   * Discovery for a command that needs the tree. A refresh that arrives while
   * the request is in flight supersedes it; that is not a failure, so look
   * again (a bounded number of times) instead of silently running nothing.
   */
  private async discoverForRun(): Promise<boolean> {
    const MAX_ATTEMPTS = 3;
    for (let attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
      const outcome = await this.discoverOnce();
      if (outcome !== "superseded") {
        return outcome === "ok";
      }
    }
    vscode.window.showWarningMessage(
      "Test discovery was interrupted by repeated refreshes. Try running the tests again.",
    );
    return false;
  }

  private async discoverOnce(
    automatic = false,
  ): Promise<"ok" | "superseded" | "failed"> {
    if (
      this.disposed ||
      !this.testService?.isReady() ||
      (automatic && this.automaticDiscoveryState !== "ready")
    ) {
      return "failed";
    }

    const workspaceFolder = vscode.workspace.workspaceFolders?.[0];
    if (!workspaceFolder) {
      return "failed";
    }

    // Immediate discovery supersedes a queued refresh, which would invalidate it.
    this.clearQueuedRefresh();
    const discoveryVersion = ++this.discoveryVersion;
    const connectionVersion = this.connectionVersion;
    try {
      const suites = await this.testService.discoverTestsInWorkspace(
        toProtocolUri(workspaceFolder.uri.toString()),
      );
      if (
        this.disposed ||
        !this.testService.isReady() ||
        connectionVersion !== this.connectionVersion ||
        (automatic && this.automaticDiscoveryState !== "ready")
      ) {
        return "failed";
      }
      if (discoveryVersion !== this.discoveryVersion) {
        return "superseded";
      }

      // Clear existing items
      this.ctrl.items.replace([]);

      // Map suites to TestItems
      for (const suite of suites) {
        const suiteItem = this.createSuiteItem(suite);
        this.ctrl.items.add(suiteItem);
      }
      return "ok";
    } catch (error) {
      console.error("Failed to discover tests:", error);
      return "failed";
    }
  }

  /**
   * Create a TestItem for a test suite (Spock Specification class).
   */
  private createSuiteItem(suite: TestSuite): vscode.TestItem {
    const uri = vscode.Uri.parse(suite.uri);
    const label = `${getCodiconLabel("suite")} ${this.getClassName(suite.suite)}`;
    const suiteItem = this.ctrl.createTestItem(
      suite.suite, // id = fully qualified class name
      label,
      uri,
    );

    // Enable native play buttons and lazy loading
    suiteItem.tags = [runnableTag];
    suiteItem.canResolveChildren = true;

    // Add child test items
    const features: vscode.TestItem[] = [];
    for (const test of suite.tests) {
      const testItem = this.createTestItem(test, suite.suite, uri);
      suiteItem.children.add(testItem);
      features.push(testItem);
    }
    // Inherited features are not reported by discovery, so the list is not a complete snapshot.
    this.itemRegistry.registerSuite(
      suiteItem,
      suite.suite,
      suite.inheritsTests ? undefined : features,
    );

    // Set suite range using the actual class line from the LSP
    // suite.line is 1-indexed, VS Code positions are 0-indexed
    const classLine = suite.line >= 1 ? suite.line - 1 : 0;
    const APPROXIMATE_LINE_LENGTH = 100;
    suiteItem.range = new vscode.Range(
      new vscode.Position(classLine, 0),
      new vscode.Position(classLine, APPROXIMATE_LINE_LENGTH),
    );

    return suiteItem;
  }

  /**
   * Create a TestItem for an individual test method.
   */
  private createTestItem(
    test: Test,
    parentId: string,
    uri: vscode.Uri,
  ): vscode.TestItem {
    const testId = `${parentId}.${test.test}`;
    const label = `${getCodiconLabel("test")} ${test.test}`;
    const testItem = this.ctrl.createTestItem(testId, label, uri);

    // Enable native play buttons
    testItem.tags = [runnableTag];
    testItem.canResolveChildren = false; // Test methods are leaves

    // Set the line range for CodeLens and navigation
    const line = test.line >= 1 ? test.line - 1 : 0;
    testItem.range = new vscode.Range(
      new vscode.Position(line, 0), // 0-indexed
      new vscode.Position(line, 100), // approximate end
    );

    // Preserve source order with sortText
    testItem.sortText = String(test.line).padStart(6, "0");

    this.itemRegistry.registerFeature(testItem, test.test);

    return testItem;
  }

  /**
   * Extract simple class name from fully qualified name.
   */
  private getClassName(fqn: string): string {
    const parts = fqn.split(".");
    return parts[parts.length - 1];
  }

  /**
   * Check if a URI is within the current workspace.
   */
  private isInWorkspace(uriString: string): boolean {
    const uri = vscode.Uri.parse(uriString);
    return vscode.workspace.getWorkspaceFolder(uri) !== undefined;
  }

  private canRunTests(): boolean {
    if (this.disposed) {
      return false;
    }
    if (this.testService && !this.testService.isReady()) {
      vscode.window.showErrorMessage("Groovy Language Server is not running");
      return false;
    }
    return true;
  }

  // Unified command handler
  private async runTestCommand(
    input: unknown,
    debug: boolean,
    withCoverage: boolean = false,
  ) {
    if (debug && !this.executionService.debugTests) {
      vscode.window.showWarningMessage(
        "Test debugging is unavailable for this test runner.",
      );
      return;
    }
    if (input === undefined) {
      const action = withCoverage
        ? "Run with Coverage"
        : debug
          ? "Debug"
          : "Run";
      const codeLens = withCoverage ? "Coverage" : action;
      vscode.window.showInformationMessage(
        `Select a test or suite in Test Explorer and choose ${action}, or use its ${codeLens} CodeLens.`,
      );
      return;
    }
    const decoded = decodeTestCommandArgs(input);
    if ("error" in decoded) {
      vscode.window.showErrorMessage(decoded.error);
      return;
    }
    const args = decoded.args;
    const isWildcard = args.test === "*";

    // Check if file is outside workspace - cannot run tests from external projects
    // TODO(#714): Support external file test execution by detecting their project root
    if (args.uri && !this.isInWorkspace(args.uri)) {
      vscode.window.showWarningMessage(
        "Cannot run test: file is outside the current workspace. " +
          "Open the file's project folder to run its tests.",
      );
      return;
    }
    if (!this.canRunTests()) {
      return;
    }

    const suiteItem = this.ctrl.items.get(args.suite);
    if (suiteItem && !this.validateTestItemUri(suiteItem, args.uri)) {
      return;
    }
    if (isWildcard && suiteItem) {
      await this.runTestItem(suiteItem, debug, withCoverage, args.uri);
      return;
    }

    let item = isWildcard
      ? undefined
      : this.findTestItem(args.suite, args.test);

    if (!item) {
      // If item not found, it might be because tests weren't discovered yet.
      // Try discovery first.
      if (!(await this.discoverForRun())) {
        return;
      }

      const retrySuiteItem = this.ctrl.items.get(args.suite);
      if (
        retrySuiteItem &&
        !this.validateTestItemUri(retrySuiteItem, args.uri)
      ) {
        return;
      }
      if (isWildcard) {
        if (retrySuiteItem) {
          await this.runTestItem(retrySuiteItem, debug, withCoverage, args.uri);
          return;
        }
      } else {
        const retryItem = this.findTestItem(args.suite, args.test);
        if (retryItem) {
          item = retryItem;
        }
      }

      if (!item && !isWildcard) {
        // If still not found and we have a URI (e.g., external file), create on-the-fly test item
        if (args.uri) {
          item = this.createOnTheFlyTestItem(args.uri, args.suite, args.test);
        } else {
          vscode.window.showErrorMessage(
            `Test not found: ${args.suite}.${args.test}`,
          );
          return;
        }
      } else if (!item && isWildcard) {
        // If wildcard and still no suite found... handle on-the-fly suite?
        // For now, if we can't find the suite after discovery, we can't run "all tests" reliably via controller without a suite item.
        // But we could potentially create an on-the-fly SUITE item.
        if (args.uri) {
          // Create on-the-fly SUITE item (TODO: extract method)
          // simplified logic for now
          vscode.window.showErrorMessage(
            `Test suite not found for wildcard run: ${args.suite}`,
          );
          return;
        }
        return;
      }
    }

    if (item) {
      await this.runTestItem(item, debug, withCoverage, args.uri);
    }
  }

  private validateTestItemUri(item: vscode.TestItem, uri?: string): boolean {
    if (
      uri !== undefined &&
      (!item.uri ||
        normalizeUriForComparison(item.uri.toString()) !==
          normalizeUriForComparison(uri))
    ) {
      vscode.window.showErrorMessage(
        "Cannot run test: the requested URI does not match the discovered test. Refresh tests and try again.",
      );
      return false;
    }
    return true;
  }

  private async runTestItem(
    item: vscode.TestItem,
    debug: boolean,
    withCoverage: boolean = false,
    uri?: string,
  ) {
    if (!this.validateTestItemUri(item, uri)) {
      return;
    }
    if (debug && !this.executionService.debugTests) {
      vscode.window.showWarningMessage(
        "Test debugging is unavailable for this test runner.",
      );
      return;
    }
    if (
      withCoverage &&
      (!this.executionService.runTestsWithCoverage || !this.coverageService)
    ) {
      vscode.window.showErrorMessage(
        "Coverage execution is unavailable for this test runner",
      );
      return;
    }
    const request = new vscode.TestRunRequest([item]);
    const tokenSource = new vscode.CancellationTokenSource();
    try {
      if (debug && this.executionService.debugTests) {
        await this.executionService.debugTests(request, tokenSource.token);
      } else if (
        withCoverage &&
        this.executionService.runTestsWithCoverage &&
        this.coverageService
      ) {
        await this.executionService.runTestsWithCoverage(
          request,
          tokenSource.token,
          this.ctrl,
          this.coverageService,
        );
      } else {
        await this.executionService.runTests(
          request,
          tokenSource.token,
          this.ctrl,
        );
      }
    } finally {
      tokenSource.dispose();
    }
  }

  private findTestItem(
    suiteName: string,
    testName: string,
  ): vscode.TestItem | undefined {
    // First find suite
    const suiteItem = this.ctrl.items.get(suiteName);
    if (!suiteItem) {
      return undefined;
    }
    // Then find test child
    // ID format in createTestItem is `${parentId}.${test.test}`
    const testId = `${suiteName}.${testName}`;
    return suiteItem.children.get(testId);
  }

  /**
   * Create a missing test item for a validated command target without replacing
   * another discovery's suite or reusing a child from a different URI.
   */
  private createOnTheFlyTestItem(
    uriString: string,
    suiteName: string,
    testName: string,
  ): vscode.TestItem | undefined {
    // Validate inputs (defensive programming - caller should validate, but guard here too)
    // This protects against future refactoring and ensures method contract is explicit
    if (!suiteName || suiteName.trim() === "") {
      throw new Error(
        "Suite name cannot be empty for on-the-fly test creation",
      );
    }
    if (!testName || testName.trim() === "") {
      throw new Error("Test name cannot be empty for on-the-fly test creation");
    }

    const uri = vscode.Uri.parse(uriString);

    // Check if suite item already exists, if not create it
    let suiteItem = this.ctrl.items.get(suiteName);
    if (suiteItem && !this.validateTestItemUri(suiteItem, uri.toString())) {
      return;
    }
    if (!suiteItem) {
      suiteItem = this.ctrl.createTestItem(
        suiteName,
        this.getClassName(suiteName),
        uri,
      );
      this.ctrl.items.add(suiteItem);
      this.itemRegistry.registerSuite(suiteItem, suiteName, undefined);
    }

    // Check if test item already exists under the suite
    const testId = `${suiteName}.${testName}`;
    let testItem = suiteItem.children.get(testId);
    if (testItem && !this.validateTestItemUri(testItem, uri.toString())) {
      return;
    }
    if (!testItem) {
      testItem = this.ctrl.createTestItem(testId, testName, uri);
      // We don't have line information for on-the-fly items, so skip setting range
      suiteItem.children.add(testItem);
      this.itemRegistry.registerFeature(testItem, testName);
      // An extra command target means the earlier discovery is no longer a
      // complete child snapshot. Never expand exclusions from a partial tree.
      this.itemRegistry.registerSuite(suiteItem, suiteName, undefined);
    }

    return testItem;
  }
}
