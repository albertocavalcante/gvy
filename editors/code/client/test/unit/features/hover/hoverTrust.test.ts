// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as sinon from "sinon";
import {
  ErrorCodes,
  LSPErrorCodes,
  ResponseError,
} from "vscode-languageserver-protocol";
import {
  ALLOWED_HOVER_COMMAND_IDS,
  BASE_HOVER_COMMAND_IDS,
  buildGroovyHoverClientCapabilities,
  buildTrustIsolatedHoverParts,
  convertGroovyHoverResponse,
  createHoverMiddleware,
  DEBUG_TEST_HOVER_COMMAND_ID,
  extractRawHoverContents,
  GROOVY_HOVER_METHOD,
  isAllowedCommandUri,
  isolateHoverTrust,
  MAX_HOVER_ACTION_LINKS,
  MAX_HOVER_SELECTION_CHARS,
  MAX_HOVER_SELECTION_LINES,
  readGroovyHoverServerCapabilities,
  resolveActiveHoverCommands,
  sanitizeActionBarMarkdown,
  SHOW_AST_HOVER_COMMAND_ID,
  validateHoverSelection,
  type HoverFeatureSettings,
  type MarkdownStringLike,
} from "../../../../src/features/hover/hoverTrust";

class FakeMarkdownString implements MarkdownStringLike {
  isTrusted?: boolean | { readonly enabledCommands: readonly string[] } = false;
  supportHtml = false;
  supportThemeIcons = false;
  constructor(public value: string) {}
}

class FakeRange {
  constructor(
    public startLine: number,
    public startCharacter: number,
    public endLine: number,
    public endCharacter: number,
  ) {}
}

class FakeHover {
  constructor(
    public contents: FakeMarkdownString[],
    public range?: FakeRange,
  ) {}
}

const fakeFactories = {
  createMarkdownString: (value: string) => new FakeMarkdownString(value),
  createRange: (
    startLine: number,
    startCharacter: number,
    endLine: number,
    endCharacter: number,
  ) => new FakeRange(startLine, startCharacter, endLine, endCharacter),
  createHover: (contents: FakeMarkdownString[], range?: FakeRange) =>
    new FakeHover(contents, range),
};

const REF_ACTION_URI =
  "command:gvy.findReferencesAtLocation?%7B%22uri%22%3A%22file%3A%2F%2F%2Fws%2FA.groovy%22%2C%22line%22%3A1%2C%22character%22%3A4%7D";
const IMPL_ACTION_URI =
  "command:gvy.findImplementationsAtLocation?%7B%22uri%22%3A%22file%3A%2F%2F%2Fws%2FA.groovy%22%2C%22line%22%3A1%2C%22character%22%3A4%7D";

