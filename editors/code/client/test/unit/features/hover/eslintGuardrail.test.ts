// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as path from "path";
import { ESLint } from "eslint";

const editorsCodeRoot = path.resolve(__dirname, "../../../../..");

describe("ESLint MarkdownString.isTrusted mechanical guardrail", function () {
  // ESLint loads parser configuration on first invocation.
  this.timeout(15000);

  let eslint: ESLint;

  before(() => {
    // Load the real eslint.config.mjs (keeping all file matchers and
    // no-restricted-syntax rules intact) while disabling TypeScript's stateful
    // on-disk WatchProgram so lintText() always parses the virtual snippet text
    // rather than colliding with the real on-disk hoverTrust.ts file.
    eslint = new ESLint({
      cwd: editorsCodeRoot,
      overrideConfigFile: path.join(editorsCodeRoot, "eslint.config.mjs"),
      overrideConfig: [
        {
          files: ["client/src/**/*.ts"],
          languageOptions: {
            parserOptions: {
              project: false,
            },
          },
        },
      ],
    });
  });

  async function lintSnippet(code: string, relativeFilePath: string) {
    const filePath = path.join(editorsCodeRoot, relativeFilePath);
    const [result] = await eslint.lintText(code, { filePath });
    assert.strictEqual(
      result.fatalErrorCount,
      0,
      `Unexpected ESLint parse error for ${relativeFilePath}: ${JSON.stringify(result.messages)}`,
    );
    return result.messages.filter((m) => m.ruleId === "no-restricted-syntax");
  }

  // Cleanly typed declaration initialized with literal `false` produces zero
  // violations on line 1, ensuring every test asserts the exact offending line.
  const CLEAN_MD_DECL =
    "const md: { isTrusted: boolean | { enabledCommands: string[] } } = { isTrusted: false };";

  describe("forbidden bypasses outside hoverTrust.ts", () => {
    const targetFile = "client/src/commands/constants.ts";
    const forbiddenCases: Array<{
      name: string;
      code: string;
      expectedLine: number;
    }> = [
      {
        name: "dot assignment .isTrusted = true",
        code: `${CLEAN_MD_DECL}\nmd.isTrusted = true;\nexport { md };\n`,
        expectedLine: 2,
      },
      {
        name: "bracket assignment ['isTrusted'] = true",
        code: `const md: Record<string, unknown> = {};\nmd["isTrusted"] = true;\nexport { md };\n`,
        expectedLine: 2,
      },
      {
        name: "template-literal computed key [`isTrusted`] = true",
        code: "const md: Record<string, unknown> = {};\nmd[`isTrusted`] = true;\nexport { md };\n",
        expectedLine: 2,
      },
      {
        name: "dynamic variable assignment md.isTrusted = t",
        code: `${CLEAN_MD_DECL}\nconst t = true;\nmd.isTrusted = t;\nexport { md };\n`,
        expectedLine: 3,
      },
      {
        name: "type-asserted assignment md.isTrusted = true as boolean",
        code: `${CLEAN_MD_DECL}\nmd.isTrusted = true as boolean;\nexport { md };\n`,
        expectedLine: 2,
      },
      {
        name: "boolean coercion assignment md.isTrusted = !0",
        code: `${CLEAN_MD_DECL}\nmd.isTrusted = !0;\nexport { md };\n`,
        expectedLine: 2,
      },
      {
        name: "object literal { isTrusted: true }",
        code: `export const bad = { isTrusted: true };\n`,
        expectedLine: 1,
      },
      {
        name: "Object.assign(md, { isTrusted: t })",
        code: `const t = true;\nconst md = {};\nObject.assign(md, { isTrusted: t });\nexport { md };\n`,
        expectedLine: 3,
      },
      {
        name: "shorthand property { isTrusted }",
        code: `const isTrusted = true;\nexport const bad = { isTrusted };\n`,
        expectedLine: 2,
      },
      {
        name: 'Object.defineProperty(md, "isTrusted", { value: true })',
        code: `const md = {};\nObject.defineProperty(md, "isTrusted", { value: true });\nexport { md };\n`,
        expectedLine: 2,
      },
      {
        name: 'Reflect.set(md, "isTrusted", true)',
        code: `const md = {};\nReflect.set(md, "isTrusted", true);\nexport { md };\n`,
        expectedLine: 2,
      },
      {
        name: "enabledCommands object assignment outside hoverTrust.ts",
        code: `${CLEAN_MD_DECL}\nmd.isTrusted = { enabledCommands: ["gvy.navigateToLocation"] };\nexport { md };\n`,
        expectedLine: 2,
      },
      {
        name: 'Object.defineProperty(md, "enabledCommands", ...)',
        code: `const obj = {};\nObject.defineProperty(obj, "enabledCommands", { value: ["vscode.open"] });\nexport { obj };\n`,
        expectedLine: 2,
      },
    ];

    for (const tc of forbiddenCases) {
      it(`flags ${tc.name} on line ${tc.expectedLine}`, async () => {
        const messages = await lintSnippet(tc.code, targetFile);
        assert.ok(
          messages.length > 0,
          `Expected ESLint to flag ${tc.name} in ${targetFile}`,
        );
        assert.ok(
          messages.every((m) => m.line === tc.expectedLine),
          `Expected violations exclusively on line ${tc.expectedLine}, got lines ${messages.map((m) => m.line).join(", ")}`,
        );
      });
    }
  });

  describe("strict restrictions inside hoverTrust.ts", () => {
    const hoverTrustFile = "client/src/features/hover/hoverTrust.ts";
    const forbiddenInside: Array<{
      name: string;
      code: string;
      expectedLine: number;
    }> = [
      {
        name: ".isTrusted = true",
        code: `${CLEAN_MD_DECL}\nmd.isTrusted = true;\nexport { md };\n`,
        expectedLine: 2,
      },
      {
        name: "dynamic variable md.isTrusted = t",
        code: `${CLEAN_MD_DECL}\nconst t = true;\nmd.isTrusted = t;\nexport { md };\n`,
        expectedLine: 3,
      },
      {
        name: "type-asserted md.isTrusted = true as boolean",
        code: `${CLEAN_MD_DECL}\nmd.isTrusted = true as boolean;\nexport { md };\n`,
        expectedLine: 2,
      },
      {
        name: "coerced md.isTrusted = Boolean(1)",
        code: `${CLEAN_MD_DECL}\nmd.isTrusted = Boolean(1);\nexport { md };\n`,
        expectedLine: 2,
      },
      {
        name: 'Object.defineProperty(md, "isTrusted", { value: true })',
        code: `const md = {};\nObject.defineProperty(md, "isTrusted", { value: true });\nexport { md };\n`,
        expectedLine: 2,
      },
      {
        name: 'Reflect.set(md, "isTrusted", true)',
        code: `const md = {};\nReflect.set(md, "isTrusted", true);\nexport { md };\n`,
        expectedLine: 2,
      },
      {
        name: "template-literal computed key [`isTrusted`] = true",
        code: "const md: Record<string, unknown> = {};\nmd[`isTrusted`] = true;\nexport { md };\n",
        expectedLine: 2,
      },
    ];

    for (const tc of forbiddenInside) {
      it(`flags ${tc.name} even inside hoverTrust.ts on line ${tc.expectedLine}`, async () => {
        const messages = await lintSnippet(tc.code, hoverTrustFile);
        assert.ok(
          messages.length > 0,
          `Expected ESLint to flag ${tc.name} inside hoverTrust.ts`,
        );
        assert.ok(
          messages.every((m) => m.line === tc.expectedLine),
          `Expected violations exclusively on line ${tc.expectedLine}, got lines ${messages.map((m) => m.line).join(", ")}`,
        );
      });
    }

    it("permits valid false, object-form enabledCommands, and ternary forms inside hoverTrust.ts", async () => {
      const code = [
        CLEAN_MD_DECL,
        `const flag = false;`,
        `md.isTrusted = false;`,
        `md.isTrusted = { enabledCommands: [] };`,
        `md.isTrusted = flag ? false : { enabledCommands: [] };`,
        `export { md };`,
        "",
      ].join("\n");
      const messages = await lintSnippet(code, hoverTrustFile);
      assert.deepStrictEqual(messages, []);
    });
  });

  it("permits .isTrusted = false outside hoverTrust.ts", async () => {
    const messages = await lintSnippet(
      `${CLEAN_MD_DECL}\nmd.isTrusted = false;\nexport { md };\n`,
      "client/src/commands/constants.ts",
    );
    assert.deepStrictEqual(messages, []);
  });
});
