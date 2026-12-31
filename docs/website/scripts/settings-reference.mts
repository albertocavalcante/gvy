// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

export interface ManifestProperty {
  type?: string;
  default?: unknown;
  description?: string;
  markdownDescription?: string;
  deprecationMessage?: string;
  scope?: string;
  enum?: readonly unknown[];
  enumDescriptions?: readonly string[];
  minimum?: number;
  maximum?: number;
  items?: ManifestProperty;
  required?: readonly string[];
  properties?: Readonly<Record<string, ManifestProperty>>;
  additionalProperties?: boolean | ManifestProperty;
}

export interface ManifestCommand {
  command: string;
  title: string;
}

export interface ExtensionManifest {
  contributes: {
    configuration: {
      properties: Readonly<Record<string, ManifestProperty>>;
    };
    commands?: readonly ManifestCommand[];
  };
}

export interface SchemaProperty {
  type?: string;
  default?: unknown;
  description?: string;
  deprecationMessage?: string;
  scope?: string;
  enum?: readonly unknown[];
  enumDescriptions?: readonly string[];
  minimum?: number;
  maximum?: number;
  items?: SchemaProperty;
  required?: readonly string[];
  properties?: Record<string, SchemaProperty>;
  additionalProperties?: boolean | SchemaProperty;
}

export interface PublishedSettingProperty extends SchemaProperty {
  examples: readonly [unknown];
  'x-gvy-first-observed-tag': string | null;
}

export type PropertyNameRule =
  | { enum: string[]; not?: undefined }
  | { not: { pattern: string }; enum?: undefined };

export interface SettingsSchema {
  $schema: string;
  title: string;
  description: string;
  type: 'object';
  additionalProperties?: boolean;
  propertyNames: {
    anyOf: readonly PropertyNameRule[];
  };
  properties: Record<string, PublishedSettingProperty>;
}

// Earliest tagged source manifests observed at editors/code/package.json.
// These are declaration bounds, not evidence of the first working release.
const firstObserved: Readonly<Record<string, readonly string[]>> = {
  'v0.4.6': ['java.home', 'trace.server', 'server.maxNumberOfProblems', 'server.path', 'format.enable', 'compilation.mode', 'compilation.incrementalThreshold', 'compilation.maxWorkspaceFiles', 'repl.enabled', 'repl.maxSessions', 'repl.sessionTimeoutMinutes', 'codenarc.enabled', 'codenarc.propertiesFile', 'codenarc.autoDetect', 'jenkins.filePatterns', 'jenkins.sharedLibraries', 'jenkins.gdslPaths', 'jenkins.pluginsTxtPath', 'jenkins.plugins', 'jenkins.includeDefaultPlugins', 'update.checkOnStartup', 'update.checkIntervalHours', 'update.notifications', 'ai.tools.enabled', 'ai.tools.allowed'],
  'v0.4.8': ['jenkins.gdslExecution.enabled'],
  'v0.5.0': ['languageServer.javaHome', 'project.javaHome', 'jdk.suppressMismatchWarning', 'configuration.runtimes', 'statusBar.show', 'statusBar.clickAction', 'server.startTimeoutSeconds', 'languageServer.engine', 'server.logLevel', 'gradle.buildStrategy', 'codelens.test.enabled', 'codelens.test.source'],
  'v0.5.3': ['server.vmargs'],
  'v0.5.5': ['server.vmargsDefaults', 'compilation.cacheMaxEntries', 'gradle.targetClasspaths.enabled', 'gradle.daemon.idleTimeoutMinutes', 'fileExecution.javaExecutable', 'fileExecution.runtime', 'fileExecution.arguments', 'fileExecution.jvmArguments', 'fileExecution.workingDirectory', 'fileExecution.environment', 'fileExecution.classpath', 'fileExecution.localRuntime'],
};

const tags = new Map<string, string>(
  Object.entries(firstObserved).flatMap(([tag, keys]) => keys.map((key): [string, string] => [`groovy.${key}`, tag])),
);

const examples: Readonly<Record<string, unknown>> = {
  'groovy.languageServer.javaHome': '/path/to/jdk-17',
  'groovy.java.home': '/path/to/jdk-17',
  'groovy.project.javaHome': '/path/to/project-jdk',
  'groovy.configuration.runtimes': [{ name: 'JDK-17', path: '/path/to/jdk-17' }],
  'groovy.server.path': '/path/to/gls.jar',
  'groovy.codenarc.propertiesFile': '/path/to/codenarc.properties',
  'groovy.jenkins.sharedLibraries': [{ name: 'my-pipeline-lib', jar: '/path/to/library.jar' }],
  'groovy.jenkins.gdslPaths': ['/path/to/jenkins.gdsl'],
  'groovy.jenkins.pluginsTxtPath': '/path/to/plugins.txt',
  'groovy.jenkins.plugins': ['workflow-basic-steps'],
  'groovy.fileExecution.javaExecutable': '/path/to/jdk-17/bin/java',
  'groovy.fileExecution.runtime': ['/path/to/groovy.jar'],
  'groovy.fileExecution.arguments': ['hello'],
  'groovy.fileExecution.jvmArguments': ['-Xmx512m'],
  'groovy.fileExecution.workingDirectory': '/path/to/project',
  'groovy.fileExecution.environment': { GREETING: 'hello' },
  'groovy.fileExecution.classpath': ['/path/to/dependency.jar'],
  'groovy.fileExecution.localRuntime': ['/path/to/groovy.jar'],
};

