import type * as vscode from "vscode";
import type { LocationLink } from "vscode-languageserver-protocol";
import { ClientProvider, requireClient } from "../../server/clientProvider";

export const SOURCE_SCHEME = "gvy-source";

export interface SourceContentResult {
  uri: string;
  content: string;
  languageId: "java" | "groovy";
  displayName: string;
  readOnly: true;
}

export interface SourceDetailsResult {
  uri: string;
  displayName: string;
  originLabel: string;
  languageId: "java" | "groovy";
  sourceDigest: string;
  contentDigest: string;
  suggestedFileName: string;
  readOnly: boolean;
  contextLabel?: string | null;
}

export interface SourceSelection {
  documentUri: string;
  documentVersion: number;
  position: { line: number; character: number };
}

export interface SourceResolveResult {
  status:
    "LOCATED" | "FILE_ONLY" | "UNAVAILABLE" | "AMBIGUOUS" | "STALE" | "FAILED";
  locations: LocationLink[];
  reason?: string;
  message?: string;
  fileUri?: string;
}

/** Transport only: parsing, source identity and navigation policy belong to the server. */
export class DependencySourceService {
  constructor(private readonly getClient: ClientProvider) {}

  private get client() {
    return requireClient(this.getClient);
  }

  async resolve(
    selection: SourceSelection,
    allowDownload: boolean,
    token: vscode.CancellationToken,
  ): Promise<SourceResolveResult> {
    const result: unknown = await this.client.sendRequest(
      "groovy/sourceResolve",
      { ...selection, allowDownload },
      token,
    );
    return resolveResult(result);
  }

  async attach(
    selection: SourceSelection,
    sourcesUri: string,
    token: vscode.CancellationToken,
  ): Promise<SourceResolveResult> {
    const result: unknown = await this.client.sendRequest(
      "groovy/sourceAttach",
      { ...selection, sourcesUri },
      token,
    );
    return resolveResult(result);
  }

  async content(
    uri: string,
    token: vscode.CancellationToken,
  ): Promise<SourceContentResult | null> {
    const result: unknown = await this.client.sendRequest(
      "groovy/sourceContent",
      { uri },
      token,
    );
    if (result === null) return null;
    if (
      !isRecord(result) ||
      result.uri !== uri ||
      typeof result.content !== "string" ||
      Buffer.byteLength(result.content, "utf8") > 8 * 1024 * 1024 ||
      !isLanguage(result.languageId) ||
      !isLabel(result.displayName) ||
      result.readOnly !== true
    ) {
      throw new Error("Invalid dependency source response");
    }
    return result as unknown as SourceContentResult;
  }

  async definition(
    uri: string,
    position: vscode.Position,
    token: vscode.CancellationToken,
  ): Promise<LocationLink[]> {
    const result: unknown = await this.client.sendRequest(
      "groovy/sourceDefinition",
      { uri, position: { line: position.line, character: position.character } },
      token,
    );
    if (
      !Array.isArray(result) ||
      result.length > 128 ||
      !result.every(isLink)
    ) {
      throw new Error("Invalid dependency source definition response");
    }
    return result.map(normalizeLink);
  }

  async isManaged(uri: string): Promise<boolean> {
    const result: unknown = await this.client.sendRequest(
      "groovy/sourceIsManaged",
      { uri },
    );
    if (typeof result !== "boolean")
      throw new Error("Invalid dependency source classification response");
    return result;
  }

