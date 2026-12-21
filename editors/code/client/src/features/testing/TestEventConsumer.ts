// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as vscode from "vscode";

/**
 * Events emitted by the Gradle init script.
 */
export type TestEventType =
  "suiteStarted" | "suiteFinished" | "testStarted" | "testFinished";

export interface TestEvent {
  event: TestEventType;
  id: string;
  name: string;
  parent?: string;
  suite?: string;
  result?: "SUCCESS" | "FAILURE" | "SKIPPED";
  duration?: number;
  message?: string;
  stackTrace?: string;
}

/**
 * Consumes JSON test events from Gradle and updates the VS Code TestRun.
 * Supports dynamic subtest creation for Spock @Unroll iterations.
 */
export class TestEventConsumer {
  private readonly testItems: Map<string, vscode.TestItem>;
  private readonly started = new Set<vscode.TestItem>();
  private readonly terminal = new Set<vscode.TestItem>();

  constructor(
    private readonly run: vscode.TestRun,
    private readonly logger: vscode.OutputChannel,
    private readonly testController?: vscode.TestController,
  ) {
    this.testItems = new Map();
  }

  /**
   * Register a TestItem for tracking by its ID.
   */
  public registerTestItem(id: string, item: vscode.TestItem): void {
    this.testItems.set(id, item);
  }

  /**
   * Clear all registered test items to prevent memory leaks.
   * Should be called when the consumer is done processing test events.
   */
  public clear(): void {
    this.testItems.clear();
    this.started.clear();
    this.terminal.clear();
  }

  /**
   * Find a test item by name when exact ID match fails.
   * @param name The name/label of the test to find.
   * @param parentId The ID of the parent suite, if available, to narrow the search.
   */
  private findItemByName(
    name: string,
    parentId?: string,
  ): vscode.TestItem | undefined {
    // Prioritize matches within the same suite if parentId is known
    if (parentId) {
      for (const [id, item] of this.testItems) {
        if (
          id.startsWith(parentId) &&
          (item.label === name || id.endsWith(`.${name}`))
        ) {
          return item;
        }
      }
    }

    // First, prefer exact matches to avoid false positives
    for (const [id, item] of this.testItems) {
      if (item.label === name || id === name) {
        return item;
      }
    }

    // Fallback: try a narrower suffix match using only the ID
    for (const [id, item] of this.testItems) {
      if (id.endsWith(name)) {
        this.logger.appendLine(
          `[WARN] Ambiguous fallback match for test "${name}". Applying to ${item.id}.`,
        );
        return item;
      }
    }
    return undefined;
  }

  /**
   * Process a single line of output from Gradle.
   * Returns true if the line was a valid JSON event, false otherwise.
   */
  public processLine(line: string): boolean {
    const trimmed = line.trim();
    if (!trimmed.startsWith("{")) {
      // Not JSON, could be regular Gradle output
      this.logger.appendLine(trimmed);
      return false;
    }

    try {
      const event = JSON.parse(trimmed) as TestEvent;
      this.handleEvent(event);
      return true;
    } catch {
      // Not valid JSON, log as regular output
      this.logger.appendLine(trimmed);
      return false;
    }
  }

  private handleEvent(event: TestEvent): void {
    let item = this.testItems.get(event.id);

    // Fallback: try to find by name if exact ID match fails
    if (!item && event.name) {
      item = this.findItemByName(event.name, event.parent);
    }

    // For Spock @Unroll: dynamically create subtest if not found
    if (!item && event.parent && this.testController) {
      item = this.createDynamicSubtest(event);
    }

    switch (event.event) {
      case "testStarted":
        if (item) {
          this.terminal.delete(item);
          this.started.add(item);
          this.run.started(item);
        }
        this.logger.appendLine(`[TEST] Started: ${event.name}`);
        break;

      case "testFinished":
        if (item) {
          this.reportTestResult(item, event);
        }
        this.logger.appendLine(
          `[TEST] Finished: ${event.name} - ${event.result} (${event.duration}ms)`,
        );
        break;

      case "suiteStarted":
        this.logger.appendLine(`[SUITE] Started: ${event.name}`);
        break;

      case "suiteFinished":
        this.logger.appendLine(`[SUITE] Finished: ${event.name}`);
        break;
    }
  }

