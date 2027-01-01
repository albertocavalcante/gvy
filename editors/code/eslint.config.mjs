// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import js from "@eslint/js";
import tseslint from "typescript-eslint";

const FORBID_TRUST_BYPASS_EVERYWHERE = [
  {
    selector:
      'CallExpression[callee.object.name="Object"][callee.property.name="defineProperty"][arguments.1.value=/^(isTrusted|enabledCommands)$/]',
    message:
      "Never use Object.defineProperty to configure isTrusted or enabledCommands; use buildTrustIsolatedHoverParts() in client/src/features/hover/hoverTrust.ts.",
  },
  {
    selector:
      'CallExpression[callee.object.name="Object"][callee.property.name="defineProperty"][arguments.1.type="TemplateLiteral"][arguments.1.quasis.0.value.raw=/^(isTrusted|enabledCommands)$/]',
    message:
      "Never use Object.defineProperty with template-literal keys to configure isTrusted or enabledCommands.",
  },
  {
    selector:
      'CallExpression[callee.object.name="Reflect"][callee.property.name="set"][arguments.1.value=/^(isTrusted|enabledCommands)$/]',
    message:
      "Never use Reflect.set to configure isTrusted or enabledCommands; use buildTrustIsolatedHoverParts() in client/src/features/hover/hoverTrust.ts.",
  },
  {
    selector:
      'CallExpression[callee.object.name="Reflect"][callee.property.name="set"][arguments.1.type="TemplateLiteral"][arguments.1.quasis.0.value.raw=/^(isTrusted|enabledCommands)$/]',
    message:
      "Never use Reflect.set with template-literal keys to configure isTrusted or enabledCommands.",
  },
  {
    selector:
      'AssignmentExpression[left.computed=true][left.property.type="TemplateLiteral"][left.property.quasis.0.value.raw=/^(isTrusted|enabledCommands)$/]',
    message:
      "Never use template-literal computed keys to assign isTrusted or enabledCommands.",
  },
  {
    selector:
      'Property[computed=true][key.type="TemplateLiteral"][key.quasis.0.value.raw=/^(isTrusted|enabledCommands)$/]',
    message:
      "Never use template-literal computed keys for isTrusted or enabledCommands.",
  },
];

const FORBID_UNSAFE_IS_TRUSTED_IN_HOVER_TRUST = [
  ...FORBID_TRUST_BYPASS_EVERYWHERE,
  {
    selector:
      'AssignmentExpression[left.property.name="isTrusted"]:not([right.value=false]):not([right.type="ObjectExpression"]):not([right.type="ConditionalExpression"][right.consequent.value=false][right.alternate.type="ObjectExpression"]):not([right.type="ConditionalExpression"][right.consequent.type="ObjectExpression"][right.alternate.value=false]):not([right.type="ConditionalExpression"][right.consequent.type="ObjectExpression"][right.alternate.type="ObjectExpression"]):not([right.type="ConditionalExpression"][right.consequent.value=false][right.alternate.value=false])',
    message:
      "MarkdownString.isTrusted in hoverTrust.ts may only be assigned `false`, an explicit `{ enabledCommands: [...] }` object literal, or a ternary of those forms.",
  },
  {
    selector:
      'AssignmentExpression[left.computed=true][left.property.value="isTrusted"]:not([right.value=false]):not([right.type="ObjectExpression"]):not([right.type="ConditionalExpression"][right.consequent.value=false][right.alternate.type="ObjectExpression"]):not([right.type="ConditionalExpression"][right.consequent.type="ObjectExpression"][right.alternate.value=false]):not([right.type="ConditionalExpression"][right.consequent.type="ObjectExpression"][right.alternate.type="ObjectExpression"]):not([right.type="ConditionalExpression"][right.consequent.value=false][right.alternate.value=false])',
    message:
      "MarkdownString['isTrusted'] in hoverTrust.ts may only be assigned `false`, an explicit `{ enabledCommands: [...] }` object literal, or a ternary of those forms.",
  },
  {
    selector:
      'Property[key.name="isTrusted"]:not([value.value=false]):not([value.type="ObjectExpression"])',
    message:
      "Never construct { isTrusted: true } or dynamic boolean isTrusted in hoverTrust.ts; use `false` or an explicit `{ enabledCommands: [...] }` object.",
  },
  {
    selector:
      'Property[key.value="isTrusted"]:not([value.value=false]):not([value.type="ObjectExpression"])',
    message:
      "Never construct { 'isTrusted': true } or dynamic boolean isTrusted in hoverTrust.ts; use `false` or an explicit `{ enabledCommands: [...] }` object.",
  },
];

