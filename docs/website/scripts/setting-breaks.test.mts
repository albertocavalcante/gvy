// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { test, expect } from 'bun:test';
import { nameParts } from '../src/components/setting-breaks.mts';

test('a setting name may wrap after a dot or before a capital, never inside a word', () => {
  expect(nameParts('groovy.gradle.daemon.idleTimeoutMinutes')).toEqual([
    'groovy.',
    'gradle.',
    'daemon.',
    'idle',
    'Timeout',
    'Minutes',
  ]);
  expect(nameParts('groovy.ai.tools.allowed').join('')).toBe('groovy.ai.tools.allowed');
});

test('other headings are left whole', () => {
  expect(nameParts('Current checkout')).toEqual(['Current checkout']);
  expect(nameParts('VS Code settings')).toEqual(['VS Code settings']);
});
