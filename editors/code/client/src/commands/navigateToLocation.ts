// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as fs from "fs";
import * as path from "path";
import { fileURLToPath } from "url";
import type * as vscode from "vscode";
import { normalizeUriForComparison, toProtocolUri } from "../server/uri";

export {
  FIND_IMPLEMENTATIONS_AT_LOCATION_COMMAND,
  FIND_REFERENCES_AT_LOCATION_COMMAND,
  NAVIGATE_TO_LOCATION_COMMAND,
  NAVIGATE_TO_SUPER_METHOD_COMMAND,
  NAVIGATE_TO_TYPE_DEFINITION_COMMAND,
} from "./constants";

/**
 * Explicitly allowed URI schemes for hover-triggered location navigation.
 * All other schemes (http, https, command, javascript, data, vscode, smb, ftp, etc.)
 * are rejected.
 */
export const ALLOWED_NAVIGATION_SCHEMES: ReadonlySet<string> = new Set([
  "file",
  "jar",
  "jrt",
  "groovy-source",
  "jdt",
]);

/** Upper bound for validated 0-based line/character coordinates. */
const MAX_POSITION_COORDINATE = 10_000_000;

/** Allowed archive extensions for `jar:` navigation targets. */
const ALLOWED_ARCHIVE_EXTENSION_PATTERN = /\.(jar|zip|jmod)$/i;

/** Maximum iterative percent-decoding passes to defeat multi-encoded traversal. */
const MAX_DECODE_PASSES = 3;

/**
 * Structured arguments accepted by `gvy.navigateToLocation`.
 * `line` and `character` use LSP 0-based indexing and default to `0`.
 */
export interface NavigateToLocationArgs {
  uri: string;
  line?: number;
  character?: number;
}

export interface ValidatedLocation {
  uri: string;
  scheme: string;
  line: number;
  character: number;
}

export type LocationRejectionReason =
  | "invalid-args"
  | "invalid-position"
  | "malformed-uri"
  | "disallowed-scheme"
  | "non-local-authority"
  | "path-traversal"
  | "outside-workspace";

export type LocationValidationResult =
  | { valid: true; location: ValidatedLocation }
  | { valid: false; reason: LocationRejectionReason };

export interface LocationValidationContext {
  workspaceRoots: readonly string[];
  openDocumentUris?: readonly string[];
  realpathSync?: (filePath: string) => string;
  platform?: NodeJS.Platform;
}

export function containsControlChars(value: string): boolean {
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    if (code <= 0x1f || code === 0x7f) {
      return true;
    }
  }
  return false;
}