const FORBID_TRUST_WIDENING_OUTSIDE_HOVER_TRUST = [
  ...FORBID_TRUST_BYPASS_EVERYWHERE,
  {
    selector: 'Property[key.name="isTrusted"]:not([value.value=false])',
    message:
      "Only client/src/features/hover/hoverTrust.ts may construct non-false MarkdownString.isTrusted.",
  },
  {
    selector: 'Property[key.value="isTrusted"]:not([value.value=false])',
    message:
      "Only client/src/features/hover/hoverTrust.ts may construct non-false MarkdownString.isTrusted.",
  },
  {
    selector: 'Property[key.name="enabledCommands"]',
    message:
      "Only client/src/features/hover/hoverTrust.ts may configure MarkdownString.isTrusted.enabledCommands.",
  },
  {
    selector: 'Property[key.value="enabledCommands"]',
    message:
      "Only client/src/features/hover/hoverTrust.ts may configure MarkdownString.isTrusted.enabledCommands.",
  },
  {
    selector: 'AssignmentExpression[left.property.name="enabledCommands"]',
    message:
      "Only client/src/features/hover/hoverTrust.ts may configure MarkdownString.isTrusted.enabledCommands.",
  },
  {
    selector:
      'AssignmentExpression[left.computed=true][left.property.value="enabledCommands"]',
    message:
      "Only client/src/features/hover/hoverTrust.ts may configure MarkdownString.isTrusted.enabledCommands.",
  },
  {
    selector:
      'AssignmentExpression[left.property.name="isTrusted"]:not([right.value=false])',
    message:
      "Only client/src/features/hover/hoverTrust.ts may assign non-false MarkdownString.isTrusted.",
  },
  {
    selector:
      'AssignmentExpression[left.computed=true][left.property.value="isTrusted"]:not([right.value=false])',
    message:
      "Only client/src/features/hover/hoverTrust.ts may assign non-false MarkdownString.isTrusted.",
  },
];

export default tseslint.config(
  js.configs.recommended,
  ...tseslint.configs.recommended,
  {
    files: ["client/src/**/*.ts"],
    rules: {
      "@typescript-eslint/no-unused-vars": [
        "error",
        { argsIgnorePattern: "^_", varsIgnorePattern: "^_" },
      ],
      "@typescript-eslint/no-explicit-any": "warn",
      "no-restricted-syntax": [
        "error",
        ...FORBID_TRUST_WIDENING_OUTSIDE_HOVER_TRUST,
      ],
    },
    languageOptions: {
      parserOptions: {
        project: "./client/tsconfig.json",
        tsconfigRootDir: import.meta.dirname,
      },
    },
  },
  {
    files: ["client/src/features/hover/hoverTrust.ts"],
    rules: {
      "no-restricted-syntax": [
        "error",
        ...FORBID_UNSAFE_IS_TRUSTED_IN_HOVER_TRUST,
      ],
    },
  },
  {
    // TODO(#1801): Extend after classifying the remaining adapters' effects.
    //   See: https://github.com/albertocavalcante/gvy/issues/1801
    files: ["client/src/features/ai/**/*.ts"],
    rules: {
      "@typescript-eslint/no-floating-promises": [
        "error",
        { checkThenables: true, ignoreVoid: false },
      ],
      "@typescript-eslint/no-misused-promises": [
        "error",
        { checksVoidReturn: true },
      ],
    },
  },
  {
    files: ["client/test/**/*.ts"],
    rules: {
      "@typescript-eslint/no-unused-vars": [
        "error",
        { argsIgnorePattern: "^_", varsIgnorePattern: "^_" },
      ],
      "@typescript-eslint/no-explicit-any": "warn",
      "@typescript-eslint/no-unused-expressions": "off",
      "@typescript-eslint/no-require-imports": "warn",
    },
    languageOptions: {
      parserOptions: {
        project: false,
      },
    },
  },
  {
    ignores: [
      "node_modules/",
      "client/node_modules/",
      "client/out/",
      "server/",
      "tools/",
      "*.js",
      "*.mjs",
    ],
  },
);
