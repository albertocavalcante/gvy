// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

interface ToolsTsconfig {
  compilerOptions: {
    target: string;
    module: string;
    moduleResolution: string;
    noEmit: boolean;
    strict: boolean;
    allowImportingTsExtensions: boolean;
    erasableSyntaxOnly: boolean;
    verbatimModuleSyntax: boolean;
    typeRoots: string[];
    types: string[];
  };
  include: string[];
}

const repoRoot = new URL('../../', import.meta.url);
const readRepoFile = (relativePath: string): string => readFileSync(new URL(relativePath, repoRoot), 'utf8');

test('tools/tsconfig.json enforces erasable strict NodeNext typechecking without a tools package', () => {
  const config = JSON.parse(readRepoFile('tools/tsconfig.json')) as ToolsTsconfig;
  assert.equal(config.compilerOptions.target, 'ES2024');
  assert.equal(config.compilerOptions.module, 'nodenext');
  assert.equal(config.compilerOptions.moduleResolution, 'nodenext');
  assert.equal(config.compilerOptions.noEmit, true);
  assert.equal(config.compilerOptions.strict, true);
  assert.equal(config.compilerOptions.allowImportingTsExtensions, true);
  assert.equal(config.compilerOptions.erasableSyntaxOnly, true);
  assert.equal(config.compilerOptions.verbatimModuleSyntax, true);
  assert.deepEqual(config.compilerOptions.typeRoots, ['../editors/code/node_modules/@types']);
  assert.deepEqual(config.compilerOptions.types, ['node']);
  assert.deepEqual(config.include, ['**/*.mts']);
});

test('CodeQL, CI lint, and lefthook enforce .mts policy prerequisites', () => {
  const codeqlWorkflow = readRepoFile('.github/workflows/codeql.yml');
  assert.match(codeqlWorkflow, /^      - '\*\*\/\*\.mts'$/m);

  const codeqlConfig = readRepoFile('.github/codeql/codeql-config.yml');
  assert.match(codeqlConfig, /^  - "\*\*\/\*\.test\.mts"$/m);

  const ciWorkflow = readRepoFile('.github/workflows/ci.yml');
  const lintJob = ciWorkflow.match(/^  lint:\n([\s\S]*?)(?=^  [a-z][a-z-]*:|$(?![\s\S]))/m)?.[1];
  assert.ok(lintJob, 'missing lint job in .github/workflows/ci.yml');
  assert.match(lintJob, /pnpm --dir editors\/code exec tsc --noEmit -p \.\.\/\.\.\/tools\/tsconfig\.json/);

  const lefthook = readRepoFile('lefthook.yml');
  assert.match(lefthook, /^    tools-typecheck:$/m);
  assert.match(lefthook, /pnpm --dir editors\/code exec tsc --noEmit -p \.\.\/\.\.\/tools\/tsconfig\.json/);
});
