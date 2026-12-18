// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { createHash } from "node:crypto";
import { isDeepStrictEqual, TextDecoder } from "node:util";

type ObjectValue = Record<string, unknown>;
type Fixture = { id: string; source: string };
const object = (value: unknown): ObjectValue => {
  if (!value || typeof value !== "object" || Array.isArray(value))
    throw new Error("Expected object");
  return value as ObjectValue;
};
const array = (value: unknown): unknown[] => {
  if (!Array.isArray(value)) throw new Error("Expected array");
  return value;
};
const string = (value: unknown): string => {
  if (typeof value !== "string") throw new Error("Expected string");
  return value;
};
const integer = (value: unknown): number => {
  if (!Number.isSafeInteger(value) || (value as number) < 0)
    throw new Error("Expected unsigned integer");
  return value as number;
};
const equal = (a: unknown, b: unknown): void => {
  if (!isDeepStrictEqual(a, b)) throw new Error("Evidence mismatch");
};
const sha = (text: string): string =>
  createHash("sha256").update(text, "utf8").digest("hex");
const strings = (v: unknown): string[] => {
  const result = array(v).map(string);
  if (new Set(result).size !== result.length || result.some((x) => !x))
    throw new Error("Invalid legend");
  return result;
};

function frames(value: unknown, received: boolean): ObjectValue[] {
  const stream = object(value),
    encoded = string(stream.prefixBase64);
  if (!encoded || encoded.length > 16 * 1024 * 1024)
    throw new Error("Invalid base64");
  const bytes = Buffer.from(encoded, "base64");
  if (
    bytes.toString("base64") !== encoded ||
    integer(stream.retainedBytes) !== bytes.length ||
    integer(stream.transferredBytes) !== bytes.length ||
    integer(stream.inFlightOperations) !== 0 ||
    array(stream.gaps).length ||
    (received && stream.endOfInputObserved !== true)
  )
    throw new Error("Incomplete wire capture");
  return decodeFrames(bytes);
}

export function decodeFrames(bytes: Buffer): ObjectValue[] {
  const result: ObjectValue[] = [];
  let offset = 0;
  while (offset < bytes.length) {
    const end = bytes.indexOf("\r\n\r\n", offset);
    if (end < offset || end - offset > 8192) throw new Error("Invalid header");
    const header = bytes.subarray(offset, end).toString("ascii");
    const lengths = header
      .split("\r\n")
      .filter((line) => /^content-length:/i.test(line));
    if (
      lengths.length !== 1 ||
      !/^content-length:\s*(0|[1-9][0-9]*)\s*$/i.test(lengths[0])
    )
      throw new Error("Invalid length");
    const length = Number(lengths[0].split(":")[1].trim()),
      start = end + 4;
    if (!Number.isSafeInteger(length) || length > bytes.length - start)
      throw new Error("Incomplete frame");
    const text = new TextDecoder("utf-8", { fatal: true }).decode(
      bytes.subarray(start, start + length),
    );
    result.push(object(JSON.parse(text)));
    if (result.length > 100000) throw new Error("Too many frames");
    offset = start + length;
  }
  return result;
}

export function decode(
  data: unknown,
  source: string,
  types: string[],
  modifiers: string[],
): { data: number[]; tokens: unknown[] } {
  const values = array(data).map(integer);
  if (values.length % 5) throw new Error("Invalid token data");
  const lines = source.split(/\r\n|\n|\r/);
  let line = 0,
    start = 0,
    lastEnd = 0;
  const tokens: unknown[] = [];
  for (let i = 0; i < values.length; i += 5) {
    const [deltaLine, deltaStart, length, type, bits] = values.slice(i, i + 5);
    line += deltaLine;
    start = deltaLine ? deltaStart : start + deltaStart;
    const end = start + length;
    if (
      !Number.isSafeInteger(line) ||
      !Number.isSafeInteger(end) ||
      !length ||
      line >= lines.length ||
      end > lines[line].length ||
      (!deltaLine && start < lastEnd) ||
      type >= types.length ||
      bits > 0x7fffffff ||
      Math.floor(bits / 2 ** modifiers.length) !== 0
    )
      throw new Error("Invalid token span");
    const splits = (offset: number): boolean =>
      offset > 0 &&
      offset < lines[line].length &&
      /[\uD800-\uDBFF]/.test(lines[line][offset - 1]) &&
      /[\uDC00-\uDFFF]/.test(lines[line][offset]);
    if (splits(start) || splits(end)) throw new Error("Split UTF-16 surrogate");
    tokens.push({
      text: lines[line].slice(start, end),
      range: {
        start: { line, character: start },
        end: { line, character: end },
      },
      type: types[type],
      modifiers: modifiers.filter(
        (_, bit) => Math.floor(bits / 2 ** bit) % 2 === 1,
      ),
    });
    lastEnd = end;
  }
  return { data: values, tokens };
}

