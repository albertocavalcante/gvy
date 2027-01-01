// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

/**
 * Command ID constants for the Groovy Language Server extension.
 * These are kept in a separate file to avoid importing vscode at module load time,
 * which breaks unit tests that need to mock vscode.
 */

/**
 * Command ID for retrying dependency resolution.
 * Exported for use by error notification handler.
 */
export const RETRY_DEPENDENCY_RESOLUTION = "groovy.retryDependencyResolution";

/**
 * Internal validated navigation command invoked from hover action links.
 */
export const NAVIGATE_TO_LOCATION_COMMAND = "gvy.navigateToLocation";

/**
 * Internal validated navigation command for Go to Type Definition hover actions.
 */
export const NAVIGATE_TO_TYPE_DEFINITION_COMMAND =
  "gvy.navigateToTypeDefinition";

/**
 * Internal validated navigation command for Go to Super Method hover actions.
 */
export const NAVIGATE_TO_SUPER_METHOD_COMMAND = "gvy.navigateToSuperMethod";

/**
 * Internal position-bound command that queries implementations for a hovered symbol.
 */
export const FIND_IMPLEMENTATIONS_AT_LOCATION_COMMAND =
  "gvy.findImplementationsAtLocation";

/**
 * Internal position-bound command that queries references for a hovered symbol.
 */
export const FIND_REFERENCES_AT_LOCATION_COMMAND =
  "gvy.findReferencesAtLocation";

/**
 * Command ID for inspecting the inferred type of the active selection or cursor expression.
 */
export const SHOW_EXPRESSION_TYPE_COMMAND = "groovy.showExpressionType";

/**
 * View ID for the docked Groovy documentation WebviewView panel.
 */
export const GROOVY_DOCS_PANEL_VIEW_ID = "groovy.docsPanel";

/**
 * Command ID for opening and updating the docked Groovy documentation panel.
 */
export const SHOW_DOCS_PANEL_COMMAND = "groovy.showDocsPanel";
