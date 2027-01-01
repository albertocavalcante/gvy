// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import * as assert from "assert";
import * as path from "path";
import { ESLint } from "eslint";

const editorsCodeRoot = path.resolve(__dirname, "../../../../..");

describe("ESLint MarkdownString.isTrusted mechanical guardrail", function () {
  // ESLint loads typed parser configuration on first invocation.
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

  describe("forbidden bypasses outside hoverTrust.ts", () => {
    const targetFile = "client/src/commands/constants.ts";
    const forbiddenCases: Array<{ name: string; code: string }> = [
      {
        name: "dot assignment .isTrusted = true",
        code: `const md = { isTrusted: false as boolean };\nmd.isTrusted = true;\nexport { md };\n`,
      },
      {
        name: "bracket assignment ['isTrusted'] = true",
        code: `const md: Record<string, unknown> = {};\nmd["isTrusted"] = true;\nexport { md };\n`,
      },
      {
        name: "template-literal computed key [`isTrusted`] = true",
        code: "const md: Record<string, unknown> = {};\nmd[`isTrusted`] = true;\nexport { md };\n",
      },
      {
        name: "dynamic variable assignment md.isTrusted = t",
        code: `const t = true;\nconst md = { isTrusted: false as boolean };\nmd.isTrusted = t;\nexport { md };\n`,
      },
      {
        name: "type-asserted assignment md.isTrusted = true as boolean",
        code: `const md = { isTrusted: false as boolean };\nmd.isTrusted = true as boolean;\nexport { md };\n`,
      },
      {
        name: "boolean coercion assignment md.isTrusted = !0",
        code: `const md = { isTrusted: false as boolean };\nmd.isTrusted = !0;\nexport { md };\n`,
      },
      {
        name: "object literal { isTrusted: true }",
        code: `export const bad = { isTrusted: true };\n`,
      },
      {
        name: "Object.assign(md, { isTrusted: t })",
        code: `const t = true;\nconst md = {};\nObject.assign(md, { isTrusted: t });\nexport { md };\n`,
      },
      {
        name: "shorthand property { isTrusted }",
        code: `const isTrusted = true;\nexport const bad = { isTrusted };\n`,
      },
      {
        name: 'Object.defineProperty(md, "isTrusted", { value: true })',
        code: `const md = {};\nObject.defineProperty(md, "isTrusted", { value: true });\nexport { md };\n`,
      },
      {
        name: 'Reflect.set(md, "isTrusted", true)',
        code: `const md = {};\nReflect.set(md, "isTrusted", true);\nexport { md };\n`,
      },
      {
        name: "enabledCommands object assignment outside hoverTrust.ts",
        code: `const md: { isTrusted: boolean | { enabledCommands: string[] } } = { isTrusted: false };\nmd.isTrusted = { enabledCommands: ["gvy.navigateToLocation"] };\nexport { md };\n`,
      },
      {
        name: 'Object.defineProperty(md, "enabledCommands", ...)',
        code: `const obj = {};\nObject.defineProperty(obj, "enabledCommands", { value: ["vscode.open"] });\nexport { obj };\n`,
      },
    ];

    for (const tc of forbiddenCases) {
      it(`flags ${tc.name}`, async () => {
        const messages = await lintSnippet(tc.code, targetFile);
        assert.ok(
          messages.length > 0,
          `Expected ESLint to flag ${tc.name} in ${targetFile}`,
        );
      });
    }
  });

  describe("strict restrictions inside hoverTrust.ts", () => {
    const hoverTrustFile = "client/src/features/hover/hoverTrust.ts";
    const forbiddenInside: Array<{ name: string; code: string }> = [
      {
        name: ".isTrusted = true",
        code: `const md = { isTrusted: false as boolean };\nmd.isTrusted = true;\nexport { md };\n`,
      },
      {
        name: "dynamic variable md.isTrusted = t",
        code: `const t = true;\nconst md = { isTrusted: false as boolean };\nmd.isTrusted = t;\nexport { md };\n`,
      },
      {
        name: "type-asserted md.isTrusted = true as boolean",
        code: `const md = { isTrusted: false as boolean };\nmd.isTrusted = true as boolean;\nexport { md };\n`,
      },
      {
        name: "coerced md.isTrusted = Boolean(1)",
        code: `const md = { isTrusted: false as boolean };\nmd.isTrusted = Boolean(1);\nexport { md };\n`,
      },
      {
        name: 'Object.defineProperty(md, "isTrusted", { value: true })',
        code: `const md = {};\nObject.defineProperty(md, "isTrusted", { value: true });\nexport { md };\n`,
      },
      {
        name: 'Reflect.set(md, "isTrusted", true)',
        code: `const md = {};\nReflect.set(md, "isTrusted", true);\nexport { md };\n`,
      },
      {
        name: "template-literal computed key [`isTrusted`] = true",
        code: "const md: Record<string, unknown> = {};\nmd[`isTrusted`] = true;\nexport { md };\n",
      },
    ];

    for (const tc of forbiddenInside) {
      it(`flags ${tc.name} even inside hoverTrust.ts`, async () => {
        const messages = await lintSnippet(tc.code, hoverTrustFile);
        assert.ok(
          messages.length > 0,
          `Expected ESLint to flag ${tc.name} inside hoverTrust.ts`,
        );
      });
    }

    it("permits valid false, object-form enabledCommands, and ternary forms inside hoverTrust.ts", async () => {
      const code = [
        `const md: { isTrusted: boolean | { enabledCommands: string[] } } = { isTrusted: false };`,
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
      `const md = { isTrusted: false };\nmd.isTrusted = false;\nexport { md };\n`,
      "client/src/commands/constants.ts",
    );
    assert.deepStrictEqual(messages, []);
  });
});