function description(property: ManifestProperty): string | undefined {
  return property.markdownDescription || property.description || property.deprecationMessage;
}

// Preserve declared JSON Schema constraints, including nested properties.
// VS Code extensions to JSON Schema remain annotations.
function schemaProperty(property: ManifestProperty): SchemaProperty {
  const copy: ManifestProperty = { ...property };
  copy.description = description(property);
  delete copy.markdownDescription;
  const result: SchemaProperty = {
    ...copy,
    ...(property.items ? { items: schemaProperty(property.items) } : {}),
    ...(property.properties
      ? {
          properties: Object.fromEntries(
            Object.entries(property.properties).map(([name, value]) => [name, schemaProperty(value)]),
          ),
        }
      : {}),
    ...(typeof property.additionalProperties === 'object'
      ? { additionalProperties: schemaProperty(property.additionalProperties) }
      : {}),
  };
  return result;
}

export function settingsSchema(manifest: ExtensionManifest): SettingsSchema {
  const properties = manifest.contributes.configuration.properties;
  const published: Record<string, PublishedSettingProperty> = Object.fromEntries(
    Object.entries(properties)
      .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
      .map(([name, property]): [string, PublishedSettingProperty] => {
        const example = examples[name] ?? property.default;
        if (example === undefined) throw new Error(`Add an example for ${name}`);
        return [
          name,
          {
            ...schemaProperty(property),
            examples: [example],
            'x-gvy-first-observed-tag': tags.get(name) ?? null,
          },
        ];
      }),
  );
  return {
    $schema: 'https://json-schema.org/draft/2020-12/schema',
    title: 'gvy VS Code settings',
    description:
      'Configuration declarations from the extension manifest in this checkout. This schema checks the gvy settings in a settings.json file, rejects unknown groovy.* keys and allows other keys. It does not establish runtime support.',
    type: 'object',
    propertyNames: { anyOf: [{ enum: Object.keys(published) }, { not: { pattern: '^groovy\\.' } }] },
    properties: published,
  };
}

const code = (value: unknown): string => `\`${JSON.stringify(value)}\``;

function typeAndValues(property: SchemaProperty): string {
  const type = property.items ? `array of ${typeAndValues(property.items)}` : (property.type ?? 'unknown');
  if (property.enum) return `${type} (${property.enum.map(code).join(', ')})`;
  if (property.properties) {
    const fields = Object.entries(property.properties).map(
      ([name, value]) =>
        `${name}${property.required?.includes(name) ? ' (required)' : ' (optional)'}: ${typeAndValues(value)}`,
    );
    return `${type} (${fields.join('; ')})`;
  }
  if (typeof property.additionalProperties === 'object') {
    return `${type} with ${typeAndValues(property.additionalProperties)} values`;
  }
  const bounds: string[] = [];
  if (property.minimum !== undefined) bounds.push(`minimum ${property.minimum}`);
  if (property.maximum !== undefined) bounds.push(`maximum ${property.maximum}`);
  return bounds.length ? `${type} (${bounds.join(', ')})` : type;
}

export function settingsSections(manifest: ExtensionManifest): string {
  const { properties } = settingsSchema(manifest);
  return Object.entries(properties)
    .map(([name, property]) => {
      const defaultValue = property.default === undefined ? 'No manifest default' : code(property.default);
      const observed = property['x-gvy-first-observed-tag'] ?? 'No tagged declaration verified';
      const scope = property.scope ?? 'No manifest scope';
      const value = { [name]: property.examples[0] };
      const compactExample = JSON.stringify(value);
      const multilineExample = JSON.stringify(value, null, 2);
      const paragraphs: (string | undefined)[] = [
        `### ${name}`,
        `**Type** ${typeAndValues(property)}. **Default** ${defaultValue}. **Scope** ${scope}. **First observed tag** ${observed}.`,
        property.description?.split('\n\nExample:')[0],
      ];
      if (property.enumDescriptions && property.enum) {
        paragraphs.push(
          property.enum
            .map((entry, index) => `- ${code(entry)}: ${property.enumDescriptions?.[index] ?? ''}`)
            .join('\n'),
        );
      }
      if (property.items?.properties) {
        paragraphs.push(
          Object.entries(property.items.properties)
            .map(([field, entry]) => `- ${code(field)}: ${description(entry) ?? ''}`)
            .join('\n'),
        );
      }
      if (property.deprecationMessage && !property.description?.includes(property.deprecationMessage)) {
        paragraphs.push(property.deprecationMessage);
      }
      paragraphs.push(
        compactExample.length <= 110
          ? `**Example** \`${compactExample}\``
          : `\`\`\`json\n${multilineExample}\n\`\`\``,
      );
      return paragraphs.filter((paragraph): paragraph is string => Boolean(paragraph)).join('\n\n');
    })
    .join('\n\n');
}
