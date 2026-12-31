// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

export type PageEntry = readonly [source: string, slug: string, title: string];

export const pages: readonly PageEntry[] = [
  ['docs/overview.md', 'overview/index', 'Overview'],
  ['docs/quality-bar.md', 'overview/roadmap', 'Roadmap'],
  ['docs/lsp/usage.md', 'lsp/usage', 'Language server usage'],
  ['docs/lsp/comparison.md', 'lsp/comparison', 'Choosing Groovy editor support'],
  ['docs/lsp/feature-support.md', 'lsp/feature-support', 'Feature support'],
  ['docs/installation.md', 'getting-started/installation', 'Installation'],
  ['docs/user/semanticdb.md', 'architecture/semanticdb', 'SemanticDB'],
  ...[
    'quickstart',
    'groovy',
    'gradle',
    'jenkins',
    'spock',
    'java',
    'diagnostics-formatting',
    'private-environments',
    'troubleshooting',
    'contributing',
  ].map(
    (name): PageEntry => [
      `docs/user/${name}.md`,
      `guides/${name}`,
      name.replaceAll('-', ' '),
    ],
  ),
  ['docs/user/reference-settings.md', 'reference/settings', 'Settings reference'],
  ['docs/user/reference-commands.md', 'reference/commands', 'Commands reference'],
  ['docs/lsp/server-configuration.md', 'reference/server-configuration', 'Language server settings'],
  ['docs/lsp/cli-reference.md', 'reference/cli', 'Command-line reference'],
  ['docs/lsp/protocol-extensions.md', 'reference/protocol-extensions', 'Language server protocol extensions'],
  ['docs/lsp/trust-protocol.md', 'reference/trust-protocol', 'Workspace trust protocol'],
  ['docs/lsp/runtime-facts.md', 'reference/runtime-facts', 'Runtime facts request'],
  ['docs/lsp/server-stats.md', 'reference/server-stats', 'Server stats request'],
];