/** Checks internal consistency of a capture; parsing does not authenticate its origin. */
export function replay(
  input: unknown,
  fixtures: readonly Fixture[],
): {
  legend: { tokenTypes: string[]; tokenModifiers: string[] };
  files: Record<string, number[]>;
  commit: string;
  artifact: string;
} {
  const root = object(input);
  if (
    root.version !== 1 ||
    root.session !== "original" ||
    root.audited !== true
  )
    throw new Error("Unaudited capture");
  const evidence = object(root.evidence),
    launch = object(evidence.launch);
  const before = object(launch.before),
    after = object(launch.afterStart);
  const commit = string(object(before.expectedSource).commit),
    artifact = string(before.expectedDigest);
  if (!/^[0-9a-f]{40}$/.test(commit) || !/^[0-9a-f]{64}$/.test(artifact))
    throw new Error("Invalid identity");
  for (const stage of [before, after]) {
    if (stage.expectedDigest !== artifact || stage.observedDigest !== artifact)
      throw new Error("Digest mismatch");
    for (const key of ["expectedSource", "observedSource"]) {
      const source = object(stage[key]);
      if (source.commit !== commit || source.dirty !== false)
        throw new Error("Source mismatch");
    }
  }
  const build = object(object(evidence.runtimeFacts).build);
  if (build.commit !== commit || build.dirty !== false)
    throw new Error("Runtime mismatch");
  const capabilities = object(object(evidence.initialize).capabilities);
  if (
    capabilities.positionEncoding !== undefined &&
    capabilities.positionEncoding !== "utf-16"
  )
    throw new Error("Encoding");
  const provider = object(capabilities.semanticTokensProvider);
  if (provider.full !== true) throw new Error("Full tokens unavailable");
  const rawLegend = object(provider.legend);
  const legend = {
    tokenTypes: strings(rawLegend.tokenTypes),
    tokenModifiers: strings(rawLegend.tokenModifiers),
  };
  if (!legend.tokenTypes.length || legend.tokenModifiers.length > 31)
    throw new Error("Invalid legend size");
  const wire = object(root.wire);
  const sent = frames(wire.transmitted, false),
    received = frames(wire.received, true);
  const initializes = sent.filter((frame) => frame.method === "initialize");
  if (initializes.length !== 1) throw new Error("Missing initialize");
  const init = initializes[0];
  const initReplies = received.filter(
    (frame) => frame.id === init.id && frame.method === undefined,
  );
  if (
    initReplies.length !== 1 ||
    initReplies[0].jsonrpc !== "2.0" ||
    initReplies[0].error !== undefined
  )
    throw new Error("Invalid initialize response");
  const rawCaps = object(object(initReplies[0].result).capabilities);
  equal(rawCaps.semanticTokensProvider, capabilities.semanticTokensProvider);
  equal(rawCaps.positionEncoding, capabilities.positionEncoding);
  if (
    sent.filter((frame) => frame.method === "textDocument/semanticTokens/full")
      .length !== array(evidence.bindings).length
  )
    throw new Error("Unbound request");
  if (sent.some((frame) => frame.method === "textDocument/didChange"))
    throw new Error("Original capture contains changes");
  const observations = array(root.observations),
    samples = array(root.samples),
    bindings = array(evidence.bindings);
  if (
    !fixtures.length ||
    observations.length !== fixtures.length ||
    samples.length !== fixtures.length * 3 ||
    bindings.length !== samples.length ||
    new Set(fixtures.map((f) => f.id)).size !== fixtures.length
  )
    throw new Error("Invalid counts");
  const files: Record<string, number[]> = Object.create(null);
  const ids = new Set<unknown>();
  let previousOutgoing = -1;
  let previousResponse = -1;
  for (const value of bindings) {
    const binding = object(value);
    const outgoing = integer(binding.outgoingIndex);
    const response = integer(binding.responseIndex);
    if (outgoing <= previousOutgoing || response <= previousResponse)
      throw new Error("Invalid binding order");
    previousOutgoing = outgoing;
    previousResponse = response;
  }
  for (const fixture of fixtures) {
    if (!/^[A-Za-z0-9_-]+$/.test(fixture.id))
      throw new Error("Invalid fixture ID");
    const matching = observations
      .map(object)
      .filter((o) => o.case === fixture.id);
    if (matching.length !== 1) throw new Error("Missing observation");
    const observation = matching[0],
      indexes = [
        observation.first,
        observation.settled,
        observation.confirmation,
      ].map(integer);
    if (indexes[1] !== indexes[0] + 1 || indexes[2] !== indexes[1] + 1)
      throw new Error("Invalid sample indexes");
    let settled: number[] = [];
    for (const [position, index] of indexes.entries()) {
      const sample = object(samples[index]),
        request = object(sample.request),
        binding = object(bindings[index]);
      const id = binding.requestId;
      const outgoing = object(sent[integer(binding.outgoingIndex)]);
      const response = object(received[integer(binding.responseIndex)]);
      if (
        outgoing.jsonrpc !== "2.0" ||
        outgoing.method !== "textDocument/semanticTokens/full" ||
        outgoing.id !== id ||
        object(object(outgoing.params).textDocument).uri !== request.uri ||
        response.jsonrpc !== "2.0" ||
        response.id !== id ||
        response.method !== undefined ||
        response.error !== undefined ||
        sent.filter((frame) => frame.method !== undefined && frame.id === id)
          .length !== 1 ||
        received.filter(
          (frame) => frame.method === undefined && frame.id === id,
        ).length !== 1
      )
        throw new Error("Wire binding mismatch");
      equal(response.result, binding.result);
      const prior = sent.slice(0, integer(binding.outgoingIndex));
      const opens = prior.filter(
        (frame) =>
          frame.method === "textDocument/didOpen" &&
          object(object(frame.params).textDocument).uri === request.uri,
      );
      const closes = prior.filter(
        (frame) =>
          frame.method === "textDocument/didClose" &&
          object(object(frame.params).textDocument).uri === request.uri,
      );
      if (opens.length !== 1 || closes.length !== 0)
        throw new Error("Invalid open lifecycle");
      const document = object(object(opens[0].params).textDocument);
      if (
        document.languageId !== "groovy" ||
        document.text !== fixture.source ||
        document.version !== 1
      )
        throw new Error("Open source mismatch");
      if ((typeof id !== "string" && !Number.isSafeInteger(id)) || ids.has(id))
        throw new Error("Invalid request ID");
      ids.add(id);
      if (
        request.sourceHash !== sha(fixture.source) ||
        binding.sourceHash !== request.sourceHash ||
        request.uri !== binding.uri ||
        request.generation !== 1 ||
        binding.generation !== 1 ||
        request.version !== 1 ||
        binding.clientVersion !== 1 ||
        !string(request.uri).endsWith("/" + fixture.id + ".groovy")
      )
        throw new Error("Snapshot mismatch");
      const result = object(binding.result);
      const decoded = decode(
        result.data,
        fixture.source,
        legend.tokenTypes,
        legend.tokenModifiers,
      );
      equal(sample.tokens, decoded.tokens);
      if (position === 1) {
        if (!decoded.data.length) throw new Error("Empty settled tokens");
        settled = decoded.data;
      }
      if (position === 2) equal(decoded.data, settled);
    }
    files[fixture.id] = settled;
  }
  return { legend, files, commit, artifact };
}
