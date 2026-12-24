// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as vscode from "vscode";
import { GroovyTestController } from "./GroovyTestController";
import { TestService } from "./TestService";
import { CoverageService } from "./CoverageService";
import { TestCodeLensProvider } from "./TestCodeLensProvider";
import {
  getClient,
  onClientBackgroundState,
  setTestDebugSupported,
} from "../../server/client";
import { ITestExecutionService } from "./ITestExecutionService";
import { LSPTestExecutionService } from "./LSPTestExecutionService";
import { TestItemRegistry } from "./TestItemRegistry";

export function registerTestingFeatures(
  context: vscode.ExtensionContext,
  logger: vscode.OutputChannel,
) {
  // The language server is the source of truth for discovery, commands and
  // results; the service resolves the current client on every request.
  const testService = new TestService(getClient);
  const itemRegistry = new TestItemRegistry();
  const executionService: ITestExecutionService = new LSPTestExecutionService(
    testService,
    logger,
    context.extensionPath,
    itemRegistry.describe,
  );
  const coverageService = new CoverageService(testService, logger);

  const controller = new GroovyTestController(
    context,
    executionService,
    itemRegistry,
    testService,
    coverageService,
    "disconnected",
  );
  // Full workspace discovery compiles uncached files on the server. Wait for
  // background startup to settle before automatically requesting that work.
  context.subscriptions.push(
    onClientBackgroundState((state) =>
      controller.setAutomaticDiscoveryState(state),
    ),
  );

  // TODO(#3032): Verify capability propagation with an implemented debug service.
  const debugSupported = Boolean(executionService.debugTests);
  setTestDebugSupported(debugSupported);

  context.subscriptions.push(
    vscode.languages.registerCodeLensProvider(
      [{ language: "groovy" }, { language: "jenkinsfile" }],
      new TestCodeLensProvider(testService, debugSupported),
    ),
  );
}