  async details(uri: string): Promise<SourceDetailsResult | null> {
    const result: unknown = await this.client.sendRequest(
      "groovy/sourceDetails",
      { uri },
    );
    if (result === null) return null;
    if (
      !isRecord(result) ||
      result.uri !== uri ||
      !isLabel(result.displayName) ||
      !isLabel(result.originLabel) ||
      !isLanguage(result.languageId) ||
      typeof result.sourceDigest !== "string" ||
      !/^[a-f0-9]{64}$/.test(result.sourceDigest) ||
      typeof result.contentDigest !== "string" ||
      !/^[a-f0-9]{64}$/.test(result.contentDigest) ||
      !isFileName(result.suggestedFileName) ||
      typeof result.readOnly !== "boolean" ||
      (result.contextLabel != null && !isLabel(result.contextLabel))
    ) {
      throw new Error("Invalid dependency source details response");
    }
    return result as unknown as SourceDetailsResult;
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function resolveResult(value: unknown): SourceResolveResult {
  if (
    !isRecord(value) ||
    !isResolveStatus(value.status) ||
    !Array.isArray(value.locations) ||
    value.locations.length > 128 ||
    !value.locations.every(isLink) ||
    (value.status === "LOCATED" && value.locations.length === 0) ||
    (value.status !== "LOCATED" && value.locations.length !== 0) ||
    (value.status === "FILE_ONLY" &&
      (typeof value.fileUri !== "string" ||
        !/^(gvy-source|file):/.test(value.fileUri))) ||
    (value.status !== "FILE_ONLY" && value.fileUri != null) ||
    (value.reason != null && !isLabel(value.reason)) ||
    (value.message != null && !isLabel(value.message))
  )
    throw new Error("Invalid dependency source resolution response");
  return {
    status: value.status,
    locations: value.locations.map(normalizeLink),
    ...(typeof value.fileUri === "string" ? { fileUri: value.fileUri } : {}),
    ...(typeof value.reason === "string" ? { reason: value.reason } : {}),
    ...(typeof value.message === "string" ? { message: value.message } : {}),
  };
}
function isResolveStatus(
  value: unknown,
): value is SourceResolveResult["status"] {
  return (
    typeof value === "string" &&
    [
      "LOCATED",
      "FILE_ONLY",
      "UNAVAILABLE",
      "AMBIGUOUS",
      "STALE",
      "FAILED",
    ].includes(value)
  );
}
function normalizeLink(link: LocationLink): LocationLink {
  const { originSelectionRange, ...target } = link;
  return originSelectionRange ? { ...target, originSelectionRange } : target;
}
function isLabel(value: unknown): value is string {
  return typeof value === "string" && value.length > 0 && value.length <= 4096;
}
function isFileName(value: unknown): value is string {
  return (
    isLabel(value) &&
    value.length <= 255 &&
    value !== "." &&
    value !== ".." &&
    !value.includes("/") &&
    !value.includes("\\") &&
    !/[\r\n\0]/.test(value)
  );
}
function isLanguage(value: unknown): value is "java" | "groovy" {
  return value === "java" || value === "groovy";
}
interface Position {
  line: number;
  character: number;
}
interface Range {
  start: Position;
  end: Position;
}
function isPosition(value: unknown): value is Position {
  return (
    isRecord(value) &&
    Number.isSafeInteger(value.line) &&
    Number.isSafeInteger(value.character) &&
    (value.line as number) >= 0 &&
    (value.character as number) >= 0
  );
}
function beforeOrEqual(a: Position, b: Position): boolean {
  return a.line < b.line || (a.line === b.line && a.character <= b.character);
}
function isRange(value: unknown): value is Range {
  return (
    isRecord(value) &&
    isPosition(value.start) &&
    isPosition(value.end) &&
    beforeOrEqual(value.start, value.end)
  );
}
function isLink(value: unknown): value is LocationLink {
  return (
    isRecord(value) &&
    typeof value.targetUri === "string" &&
    /^(gvy-source|file|jdt):/.test(value.targetUri) &&
    isRange(value.targetRange) &&
    isRange(value.targetSelectionRange) &&
    beforeOrEqual(value.targetRange.start, value.targetSelectionRange.start) &&
    beforeOrEqual(value.targetSelectionRange.end, value.targetRange.end) &&
    (value.originSelectionRange == null || isRange(value.originSelectionRange))
  );
}
