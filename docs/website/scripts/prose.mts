// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { readFile } from 'node:fs/promises';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { unified } from 'unified';
import remarkParse from 'remark-parse';
import remarkGfm from 'remark-gfm';
import { visit } from 'unist-util-visit';
import { pages } from '../content-map.mts';

const parser = unified().use(remarkParse).use(remarkGfm);
const banned = /\b(?:seamlessly|revolutionary|cutting[- ]edge|game[- ]changer|unlock the power|leverage|delve|effortlessly)\b/gi;

export interface ProseIssue {
  line: number;
  message: string;
}

interface ProseNode {
  type: string;
  value?: string;
  children?: readonly ProseNode[];
}

// Only paragraph text is prose: omit code, link destinations, HTML, tables and headings.
function prose(node: ProseNode): string {
  if (node.type === 'text') return node.value ?? '';
  if (['inlineCode', 'html', 'image', 'imageReference'].includes(node.type)) return ' ';
  return (node.children ?? []).map(prose).join('');
}

export function lintProse(markdown: string, maxWords = 45): ProseIssue[] {
  const issues: ProseIssue[] = [];
  visit(parser.parse(markdown), 'paragraph', (node) => {
    const line = node.position?.start.line ?? 0;
    const text = prose(node).replace(/\s+/g, ' ').trim();
    for (const match of text.matchAll(banned)) {
      issues.push({ line, message: `Avoid “${match[0]}”` });
    }
    for (const sentence of text.split(/(?<=[.!?])\s+/)) {
      const count = (sentence.match(/\b[\p{L}\p{N}]+(?:['’-][\p{L}\p{N}]+)*\b/gu) ?? []).length;
      if (count > maxWords) {
        issues.push({ line, message: `Sentence has ${count} words (limit ${maxWords})` });
      }
    }
  });
  return issues;
}

async function main(): Promise<void> {
  const root = path.resolve('../..');
  const sources = pages
    .map(([source]) => source)
    .filter((source) => !/^docs\/user\/reference-(settings|commands)\.md$/.test(source));
  let errors = 0;
  for (const source of sources) {
    const issues = lintProse(await readFile(path.join(root, source), 'utf8'));
    for (const issue of issues) console.error(`${source}:${issue.line}: ${issue.message}`);
    errors += issues.length;
  }
  if (errors) process.exitCode = 1;
  else console.log(`Prose lint passed for ${sources.length} mapped Markdown sources.`);
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  await main();
}