function hasTraversalSegment(value: string): boolean {
  return /(^|[\\/])\.\.([\\/?#]|$)/.test(value);
}

/**
 * Decodes percent-encoding iteratively (up to `MAX_DECODE_PASSES`) and returns
 * every distinct intermediate/final decoded form so single- and double-encoded
 * traversal (`%2e%2e`, `%252e%252e`) and NUL bytes (`%2500`) are caught while
 * preserving valid filenames containing literal `%` (e.g. `100%25` -> `100%`).
 */
function decodeUriForms(value: string): string[] | undefined {
  const forms: string[] = [value];
  let current = value;
  for (let pass = 0; pass < MAX_DECODE_PASSES; pass++) {
    let next: string;
    try {
      next = decodeURIComponent(current);
    } catch {
      if (pass === 0) {
        // Malformed percent-encoding in the raw input URI is always rejected.
        return undefined;
      }
      // After pass 1, a valid literal `%` (from `%25`) can make full
      // decodeURIComponent throw; still decode any remaining ASCII escapes
      // (such as `%2e` / `%00` left by `%252e` / `%2500`) to catch double-encoding.
      next = current.replace(/%[0-7][0-9A-Fa-f]/g, (hex) =>
        decodeURIComponent(hex),
      );
    }
    if (containsControlChars(next)) {
      return undefined;
    }
    if (next === current) {
      break;
    }
    forms.push(next);
    current = next;
  }
  return forms;
}

function parseCoordinate(value: unknown): number | undefined {
  if (value === undefined) {
    return 0;
  }
  if (
    typeof value !== "number" ||
    !Number.isInteger(value) ||
    value < 0 ||
    value > MAX_POSITION_COORDINATE
  ) {
    return undefined;
  }
  return value;
}

function pathApiFor(platform: NodeJS.Platform) {
  return platform === "win32" ? path.win32 : path.posix;
}

function isPathInsideRoot(
  targetPath: string,
  rootPath: string,
  platform: NodeJS.Platform,
): boolean {
  const pathApi = pathApiFor(platform);
  const normalizedRoot = pathApi.resolve(rootPath);
  const normalizedTarget = pathApi.resolve(targetPath);

  // Only fold case on win32; on darwin, realpathSync already returns canonical
  // on-disk casing on case-insensitive APFS/HFS+ while preserving distinct case
  // on case-sensitive macOS volumes.
  const cmpRoot =
    platform === "win32" ? normalizedRoot.toLowerCase() : normalizedRoot;
  const cmpTarget =
    platform === "win32" ? normalizedTarget.toLowerCase() : normalizedTarget;

  const rel = pathApi.relative(cmpRoot, cmpTarget);
  return (
    rel === "" ||
    (rel !== ".." &&
      !rel.startsWith(`..${pathApi.sep}`) &&
      !pathApi.isAbsolute(rel))
  );
}

function tryRealpath(
  filePath: string,
  realpathFn: (p: string) => string,
): string | undefined {
  try {
    return realpathFn(filePath);
  } catch {
    return undefined;
  }
}

/**
 * Resolves `targetPath` via `realpathFn`. If `targetPath` does not exist yet,
 * walks up parent directories to find the nearest existing ancestor, resolves
 * its realpath, and re-appends the remaining relative segments.
 * Fails closed (`undefined`) if no existing ancestor can be resolved.
 */
function resolveRealPathWithAncestors(
  targetPath: string,
  realpathFn: (p: string) => string,
  platform: NodeJS.Platform,
): string | undefined {
  const direct = tryRealpath(targetPath, realpathFn);
  if (direct !== undefined) {
    return direct;
  }

  const pathApi = pathApiFor(platform);
  const trailingSegments: string[] = [];
  let current = pathApi.resolve(targetPath);

  while (true) {
    const parent = pathApi.dirname(current);
    if (parent === current) {
      return undefined;
    }
    const base = pathApi.basename(current);
    trailingSegments.unshift(base);
    current = parent;

    const resolvedAncestor = tryRealpath(current, realpathFn);
    if (resolvedAncestor !== undefined) {
      return pathApi.join(resolvedAncestor, ...trailingSegments);
    }
  }
}

function isOpenDocumentUri(
  rawUri: string,
  openDocumentUris: readonly string[] | undefined,
  platform: NodeJS.Platform,
): boolean {
  if (!openDocumentUris || openDocumentUris.length === 0) {
    return false;
  }
  const normalized = normalizeUriForComparison(rawUri, platform);
  return openDocumentUris.some(
    (openUri) => normalizeUriForComparison(openUri, platform) === normalized,
  );
}

function validateFileUri(
  rawUri: string,
  decodedForms: readonly string[],
  context: LocationValidationContext,
): LocationValidationResult | null {
  const platform = context.platform ?? process.platform;
  for (const form of decodedForms) {
    if (hasTraversalSegment(form.slice("file:".length))) {
      return { valid: false, reason: "path-traversal" };
    }
  }

  const normalizedUri = toProtocolUri(rawUri, platform);
  let parsedUrl: URL;
  try {
    parsedUrl = new URL(normalizedUri);
  } catch {
    return { valid: false, reason: "malformed-uri" };
  }

  if (parsedUrl.protocol !== "file:") {
    return { valid: false, reason: "disallowed-scheme" };
  }

  // Reject remote/UNC hosts such as file://attacker.example/share/File.groovy
  // and 4-slash UNC paths such as file:////attacker.example/share/File.groovy.
  if (parsedUrl.hostname !== "" || parsedUrl.pathname.startsWith("//")) {
    return { valid: false, reason: "non-local-authority" };
  }

  // Reject query strings or fragments on file: URIs.
  if (parsedUrl.search !== "" || parsedUrl.hash !== "") {
    return { valid: false, reason: "malformed-uri" };
  }

  let fsPath: string;
  try {
    fsPath = fileURLToPath(parsedUrl, { windows: platform === "win32" });
  } catch {
    return { valid: false, reason: "malformed-uri" };
  }

  const realpathFn = context.realpathSync ?? fs.realpathSync;
  const realTarget = resolveRealPathWithAncestors(fsPath, realpathFn, platform);

  if (realTarget !== undefined) {
    for (const root of context.workspaceRoots) {
      // Fail closed: require both workspace root and target (or its nearest
      // existing ancestor) to resolve via realpath and remain inside realRoot.
      // Comparing canonical realpaths directly handles equivalent casing on
      // case-insensitive APFS/HFS+ while still rejecting distinct-case escapes
      // on case-sensitive macOS/Linux volumes.
      const realRoot = tryRealpath(root, realpathFn);
      if (realRoot === undefined) {
        continue;
      }
      if (isPathInsideRoot(realTarget, realRoot, platform)) {
        return null;
      }
    }
  }

  if (isOpenDocumentUri(rawUri, context.openDocumentUris, platform)) {
    return null;
  }

  return { valid: false, reason: "outside-workspace" };
}

function validateJarUri(
  rawUri: string,
  decodedForms: readonly string[],
  context: LocationValidationContext,
): LocationValidationResult | null {
  const platform = context.platform ?? process.platform;
  const innerRaw = rawUri.slice("jar:".length);

  // Only allow local file-backed JARs (never jar:http:// or jar:https://).
  if (!innerRaw.startsWith("file:")) {
    return { valid: false, reason: "disallowed-scheme" };
  }

  for (const form of decodedForms) {
    const innerForm = form.slice("jar:".length);
    if (hasTraversalSegment(innerForm)) {
      return { valid: false, reason: "path-traversal" };
    }
  }

  const bangIndex = innerRaw.indexOf("!/");
  // Require a `!/` archive-entry delimiter (reject bare `jar:file:///etc/passwd`).
  if (bangIndex <= 0) {
    return { valid: false, reason: "malformed-uri" };
  }

  const jarFilePart = innerRaw.slice(0, bangIndex);
  const entryPart = innerRaw.slice(bangIndex + 2);
  // Require non-empty entry with no nested `!/` and no backslashes.
  if (
    entryPart.length === 0 ||
    entryPart.includes("!/") ||
    entryPart.includes("\\")
  ) {
    return { valid: false, reason: "malformed-uri" };
  }

  // Also reject backslashes in decoded entry forms (e.g. `%5c`).
  for (const form of decodedForms) {
    const innerForm = form.slice("jar:".length);
    const decodedBang = innerForm.indexOf("!/");
    if (decodedBang >= 0 && innerForm.slice(decodedBang + 2).includes("\\")) {
      return { valid: false, reason: "malformed-uri" };
    }
  }

  const normalizedJarFile = toProtocolUri(jarFilePart, platform);
  let jarUrl: URL;
  try {
    jarUrl = new URL(normalizedJarFile);
  } catch {
    return { valid: false, reason: "malformed-uri" };
  }

  if (jarUrl.protocol !== "file:") {
    return { valid: false, reason: "disallowed-scheme" };
  }
  if (jarUrl.hostname !== "" || jarUrl.pathname.startsWith("//")) {
    return { valid: false, reason: "non-local-authority" };
  }
  if (jarUrl.search !== "" || jarUrl.hash !== "") {
    return { valid: false, reason: "malformed-uri" };
  }

  let archiveFsPath: string;
  try {
    archiveFsPath = fileURLToPath(jarUrl, { windows: platform === "win32" });
  } catch {
    return { valid: false, reason: "malformed-uri" };
  }

  if (!ALLOWED_ARCHIVE_EXTENSION_PATTERN.test(archiveFsPath)) {
    return { valid: false, reason: "malformed-uri" };
  }

  // Fail closed if the archive cannot be realpath-resolved or symlinks to a non-archive file.
  const realpathFn = context.realpathSync ?? fs.realpathSync;
  const realArchivePath = tryRealpath(archiveFsPath, realpathFn);
  if (
    realArchivePath === undefined ||
    !ALLOWED_ARCHIVE_EXTENSION_PATTERN.test(realArchivePath)
  ) {
    return { valid: false, reason: "outside-workspace" };
  }

  return null;
}

/**
 * Strictly validates arguments for `gvy.navigateToLocation`.
 * Never throws; returns `{ valid: false, reason }` for any malformed or unsafe input.
 */
export function validateNavigateToLocationArgs(
  args: unknown,
  context: LocationValidationContext,
): LocationValidationResult {
  if (!args || typeof args !== "object" || Array.isArray(args)) {
    return { valid: false, reason: "invalid-args" };
  }

  const record = args as Record<string, unknown>;
  if (typeof record.uri !== "string" || record.uri.length === 0) {
    return { valid: false, reason: "invalid-args" };
  }

  const rawUri = record.uri;
  if (rawUri !== rawUri.trim() || containsControlChars(rawUri)) {
    return { valid: false, reason: "malformed-uri" };
  }

  const line = parseCoordinate(record.line);
  const character = parseCoordinate(record.character);
  if (line === undefined || character === undefined) {
    return { valid: false, reason: "invalid-position" };
  }

  const schemeMatch = /^([a-zA-Z][a-zA-Z0-9+.-]*):/.exec(rawUri);
  if (!schemeMatch) {
    return { valid: false, reason: "malformed-uri" };
  }
  const scheme = schemeMatch[1].toLowerCase();

  const decodedForms = decodeUriForms(rawUri);
  if (decodedForms === undefined) {
    return { valid: false, reason: "malformed-uri" };
  }

  const platform = context.platform ?? process.platform;
  if (scheme === "untitled") {
    if (!isOpenDocumentUri(rawUri, context.openDocumentUris, platform)) {
      return { valid: false, reason: "disallowed-scheme" };
    }
    return { valid: true, location: { uri: rawUri, scheme, line, character } };
  }

  if (!ALLOWED_NAVIGATION_SCHEMES.has(scheme)) {
    return { valid: false, reason: "disallowed-scheme" };
  }

  const remainder = rawUri.slice(scheme.length + 1);
  if (remainder.length === 0) {
    return { valid: false, reason: "malformed-uri" };
  }

  if (scheme === "file") {
    const fileError = validateFileUri(rawUri, decodedForms, context);
    if (fileError) {
      return fileError;
    }
  } else if (scheme === "jar") {
    const jarError = validateJarUri(rawUri, decodedForms, context);
    if (jarError) {
      return jarError;
    }
  } else {
    // jrt:, groovy-source:, jdt:
    for (const form of decodedForms) {
      if (hasTraversalSegment(form.slice(scheme.length + 1))) {
        return { valid: false, reason: "path-traversal" };
      }
    }
  }

  return {
    valid: true,
    location: {
      uri: rawUri,
      scheme,
      line,
      character,
    },
  };
}

export interface NavigateToLocationDeps {
  workspace: Pick<
    typeof vscode.workspace,
    "workspaceFolders" | "textDocuments" | "openTextDocument"
  >;
  window: Pick<typeof vscode.window, "showTextDocument">;
  Uri: Pick<typeof vscode.Uri, "parse">;
  Position: typeof vscode.Position;
  Selection: typeof vscode.Selection;
  realpathSync?: (filePath: string) => string;
  platform?: NodeJS.Platform;
}

export interface ProviderAtLocationDeps extends NavigateToLocationDeps {
  window: Pick<
    typeof vscode.window,
    "showTextDocument" | "showInformationMessage"
  >;
  commands: Pick<typeof vscode.commands, "executeCommand">;
  Location: typeof vscode.Location;
}

interface ResolvedTarget {
  uri: vscode.Uri;
  document: vscode.TextDocument;
  position: vscode.Position;
}

async function resolveValidatedTarget(
  args: unknown,
  deps: NavigateToLocationDeps,
): Promise<ResolvedTarget | undefined> {
  const workspaceRoots = (deps.workspace.workspaceFolders ?? []).map(
    (folder) => folder.uri.fsPath,
  );
  const openDocumentUris = (deps.workspace.textDocuments ?? []).map((doc) =>
    doc.uri.toString(),
  );

  const validation = validateNavigateToLocationArgs(args, {
    workspaceRoots,
    openDocumentUris,
    realpathSync: deps.realpathSync,
    platform: deps.platform,
  });
  if (!validation.valid) {
    return undefined;
  }

  let parsedUri: vscode.Uri;
  try {
    parsedUri = deps.Uri.parse(validation.location.uri, true);
  } catch {
    return undefined;
  }

  try {
    const document = await deps.workspace.openTextDocument(parsedUri);
    const maxLine = Math.max(0, document.lineCount - 1);
    const clampedLine = Math.min(validation.location.line, maxLine);
    const lineLength =
      document.lineCount > 0 ? document.lineAt(clampedLine).text.length : 0;
    const clampedCharacter = Math.min(
      validation.location.character,
      lineLength,
    );
    const position = new deps.Position(clampedLine, clampedCharacter);
    return { uri: parsedUri, document, position };
  } catch {
    return undefined;
  }
}

function normalizeProviderLocations(
  raw: unknown,
  LocationCtor: typeof vscode.Location,
): vscode.Location[] {
  const items = Array.isArray(raw) ? raw : raw ? [raw] : [];
  const locations: vscode.Location[] = [];

  for (const item of items) {
    if (!item || typeof item !== "object") {
      continue;
    }
    const candidate = item as {
      uri?: vscode.Uri;
      range?: vscode.Range;
      targetUri?: vscode.Uri;
      targetSelectionRange?: vscode.Range;
      targetRange?: vscode.Range;
    };
    if (candidate.uri && candidate.range) {
      locations.push(new LocationCtor(candidate.uri, candidate.range));
    } else if (
      candidate.targetUri &&
      (candidate.targetSelectionRange || candidate.targetRange)
    ) {
      locations.push(
        new LocationCtor(
          candidate.targetUri,
          (candidate.targetSelectionRange ?? candidate.targetRange)!,
        ),
      );
    }
  }
  return locations;
}

/**
 * Validates `args` and navigates to the target document and clamped position.
 * Returns `true` when navigation succeeds, or `false` when rejected or failed.
 */
export async function executeNavigateToLocation(
  args: unknown,
  deps: NavigateToLocationDeps,
): Promise<boolean> {
  const target = await resolveValidatedTarget(args, deps);
  if (!target) {
    return false;
  }

  try {
    const selection = new deps.Selection(target.position, target.position);
    await deps.window.showTextDocument(target.document, {
      selection,
      preview: true,
    });
    return true;
  } catch {
    return false;
  }
}

/**
 * Validates `args`, queries `vscode.executeImplementationProvider` at the hovered
 * symbol's exact `(uri, line, character)` (independent of the editor caret), and
 * navigates to a single implementation or opens the references peek view.
 */
export async function executeFindImplementationsAtLocation(
  args: unknown,
  deps: ProviderAtLocationDeps,
): Promise<boolean> {
  const target = await resolveValidatedTarget(args, deps);
  if (!target) {
    return false;
  }

  try {
    const raw = await deps.commands.executeCommand(
      "vscode.executeImplementationProvider",
      target.uri,
      target.position,
    );
    const locations = normalizeProviderLocations(raw, deps.Location);
    if (locations.length === 0) {
      deps.window.showInformationMessage("No implementations found.");
      return true;
    }
    if (locations.length === 1) {
      const only = locations[0];
      const implDoc = await deps.workspace.openTextDocument(only.uri);
      const selection = new deps.Selection(only.range.start, only.range.start);
      await deps.window.showTextDocument(implDoc, { selection, preview: true });
      return true;
    }
    await deps.commands.executeCommand(
      "editor.action.showReferences",
      target.uri,
      target.position,
      locations,
    );
    return true;
  } catch {
    return false;
  }
}

/**
 * Validates `args`, queries `vscode.executeReferenceProvider` at the hovered
 * symbol's exact `(uri, line, character)` (independent of the editor caret), and
 * opens the references peek view.
 */
export async function executeFindReferencesAtLocation(
  args: unknown,
  deps: ProviderAtLocationDeps,
): Promise<boolean> {
  const target = await resolveValidatedTarget(args, deps);
  if (!target) {
    return false;
  }

  try {
    const raw = await deps.commands.executeCommand(
      "vscode.executeReferenceProvider",
      target.uri,
      target.position,
    );
    const locations = normalizeProviderLocations(raw, deps.Location);
    if (locations.length === 0) {
      deps.window.showInformationMessage("No references found.");
      return true;
    }
    await deps.commands.executeCommand(
      "editor.action.showReferences",
      target.uri,
      target.position,
      locations,
    );
    return true;
  } catch {
    return false;
  }
}
