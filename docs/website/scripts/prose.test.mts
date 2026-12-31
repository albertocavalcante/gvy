// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { test, expect } from 'bun:test';
import { lintProse } from './prose.mts';

test('flags marketing terms in paragraphs, including formatted text', () => {
  expect(lintProse('A **seamlessLY** integrated workflow.')).toHaveLength(1);
  expect(lintProse('A cut**ting**-edge workflow.')).toHaveLength(1);
});

test('ignores code, URLs, headings and table cells', () => {
  const text =
    '# Leverage\n\n`leverage` [reference](https://example.com/leverage)\n\n```text\nleverage\n```\n\n| Description |\n| --- |\n| leverage |';
  expect(lintProse(text)).toEqual([]);
});

test('flags long sentences but allows multiple short sentences', () => {
  expect(lintProse('One two three four five six.', 5)).toHaveLength(1);
  expect(lintProse('One two three. Four five six.', 5)).toEqual([]);
});