  /**
   * Resolve the owning TestItem for a dynamic subtest (for example a Spock
   * data-driven iteration). Prefer the registered feature item over the
   * enclosing suite, falling back to `event.suite` when an inherited feature
   * was not statically discovered.
   */
  private resolveDynamicParent(event: TestEvent): vscode.TestItem | undefined {
    let parentItem = event.parent
      ? this.testItems.get(event.parent)
      : undefined;
    if (!parentItem && event.suite) {
      parentItem = this.testItems.get(event.suite);
    }
    if (!parentItem) {
      return undefined;
    }

    // Legacy or suite-parented events may pass the suite ID while the iteration
    // ID starts with `<suite>.<feature> [` or `<suite>.<feature>[`. Attach
    // under the unique matching registered feature when present.
    if (!event.suite || parentItem.id === event.suite) {
      const featurePrefix = `${parentItem.id}.`;
      let matchedFeature: vscode.TestItem | undefined;
      for (const [id, candidate] of this.testItems) {
        if (
          id !== parentItem.id &&
          id.startsWith(featurePrefix) &&
          (event.id.startsWith(`${id} [`) || event.id.startsWith(`${id}[`))
        ) {
          if (matchedFeature) {
            matchedFeature = undefined;
            break;
          }
          matchedFeature = candidate;
        }
      }
      if (matchedFeature) {
        return matchedFeature;
      }
    }

    return parentItem;
  }

  /**
   * Dynamically create (or reuse) a child TestItem for Spock data-driven
   * iterations. These appear at runtime with names like "test #0" or
   * "maximum of 1 and 3 is 3".
   */
  private createDynamicSubtest(event: TestEvent): vscode.TestItem | undefined {
    if (!this.testController || !event.parent) {
      return undefined;
    }

    const parentItem = this.resolveDynamicParent(event);
    if (!parentItem) {
      // Parent not found, log and skip
      this.logger.appendLine(
        `[WARN] Parent not found for dynamic subtest: ${event.id}`,
      );
      return undefined;
    }

    const existing = parentItem.children?.get?.(event.id);
    if (existing) {
      this.testItems.set(event.id, existing);
      this.run.enqueued(existing);
      return existing;
    }

    // Create child TestItem under the parent
    const childItem = this.testController.createTestItem(
      event.id,
      event.name,
      parentItem.uri,
    );

    // Add to parent's children
    parentItem.children.add(childItem);

    // Register for future lookups
    this.testItems.set(event.id, childItem);

    this.logger.appendLine(
      `[DYNAMIC] Created subtest: ${event.name} under ${parentItem.id}`,
    );

    // Mark as enqueued then started
    this.run.enqueued(childItem);

    return childItem;
  }

  private reportTestResult(item: vscode.TestItem, event: TestEvent): void {
    this.markTerminal(item);
    switch (event.result) {
      case "SUCCESS":
        this.run.passed(item, event.duration);
        break;

      case "FAILURE":
        this.run.failed(
          item,
          new vscode.TestMessage(event.message ?? "Test failed"),
          event.duration,
        );
        break;

      case "SKIPPED":
        this.run.skipped(item);
        break;

      default:
        // Unknown result type, treat as error
        this.run.errored(
          item,
          new vscode.TestMessage(`Unknown test result: ${event.result}`),
        );
        break;
    }
  }

  public markTerminal(item: vscode.TestItem): void {
    this.terminal.add(item);
  }

  public wasStarted(item: vscode.TestItem): boolean {
    return this.started.has(item);
  }

  public isTerminal(item: vscode.TestItem): boolean {
    return this.terminal.has(item);
  }

  // TODO(#715): These helpers are for hacky Maven support.
  // Proper implementation should parse Surefire XML reports.

  /**
   * Get all registered test items.
   */
  public getAllRegisteredItems(): vscode.TestItem[] {
    return Array.from(this.testItems.values());
  }

  /**
   * Mark a test as passed.
   */
  public markPassed(item: vscode.TestItem): void {
    this.markTerminal(item);
    this.run.passed(item);
  }

  /**
   * Mark a test as failed with a message.
   */
  public markFailed(item: vscode.TestItem, message: string): void {
    this.markTerminal(item);
    this.run.failed(item, new vscode.TestMessage(message));
  }
}
