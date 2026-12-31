// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { test, expect } from 'bun:test';
import {
  settingsSchema,
  settingsSections,
  type ExtensionManifest,
  type ManifestProperty,
  type SettingsSchema,
} from './settings-reference.mts';
import current from '../../../editors/code/package.json' with { type: 'json' };
import stable from '../stable-v0.5.4-package.json' with { type: 'json' };

const manifests: readonly (readonly [string, ExtensionManifest])[] = [
  ['current', current],
  ['v0.5.4', stable],
];

for (const [edition, manifest] of manifests) {
  test(`${edition}: references include every manifest key with its constraints`, () => {
    const source = manifest.contributes.configuration.properties;
    const schema = settingsSchema(manifest);
    const text = settingsSections(manifest);
    expect(Object.keys(schema.properties).sort()).toEqual(Object.keys(source).sort());
    for (const [name, property] of Object.entries(source)) {
      const published = schema.properties[name];
      expect(published.type).toEqual(property.type);
      expect(published.default).toEqual(property.default);
      expect(published.enum).toEqual(property.enum);
      expect(published.minimum).toEqual(property.minimum);
      expect(published.maximum).toEqual(property.maximum);
      expect(published.scope).toEqual(property.scope);
      expect(published.examples).toHaveLength(1);
      expect(text).toContain(`### ${name}\n`);
    }
  });
}

test('schema preserves nested required fields and map value types', () => {
  const { properties } = settingsSchema(current);
  expect(properties['groovy.configuration.runtimes'].items?.required).toEqual(['name', 'path']);
  expect(properties['groovy.configuration.runtimes'].items?.properties?.name.enum).toContain('JDK-17');
  expect(properties['groovy.jenkins.sharedLibraries'].items?.required).toEqual(['name', 'jar']);
  const envAdditional = properties['groovy.fileExecution.environment'].additionalProperties;
  expect(typeof envAdditional === 'object' ? envAdditional.type : undefined).toBe('string');
  expect(properties['groovy.bsp.enabled']['x-gvy-first-observed-tag']).toBeNull();
});

// Check examples against the manifest's declared types, enums, and bounds.
function expectValidExample(value: unknown, property: ManifestProperty): void {
  if (property.type === 'array') {
    expect(Array.isArray(value)).toBe(true);
    if (!Array.isArray(value) || !property.items) throw new Error('Expected array example and item schema');
    for (const item of value) expectValidExample(item, property.items);
  } else if (property.type === 'object') {
    expect(value).not.toBeNull();
    expect(typeof value).toBe('object');
    expect(Array.isArray(value)).toBe(false);
    if (value === null || typeof value !== 'object' || Array.isArray(value)) {
      throw new Error('Expected object example');
    }
    const record = value as Record<string, unknown>;
    for (const required of property.required ?? []) expect(record).toHaveProperty(required);
    for (const [key, item] of Object.entries(record)) {
      const child = property.properties?.[key] ?? property.additionalProperties;
      if (child && typeof child === 'object') expectValidExample(item, child);
    }
  } else if (property.type === 'integer') {
    expect(Number.isInteger(value)).toBe(true);
  } else {
    expect(typeof value).toBe(property.type);
  }
  if (property.enum) expect(property.enum).toContain(value);
  if (property.minimum !== undefined) expect(value as number).toBeGreaterThanOrEqual(property.minimum);
  if (property.maximum !== undefined) expect(value as number).toBeLessThanOrEqual(property.maximum);
}

test('the example check rejects an array for an object setting', () => {
  const property = current.contributes.configuration.properties['groovy.fileExecution.environment'];
  expect(() => expectValidExample(['GREETING'], property)).toThrow();
});

// Evaluates the schema's root rule for property names: a listed name, or one outside the pattern.
function acceptsName(schema: SettingsSchema, name: string): boolean {
  return schema.propertyNames.anyOf.some((rule) =>
    rule.enum ? rule.enum.includes(name) : !new RegExp(rule.not.pattern).test(name),
  );
}

test('schema accepts a mixed settings.json and rejects unknown gvy keys', () => {
  const schema = settingsSchema(current);
  const settings = {
    'editor.tabSize': 4,
    '[groovy]': { 'editor.formatOnSave': true },
    'groovyLint.enable': false,
    'groovy.format.enable': true,
  };
  expect(schema.additionalProperties).not.toBe(false);
  expect(Object.keys(settings).filter((name) => !acceptsName(schema, name))).toEqual([]);
  expect(acceptsName(schema, 'groovy.compilation.mod')).toBe(false);
});

test('every example conforms to both manifest editions', () => {
  for (const [, manifest] of manifests) {
    const source = manifest.contributes.configuration.properties;
    for (const [name, published] of Object.entries(settingsSchema(manifest).properties)) {
      expectValidExample(published.examples[0], source[name]);
    }
  }
});
