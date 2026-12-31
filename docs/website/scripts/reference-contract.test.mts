// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { readFileSync } from 'node:fs';
import { test, expect } from 'bun:test';

const read = (source: string): string => readFileSync(new URL(`../../../${source}`, import.meta.url), 'utf8');
const gls = 'gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls';
const jenkins = 'jenkins/src/main/kotlin/com/github/albertocavalcante/gvy/jenkins';
const uniqueSorted = (values: readonly string[]): string[] => [...new Set(values)].sort();

// Inventory guard for literal keys and registrations in the owning source files.
// This detects additions/removals, but does not infer defaults or runtime behavior from Kotlin.
test('server settings reference includes every literal parser key', () => {
  const sources = [
    `${gls}/config/ServerConfiguration.kt`,
    `${jenkins}/JenkinsConfiguration.kt`,
    `${jenkins}/plugins/PluginConfiguration.kt`,
  ]
    .map(read)
    .join('\n');
  const document = read('docs/lsp/server-configuration.md');
  const keys = [...sources.matchAll(/map\["((?:groovy|jenkins)\.[^"]+)"\]/g)].map((match) => match[1]);
  const rows = [...document.matchAll(/^\| `((?:groovy|jenkins)\.[^`]+)`[ \t]*\|/gm)].map((match) => match[1]);
  expect(keys.length).toBeGreaterThan(0);
  expect(uniqueSorted(rows)).toEqual(uniqueSorted(keys));
});

test('protocol reference covers registered custom methods in both directions', () => {
  const sources = [
    `${gls}/GroovyLanguageServer.kt`,
    `${gls}/services/GroovyLanguageClient.kt`,
  ]
    .map(read)
    .join('\n');
  const document = read('docs/lsp/protocol-extensions.md').split('## Unsupported client RPC calls')[0];
  const methods = [...sources.matchAll(/@Json(?:Request|Notification)\("((?:groovy|gvy)\/[^"\n]+)"\)/g)].map(
    (match) => match[1],
  );
  const rows = [...document.matchAll(/^\|[^\n]*?`((?:groovy|gvy)\/[^`]+)`[ \t]*\|/gm)].map((match) => match[1]);
  expect(methods.length).toBeGreaterThan(0);
  expect(uniqueSorted(rows)).toEqual(uniqueSorted(methods));
});