describe("features/hover/hoverTrust", () => {
  describe("ALLOWED_HOVER_COMMAND_IDS", () => {
    it("is frozen and contains only vetted position-bound and safe hover commands", () => {
      assert.strictEqual(Object.isFrozen(ALLOWED_HOVER_COMMAND_IDS), true);
      assert.strictEqual(Object.isFrozen(BASE_HOVER_COMMAND_IDS), true);
      assert.ok(ALLOWED_HOVER_COMMAND_IDS.includes("gvy.navigateToLocation"));
      assert.ok(
        ALLOWED_HOVER_COMMAND_IDS.includes("gvy.navigateToTypeDefinition"),
      );
      assert.ok(
        ALLOWED_HOVER_COMMAND_IDS.includes("gvy.navigateToSuperMethod"),
      );
      assert.ok(
        ALLOWED_HOVER_COMMAND_IDS.includes("gvy.findImplementationsAtLocation"),
      );
      assert.ok(
        ALLOWED_HOVER_COMMAND_IDS.includes("gvy.findReferencesAtLocation"),
      );
      assert.ok(ALLOWED_HOVER_COMMAND_IDS.includes("groovy.showDocsPanel"));
      assert.ok(
        ALLOWED_HOVER_COMMAND_IDS.includes(DEBUG_TEST_HOVER_COMMAND_ID),
      );
      assert.ok(ALLOWED_HOVER_COMMAND_IDS.includes(SHOW_AST_HOVER_COMMAND_ID));

      for (const disallowed of [
        "editor.action.goToImplementation",
        "editor.action.referenceSearch.trigger",
        "vscode.open",
        "vscode.openFolder",
        "workbench.action.terminal.sendSequence",
        "workbench.action.tasks.runTask",
      ]) {
        assert.ok(
          !(ALLOWED_HOVER_COMMAND_IDS as readonly string[]).includes(
            disallowed,
          ),
          `command ${disallowed} must not be allowlisted`,
        );
      }
    });

    it("gates all 6 per-action toggles plus testDebugSupported", () => {
      const defaults = resolveActiveHoverCommands();
      assert.ok(!defaults.includes(SHOW_AST_HOVER_COMMAND_ID));
      assert.ok(!defaults.includes(DEBUG_TEST_HOVER_COMMAND_ID));
      assert.ok(defaults.includes("gvy.navigateToLocation"));
      assert.ok(defaults.includes("gvy.findImplementationsAtLocation"));
      assert.ok(defaults.includes("gvy.findReferencesAtLocation"));
      assert.ok(defaults.includes("groovy.showDocsPanel"));
      assert.ok(defaults.includes("groovy.test.run"));

      const withDebug = resolveActiveHoverCommands({
        testDebugSupported: true,
      });
      assert.ok(withDebug.includes(DEBUG_TEST_HOVER_COMMAND_ID));

      const debugBlockedWhenRunDisabled = resolveActiveHoverCommands({
        runActionsEnabled: false,
        testDebugSupported: true,
      });
      assert.ok(
        !debugBlockedWhenRunDisabled.includes(DEBUG_TEST_HOVER_COMMAND_ID),
      );
      assert.ok(!debugBlockedWhenRunDisabled.includes("groovy.test.run"));
      assert.ok(!debugBlockedWhenRunDisabled.includes("groovy.runFile"));

      const withAst = resolveActiveHoverCommands({ showAstEnabled: true });
      assert.ok(withAst.includes(SHOW_AST_HOVER_COMMAND_ID));

      const noImpl = resolveActiveHoverCommands({
        implementationsEnabled: false,
      });
      assert.ok(!noImpl.includes("gvy.findImplementationsAtLocation"));

      const noRefs = resolveActiveHoverCommands({ referencesEnabled: false });
      assert.ok(!noRefs.includes("gvy.findReferencesAtLocation"));

      // gotoTypeDef and superMethod are enforced independently via dedicated commands.
      const withoutGotoTypeDef = resolveActiveHoverCommands({
        gotoTypeDefEnabled: false,
        superMethodEnabled: true,
      });
      assert.ok(!withoutGotoTypeDef.includes("gvy.navigateToTypeDefinition"));
      assert.ok(!withoutGotoTypeDef.includes("gvy.navigateToLocation"));
      assert.ok(withoutGotoTypeDef.includes("gvy.navigateToSuperMethod"));

      const withoutSuperMethod = resolveActiveHoverCommands({
        gotoTypeDefEnabled: true,
        superMethodEnabled: false,
      });
      assert.ok(!withoutSuperMethod.includes("gvy.navigateToSuperMethod"));
      assert.ok(!withoutSuperMethod.includes("gvy.navigateToLocation"));
      assert.ok(withoutSuperMethod.includes("gvy.navigateToTypeDefinition"));

      assert.ok(
        !resolveActiveHoverCommands({
          gotoTypeDefEnabled: false,
          superMethodEnabled: false,
        }).includes("gvy.navigateToLocation"),
      );

      assert.deepStrictEqual(
        resolveActiveHoverCommands({ actionsEnabled: false }),
        [],
      );
    });

    it("allows groovy.showDocsPanel in Part 3 when actions are enabled and blocks it when actions are disabled", () => {
      const docsLink =
        "[$(book) Full Docs](command:groovy.showDocsPanel?%7B%22uri%22%3A%22file%3A%2F%2F%2Fws%2FA.groovy%22%2C%22line%22%3A3%2C%22character%22%3A8%7D)";
      const enabledParts = buildTrustIsolatedHoverParts(
        {
          header: "```groovy\nString greet()\n```",
          actions: docsLink,
        },
        {
          actionsEnabled: true,
          createMarkdownString: (v) => new FakeMarkdownString(v),
        },
      );
      assert.strictEqual(enabledParts.length, 2);
      assert.strictEqual(enabledParts[1].value, docsLink);
      assert.ok(
        typeof enabledParts[1].isTrusted === "object" &&
          enabledParts[1].isTrusted !== null &&
          enabledParts[1].isTrusted.enabledCommands.includes(
            "groovy.showDocsPanel",
          ),
      );

      const disabledParts = buildTrustIsolatedHoverParts(
        {
          header: "```groovy\nString greet()\n```",
          actions: docsLink,
        },
        {
          actionsEnabled: false,
          createMarkdownString: (v) => new FakeMarkdownString(v),
        },
      );
      assert.strictEqual(disabledParts.length, 1);
      assert.strictEqual(
        resolveActiveHoverCommands({ actionsEnabled: false }).includes(
          "groovy.showDocsPanel",
        ),
        false,
      );
    });
  });

  describe("buildTrustIsolatedHoverParts", () => {
    it("enforces strict 3-part trust isolation invariants and preserves action tooltips", () => {
      const parts = buildTrustIsolatedHoverParts(
        {
          header:
            '<span style="color:var(--vscode-descriptionForeground);">com.example</span>\n```groovy\nString greet(String name)\n```',
          docs: "Returns a greeting for the given user.",
          actions: `[$(references) References](${REF_ACTION_URI} "Find all references") | [$(go-to-file) Type](command:gvy.navigateToLocation?%7B%22uri%22%3A%22file%3A%2F%2F%2Fws%2FA.groovy%22%7D "Open type definition")`,
        },
        { createMarkdownString: (v) => new FakeMarkdownString(v) },
      );

      assert.strictEqual(parts.length, 3);

      // Part 1: colored header/signature only; zero commands allowed, no raw HTML.
      assert.deepStrictEqual(parts[0].isTrusted, { enabledCommands: [] });
      assert.strictEqual(parts[0].supportHtml, false);
      assert.strictEqual(parts[0].supportThemeIcons, false);

      // Part 2: untrusted docs; strictly untrusted, no HTML, no theme icons.
      assert.strictEqual(parts[1].isTrusted, false);
      assert.strictEqual(parts[1].supportHtml, false);
      assert.strictEqual(parts[1].supportThemeIcons, false);

      // Part 3: action bar; strictly allowlisted commands, tooltips preserved, no HTML, codicons enabled.
      assert.deepStrictEqual(parts[2].isTrusted, {
        enabledCommands: [...BASE_HOVER_COMMAND_IDS],
      });
      assert.strictEqual(parts[2].supportHtml, false);
      assert.strictEqual(parts[2].supportThemeIcons, true);
      assert.strictEqual(
        parts[2].value,
        `[$(references) References](${REF_ACTION_URI} "Find all references") | [$(go-to-file) Type](command:gvy.navigateToLocation?%7B%22uri%22%3A%22file%3A%2F%2F%2Fws%2FA.groovy%22%7D "Open type definition")`,
      );
    });

    it("keeps Part 1 isTrusted = false when themeColors is disabled", () => {
      const parts = buildTrustIsolatedHoverParts(
        { header: "```groovy\nint x\n```" },
        { themeColors: false },
      );
      assert.strictEqual(parts.length, 1);
      assert.strictEqual(parts[0].isTrusted, false);
      assert.strictEqual(parts[0].supportHtml, false);
      assert.strictEqual(parts[0].supportThemeIcons, false);
    });

    it("omits empty or blank parts cleanly so single-part hovers have zero extra dividers", () => {
      const headerOnly = buildTrustIsolatedHoverParts({
        header: "```groovy\nint x\n```",
        docs: "   \n  ",
        actions: "",
      });
      assert.strictEqual(headerOnly.length, 1);
      assert.deepStrictEqual(headerOnly[0].isTrusted, { enabledCommands: [] });

      const headerAndActions = buildTrustIsolatedHoverParts({
        header: "```groovy\nint x\n```",
        docs: null,
        actions: `[$(references) References](${REF_ACTION_URI})`,
      });
      assert.strictEqual(headerAndActions.length, 2);
      assert.deepStrictEqual(headerAndActions[0].isTrusted, {
        enabledCommands: [],
      });
      assert.strictEqual(headerAndActions[1].supportThemeIcons, true);

      const empty = buildTrustIsolatedHoverParts({
        header: "",
        docs: "   ",
        actions: undefined,
      });
      assert.deepStrictEqual(empty, []);
    });

    it("omits Part 3 completely when actionsEnabled is false", () => {
      const parts = buildTrustIsolatedHoverParts(
        {
          header: "```groovy\nclass Foo\n```",
          docs: "Foo documentation.",
          actions: `[$(references) References](${REF_ACTION_URI})`,
        },
        { actionsEnabled: false },
      );
      assert.strictEqual(parts.length, 2);
      assert.strictEqual(parts[1].isTrusted, false);
    });
  });

  describe("adversarial XSS, command-injection, token-recombination, and DoS payloads", () => {
    const allowedSet = new Set<string>(BASE_HOVER_COMMAND_IDS);

    const maliciousActionPayloads = [
      "[pwn](command:workbench.action.terminal.sendSequence?%7B%22text%22%3A%22id%5Cn%22%7D)",
      "[pwn](command:vscode.open?%22file:///etc/passwd%22)",
      "<script>alert(1)</script>",
      "<img src=x onerror=alert(1)>",
      '<a href="command:vscode.open">pwn</a>',
      "[pwn](command%3Avscode.open)",
      "[pwn](command:vscode%2eopen)",
      "[pwn](command:gvy.navigateToLocation%23injected)",
      "[pwn](command:gvy.navigateToLocation#fragment)",
      "[pwn](CoMmAnD:vscode.open)",
      "[pwn](CoMmAnD:gvy.navigateToLocation)",
      "[pwn](COMMAND:groovy.test.run)",
      "[pwn](&#99;ommand:vscode.open)",
      "[pwn](<command:vscode.open>)",
      "[pwn](javascript:alert(1))",
      "[pwn](data:text/html,<script>alert(1)</script>)",
      "[pwn](https://attacker.example/steal)",
      "[pwn][ref]\n[ref]: command:vscode.open?%22file:///etc/passwd%22",
      "[$(symbol-structure) Show AST](command:groovy.ast.show)",
      "[$(debug) Debug](command:groovy.test.debug)",
      // Caret-bound bare editor actions are no longer allowlisted
      "[Refs](command:editor.action.referenceSearch.trigger)",
      "[Impl](command:editor.action.goToImplementation)",
      // Token-recombination smuggling attempts
      "[Click][x](bad)(https\\://evil.example)",
      "[pwn][x](bad)(&#104;ttps://evil.example)",
      "[Click][x](command:vscode.open)(https://evil.example)",
      // Unbalanced parens in angle-bracket destination & disallowed chars in query
      "[pwn](<command:gvy.navigateToLocation?((>)",
      "[pwn](command:gvy.navigateToLocation?a|b)",
      "[pwn](command:gvy.navigateToLocation?a·b)",
      '[pwn](command:gvy.navigateToLocation?{"uri":"file:///ws/A.groovy"})',
    ];

    for (const payload of maliciousActionPayloads) {
      it(`rejects/discards malicious Part 3 payload: ${payload.slice(0, 60)}`, () => {
        const sanitized = sanitizeActionBarMarkdown(payload, allowedSet);
        assert.strictEqual(sanitized, "");
      });
    }

    it("caps Part 3 action links at MAX_HOVER_ACTION_LINKS (5)", () => {
      const eightLinks = Array.from(
        { length: 8 },
        (_, i) => `[Ref ${i}](${REF_ACTION_URI} "Tooltip ${i}")`,
      ).join(" · ");
      const sanitized = sanitizeActionBarMarkdown(eightLinks, allowedSet);
      const emitted = sanitized.split(" · ");
      assert.strictEqual(emitted.length, MAX_HOVER_ACTION_LINKS);
      assert.strictEqual(emitted[0], `[Ref 0](${REF_ACTION_URI} "Tooltip 0")`);
      assert.strictEqual(emitted[4], `[Ref 4](${REF_ACTION_URI} "Tooltip 4")`);
    });

    it("sanitizes nested HTML tags like <<script>script> and quotes inside action labels and tooltips", () => {
      const raw = `[$(references) Refs](${REF_ACTION_URI} "Find <b>refs</b> 'now'")`;
      const sanitized = sanitizeActionBarMarkdown(raw, allowedSet);
      assert.strictEqual(
        sanitized,
        `[$(references) Refs](${REF_ACTION_URI} "Find refs now")`,
      );

      const nested = `[<<script>script>Refs<</script>/script>](${REF_ACTION_URI} "<<script>script>alert(1)<</script>/script>")`;
      const sanitizedNested = sanitizeActionBarMarkdown(nested, allowedSet);
      assert.strictEqual(sanitizedNested.includes("<script"), false);
      assert.strictEqual(sanitizedNested.includes("<"), false);
      assert.strictEqual(sanitizedNested.includes(">"), false);
      assert.strictEqual(
        sanitizedNested,
        `[Refs](${REF_ACTION_URI} "alert(1)")`,
      );
    });

    it("completes in strictly linear O(N) time on adversarial 50k inputs", () => {
      const inputs = [
        "[".repeat(50_000),
        "[a](".repeat(50_000),
        "[a](<".repeat(50_000),
        '[a](command:gvy.navigateToLocation "'.repeat(20_000),
      ];
      const start = Date.now();
      for (const input of inputs) {
        assert.strictEqual(sanitizeActionBarMarkdown(input, allowedSet), "");
      }
      const elapsedMs = Date.now() - start;
      assert.ok(
        elapsedMs < 50,
        `Expected O(N) sanitizer to finish in < 50ms, took ${elapsedMs}ms`,
      );
    });

    it("preserves valid allowlisted links while discarding surrounding text and malicious links", () => {
      const valid = `[$(references) References](${REF_ACTION_URI} "Find references")`;
      const mixed = `untrusted prefix ${valid} · [pwn](command:workbench.action.terminal.sendSequence?%7B%22text%22%3A%22id%5Cn%22%7D) · <script>alert(1)</script> · [Click][x](bad)(https\\://evil.example)`;

      const parts = buildTrustIsolatedHoverParts({
        header: "```groovy\nvoid run()\n```",
        docs: "Docs with [pwn](command:vscode.open) and <script>alert(1)</script>",
        actions: mixed,
      });

      assert.strictEqual(parts.length, 3);
      assert.deepStrictEqual(parts[0].isTrusted, { enabledCommands: [] });
      assert.strictEqual(parts[1].isTrusted, false);
      assert.strictEqual(parts[1].supportHtml, false);
      assert.strictEqual(parts[2].value, valid);
      assert.strictEqual(parts[2].supportHtml, false);
      assert.deepStrictEqual(parts[2].isTrusted, {
        enabledCommands: [...BASE_HOVER_COMMAND_IDS],
      });
    });

    it("allows groovy.ast.show in Part 3 only when showAstEnabled is true", () => {
      const astAction =
        '[$(symbol-structure) Show AST](command:groovy.ast.show "Inspect AST")';

      const blocked = buildTrustIsolatedHoverParts({
        header: "```groovy\nclass A\n```",
        actions: astAction,
      });
      assert.strictEqual(blocked.length, 1);

      const allowed = buildTrustIsolatedHoverParts(
        {
          header: "```groovy\nclass A\n```",
          actions: astAction,
        },
        { showAstEnabled: true },
      );
      assert.strictEqual(allowed.length, 2);
      assert.strictEqual(allowed[1].value, astAction);
      assert.ok(
        typeof allowed[1].isTrusted === "object" &&
          allowed[1].isTrusted.enabledCommands.includes("groovy.ast.show"),
      );
    });

    it("validates command URIs strictly via isAllowedCommandUri", () => {
      assert.strictEqual(
        isAllowedCommandUri(
          "command:gvy.navigateToLocation?%7B%22uri%22%3A%22file%3A%2F%2F%2Fws%2FA.groovy%22%7D",
          allowedSet,
        ),
        true,
      );
      assert.strictEqual(
        isAllowedCommandUri(IMPL_ACTION_URI, allowedSet),
        true,
      );
      assert.strictEqual(
        isAllowedCommandUri("command:vscode.open", allowedSet),
        false,
      );
      assert.strictEqual(
        isAllowedCommandUri("CoMmAnD:gvy.navigateToLocation", allowedSet),
        false,
      );
      assert.strictEqual(
        isAllowedCommandUri("command:gvy.navigateToLocation?a(b)", allowedSet),
        false,
      );
      assert.strictEqual(
        isAllowedCommandUri("command:gvy.navigateToLocation?a|b", allowedSet),
        false,
      );
      assert.strictEqual(
        isAllowedCommandUri("command:gvy.navigateToLocation?%ZZ", allowedSet),
        false,
      );
      assert.strictEqual(
        isAllowedCommandUri("command:gvy.navigateToLocation&x=1", allowedSet),
        false,
      );
    });
  });

  describe("dynamic fencing and plaintext escaping", () => {
    it("uses dynamic 4+ backtick fences and sanitizes fence languages", () => {
      const [fenced] = extractRawHoverContents({
        language: "groovy",
        value: 'def md = """\n```java\nint x\n```\n"""',
      });
      assert.ok(fenced.startsWith("````groovy\n"));
      assert.ok(fenced.endsWith("\n````"));

      const [badLang] = extractRawHoverContents({
        language: "groovy\n[pwn](command:vscode.open)",
        value: "int x",
      });
      assert.strictEqual(badLang, "```\nint x\n```");
    });

    it("escapes Markdown special characters for MarkupKind.PlainText", () => {
      const [escaped] = extractRawHoverContents({
        kind: "plaintext",
        value: "Map<String, List<int>> [click](command:vscode.open)",
      });
      assert.ok(!escaped.includes("[click](command:vscode.open)"));
      assert.ok(escaped.includes("\\[click\\]"));
      assert.ok(escaped.includes("\\<String"));
    });
  });

  describe("validateHoverSelection", () => {
    it("accepts single-line and boundary 3-line / 200-char selections", () => {
      assert.deepStrictEqual(validateHoverSelection("a + b", 0, 0, true), {
        valid: true,
      });

      const exactly200 = `${"a".repeat(66)}\n${"b".repeat(66)}\n${"c".repeat(66)}`;
      assert.strictEqual(exactly200.length, MAX_HOVER_SELECTION_CHARS);
      assert.deepStrictEqual(
        validateHoverSelection(
          exactly200,
          10,
          10 + MAX_HOVER_SELECTION_LINES - 1,
          true,
        ),
        { valid: true },
      );
    });

    it("rejects negative/inverted line ranges, > 3 lines, > 200 chars, empty, blank, or outside cursor", () => {
      assert.deepStrictEqual(validateHoverSelection("a", -1, 0, true), {
        valid: false,
        reason: "invalid-range",
      });
      assert.deepStrictEqual(validateHoverSelection("a", 5, 2, true), {
        valid: false,
        reason: "invalid-range",
      });
      assert.deepStrictEqual(validateHoverSelection("", 0, 0, true), {
        valid: false,
        reason: "empty",
      });
      assert.deepStrictEqual(validateHoverSelection("   \n\t ", 0, 1, true), {
        valid: false,
        reason: "blank",
      });
      assert.deepStrictEqual(validateHoverSelection("a + b", 0, 0, false), {
        valid: false,
        reason: "outside",
      });
      assert.deepStrictEqual(validateHoverSelection("a\nb\nc\nd", 0, 3, true), {
        valid: false,
        reason: "too-many-lines",
      });
      assert.deepStrictEqual(
        validateHoverSelection(
          "x".repeat(MAX_HOVER_SELECTION_CHARS + 1),
          0,
          0,
          true,
        ),
        { valid: false, reason: "too-long" },
      );
    });
  });

  describe("capabilities, slot mapping, and provideHover middleware", () => {
    const defaultSettings: HoverFeatureSettings = {
      enabled: true,
      themeColors: true,
      selectionRange: true,
      actionsEnabled: true,
      runActionsEnabled: true,
      testDebugSupported: false,
      gotoTypeDefEnabled: true,
      superMethodEnabled: true,
      implementationsEnabled: true,
      referencesEnabled: true,
      showAstEnabled: false,
    };

    it("returns null without calling groovy/hover or next when groovy.hover.enabled is false", async () => {
      const sendRequest = sinon.stub().resolves(null);
      const next = sinon.stub().resolves(null);
      const middleware = createHoverMiddleware({
        getClient: () => ({
          initializeResult: {
            capabilities: {
              experimental: { groovyHover: { rangeHover: true } },
            },
          },
          sendRequest,
        }),
        getHoverSettings: () => ({ ...defaultSettings, enabled: false }),
        getActiveTextEditor: () => undefined,
        factories: fakeFactories as never,
      });
      const result = await middleware(
        { uri: { toString: () => "file:///ws/A.groovy" } } as never,
        { line: 0, character: 0 } as never,
        { isCancellationRequested: false } as never,
        next as never,
      );
      assert.strictEqual(result, null);
      assert.ok(sendRequest.notCalled);
      assert.ok(next.notCalled);
    });

    it("advertises static experimental.groovyHover client capabilities and reads server capabilities", () => {
      const clientCaps = buildGroovyHoverClientCapabilities();
      assert.strictEqual(clientCaps.trustIsolatedParts, true);
      assert.strictEqual(clientCaps.themeColors, true);
      assert.strictEqual(clientCaps.rangeHover, true);
      assert.strictEqual(clientCaps.actions, true);
      assert.deepStrictEqual(
        clientCaps.allowedActionCommands,
        ALLOWED_HOVER_COMMAND_IDS,
      );

      assert.deepStrictEqual(readGroovyHoverServerCapabilities(undefined), {
        rangeHover: false,
        trustIsolatedParts: false,
      });
      assert.deepStrictEqual(
        readGroovyHoverServerCapabilities({
          capabilities: {
            experimental: {
              groovyHover: { rangeHover: true, trustIsolatedParts: true },
            },
          },
        }),
        { rangeHover: true, trustIsolatedParts: true },
      );
    });

    it("keeps structured groovy/hover responses strictly untrusted and omits actions when trustIsolatedParts is false", () => {
      const hover = convertGroovyHoverResponse(
        {
          header: "```groovy\nList<String>\n```",
          docs: "Inferred expression type",
          actions: `[$(references) References](${REF_ACTION_URI} "Find refs")`,
        },
        {
          trustIsolatedParts: false,
          themeColors: true,
          actionsEnabled: true,
        },
        fakeFactories,
      );

      assert.ok(hover);
      assert.strictEqual(hover.contents.length, 2);
      for (const part of hover.contents) {
        assert.strictEqual(part.isTrusted, false);
        assert.strictEqual(part.supportHtml, false);
        assert.strictEqual(part.supportThemeIcons, false);
      }
      assert.strictEqual(
        hover.contents.some((p) => p.value.includes("findReferences")),
        false,
      );
    });

    it("maps 1-part, 2-part, 3-part, and drops extra 4th slot when trustIsolatedParts is true", () => {
      // 1-part header-only hover on undocumented symbol keeps Part 1 theme colors
      const single = isolateHoverTrust(
        new FakeHover([
          new FakeMarkdownString(
            '<span style="color:var(--vscode-descriptionForeground);">pkg</span>\n```groovy\nint x\n```',
          ),
        ]),
        { trustIsolatedParts: true, themeColors: true },
        fakeFactories,
      );
      assert.ok(single);
      assert.strictEqual(single.contents.length, 1);
      assert.deepStrictEqual(single.contents[0].isTrusted, {
        enabledCommands: [],
      });

      // 2-part [header, docs]
      const twoPart = isolateHoverTrust(
        new FakeHover([
          new FakeMarkdownString("```groovy\nint x\n```"),
          new FakeMarkdownString("Untrusted docs"),
        ]),
        { trustIsolatedParts: true, themeColors: true },
        fakeFactories,
      );
      assert.ok(twoPart);
      assert.strictEqual(twoPart.contents.length, 2);
      assert.deepStrictEqual(twoPart.contents[0].isTrusted, {
        enabledCommands: [],
      });
      assert.strictEqual(twoPart.contents[1].isTrusted, false);

      // 4-part array: index 3 must NEVER be promoted into trusted Part 3!
      const fourPart = isolateHoverTrust(
        new FakeHover([
          new FakeMarkdownString("```groovy\nvoid foo()\n```"),
          new FakeMarkdownString("Docs"),
          new FakeMarkdownString(`[Refs](${REF_ACTION_URI} "Refs")`),
          new FakeMarkdownString(
            '[Injected](command:gvy.navigateToLocation "Should be dropped")',
          ),
        ]),
        { trustIsolatedParts: true, themeColors: true, actionsEnabled: true },
        fakeFactories,
      );
      assert.ok(fourPart);
      assert.strictEqual(fourPart.contents.length, 3);
      assert.strictEqual(
        fourPart.contents[2].value,
        `[Refs](${REF_ACTION_URI} "Refs")`,
      );
      assert.strictEqual(
        fourPart.contents[2].value.includes("Injected"),
        false,
      );
    });

    it("keeps legacy single-part hover strictly untrusted (isTrusted = false)", () => {
      const legacyHover = new FakeHover([
        new FakeMarkdownString("```groovy\nString name\n```\n\n---\n\nDocs"),
      ]);
      const isolated = isolateHoverTrust(
        legacyHover,
        { trustIsolatedParts: false, themeColors: true },
        fakeFactories,
      );
      assert.ok(isolated);
      assert.strictEqual(isolated.contents.length, 1);
      assert.strictEqual(isolated.contents[0].isTrusted, false);
      assert.strictEqual(isolated.contents[0].supportHtml, false);
      assert.strictEqual(isolated.contents[0].supportThemeIcons, false);
    });

    it("does not allocate selection text when selection exceeds 3 lines, cursor is outside, or selection is in another document", async () => {
      const getText = sinon.stub().returns("huge text");
      const sendRequest = sinon.stub().resolves(null);
      const next = sinon.stub().resolves(null);

      // 1. > 3 lines: getText must NEVER be called
      const largeSelectionMiddleware = createHoverMiddleware({
        getClient: () => ({
          initializeResult: {
            capabilities: {
              experimental: { groovyHover: { rangeHover: true } },
            },
          },
          sendRequest,
        }),
        getHoverSettings: () => defaultSettings,
        getActiveTextEditor: () =>
          ({
            document: { uri: { toString: () => "file:///ws/A.groovy" } },
            selection: {
              isEmpty: false,
              start: { line: 0, character: 0 },
              end: { line: 500, character: 0 },
              contains: () => true,
            },
          }) as never,
        factories: fakeFactories as never,
      });
      await largeSelectionMiddleware(
        { uri: { toString: () => "file:///ws/A.groovy" }, getText } as never,
        { line: 10, character: 2 } as never,
        { isCancellationRequested: false } as never,
        next as never,
      );
      assert.ok(getText.notCalled);
      assert.ok(sendRequest.notCalled);
      assert.strictEqual(next.callCount, 1);

      // 2. Cursor outside active selection: getText must NEVER be called
      const outsideMiddleware = createHoverMiddleware({
        getClient: () => ({
          initializeResult: {
            capabilities: {
              experimental: { groovyHover: { rangeHover: true } },
            },
          },
          sendRequest,
        }),
        getHoverSettings: () => defaultSettings,
        getActiveTextEditor: () =>
          ({
            document: { uri: { toString: () => "file:///ws/A.groovy" } },
            selection: {
              isEmpty: false,
              start: { line: 0, character: 0 },
              end: { line: 0, character: 5 },
              contains: () => false,
            },
          }) as never,
        factories: fakeFactories as never,
      });
      await outsideMiddleware(
        { uri: { toString: () => "file:///ws/A.groovy" }, getText } as never,
        { line: 5, character: 0 } as never,
        { isCancellationRequested: false } as never,
        next as never,
      );
      assert.ok(getText.notCalled);
      assert.ok(sendRequest.notCalled);
      assert.strictEqual(next.callCount, 2);

      // 3. Active selection in a DIFFERENT document: must not call groovy/hover
      const differentDocMiddleware = createHoverMiddleware({
        getClient: () => ({
          initializeResult: {
            capabilities: {
              experimental: { groovyHover: { rangeHover: true } },
            },
          },
          sendRequest,
        }),
        getHoverSettings: () => defaultSettings,
        getActiveTextEditor: () =>
          ({
            document: { uri: { toString: () => "file:///ws/Other.groovy" } },
            selection: {
              isEmpty: false,
              start: { line: 0, character: 0 },
              end: { line: 0, character: 5 },
              contains: () => true,
            },
          }) as never,
        factories: fakeFactories as never,
      });
      await differentDocMiddleware(
        { uri: { toString: () => "file:///ws/A.groovy" }, getText } as never,
        { line: 0, character: 2 } as never,
        { isCancellationRequested: false } as never,
        next as never,
      );
      assert.ok(getText.notCalled);
      assert.ok(sendRequest.notCalled);
      assert.strictEqual(next.callCount, 3);
    });

    it("handles cancellation tokens, RequestCancelled, ContentModified, and groovy/hover null fallback silently", async () => {
      const next = sinon
        .stub()
        .resolves(
          new FakeHover([new FakeMarkdownString("```groovy\nint x\n```")]),
        );
      const doc = {
        uri: { toString: () => "file:///ws/A.groovy" },
        getText: () => "a + b",
      };
      const selection = {
        isEmpty: false,
        start: { line: 0, character: 0 },
        end: { line: 0, character: 5 },
        contains: () => true,
      };

      // Pre-cancelled token returns null immediately
      const preCancelled = createHoverMiddleware({
        getClient: () => undefined,
        getHoverSettings: () => defaultSettings,
        getActiveTextEditor: () => undefined,
        factories: fakeFactories as never,
      });
      assert.strictEqual(
        await preCancelled(
          doc as never,
          { line: 0, character: 1 } as never,
          { isCancellationRequested: true } as never,
          next as never,
        ),
        null,
      );
      assert.ok(next.notCalled);

      // RequestCancelled / ContentModified on groovy/hover returns null silently
      for (const code of [
        LSPErrorCodes.RequestCancelled,
        LSPErrorCodes.ContentModified,
        LSPErrorCodes.ServerCancelled,
      ]) {
        const cancelMiddleware = createHoverMiddleware({
          getClient: () => ({
            initializeResult: {
              capabilities: {
                experimental: { groovyHover: { rangeHover: true } },
              },
            },
            sendRequest: sinon
              .stub()
              .rejects(new ResponseError(code, "cancelled")),
          }),
          getHoverSettings: () => defaultSettings,
          getActiveTextEditor: () => ({ document: doc, selection }) as never,
          factories: fakeFactories as never,
        });
        const res = await cancelMiddleware(
          doc as never,
          { line: 0, character: 2 } as never,
          { isCancellationRequested: false } as never,
          next as never,
        );
        assert.strictEqual(res, null);
        assert.ok(next.notCalled);
      }

      // groovy/hover returning null for a non-expression selection falls back to next()
      const nullRangeMiddleware = createHoverMiddleware({
        getClient: () => ({
          initializeResult: {
            capabilities: {
              experimental: {
                groovyHover: { rangeHover: true, trustIsolatedParts: false },
              },
            },
          },
          sendRequest: sinon.stub().resolves(null),
        }),
        getHoverSettings: () => defaultSettings,
        getActiveTextEditor: () => ({ document: doc, selection }) as never,
        factories: fakeFactories as never,
      });
      const fallbackHover = (await nullRangeMiddleware(
        doc as never,
        { line: 0, character: 2 } as never,
        { isCancellationRequested: false } as never,
        next as never,
      )) as unknown as FakeHover;
      assert.ok(next.calledOnce);
      assert.ok(fallbackHover);
      assert.strictEqual(fallbackHover.contents[0].isTrusted, false);
    });

    it("routes valid short active selection to groovy/hover and falls back on MethodNotFound", async () => {
      const sendRequest = sinon.stub();
      sendRequest.onFirstCall().resolves({
        header: "```groovy\nList<String>\n```",
        docs: "Inferred expression type",
        actions: `[$(references) References](${REF_ACTION_URI} "Find refs") · [pwn](command:vscode.open)`,
        range: {
          start: { line: 1, character: 4 },
          end: { line: 1, character: 16 },
        },
      });
      sendRequest
        .onSecondCall()
        .rejects(new ResponseError(ErrorCodes.MethodNotFound, "Not found"));

      const next = sinon
        .stub()
        .resolves(
          new FakeHover([new FakeMarkdownString("```groovy\nint x\n```")]),
        );
      const doc = {
        uri: { toString: () => "file:///ws/A.groovy" },
        getText: () => "items.grep()",
      };
      const selection = {
        isEmpty: false,
        start: { line: 1, character: 4 },
        end: { line: 1, character: 16 },
        contains: () => true,
      };
      const middleware = createHoverMiddleware({
        getClient: () => ({
          initializeResult: {
            capabilities: {
              experimental: {
                groovyHover: { rangeHover: true, trustIsolatedParts: true },
              },
            },
          },
          sendRequest,
        }),
        getHoverSettings: () => defaultSettings,
        getActiveTextEditor: () => ({ document: doc, selection }) as never,
        factories: fakeFactories as never,
      });

      const result = (await middleware(
        doc as never,
        { line: 1, character: 8 } as never,
        { isCancellationRequested: false } as never,
        next as never,
      )) as unknown as FakeHover;
      assert.strictEqual(sendRequest.firstCall.args[0], GROOVY_HOVER_METHOD);
      assert.strictEqual(result.contents.length, 3);
      assert.strictEqual(
        result.contents[2].value,
        `[$(references) References](${REF_ACTION_URI} "Find refs")`,
      );

      // Second call gets MethodNotFound -> falls back to next()
      const fallback = (await middleware(
        doc as never,
        { line: 1, character: 8 } as never,
        { isCancellationRequested: false } as never,
        next as never,
      )) as unknown as FakeHover;
      assert.ok(next.calledOnce);
      assert.deepStrictEqual(fallback.contents[0].isTrusted, {
        enabledCommands: [],
      });
    });
  });
});
