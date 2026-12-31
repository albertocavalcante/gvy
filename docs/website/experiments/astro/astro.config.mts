// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
import { fileURLToPath } from 'node:url';
import type { AstroIntegration } from 'astro';
import { defineConfig } from 'astro/config';
import mdx from '@astrojs/mdx';

interface HastElementNode {
  type: 'element';
  tagName: string;
  properties: Record<string, unknown>;
}

interface SatteriElementContext {
  setProperty(node: HastElementNode, name: string, value: unknown): void;
}

interface SatteriHastPlugin {
  name: string;
  element: {
    filter: string[];
    visit(node: HastElementNode, context: SatteriElementContext): void;
  };
}

interface SatteriProcessor {
  name: 'satteri';
  options: {
    hastPlugins: SatteriHastPlugin[];
  };
}

function isSatteriProcessor(processor: unknown): processor is SatteriProcessor {
  return (
    typeof processor === 'object' &&
    processor !== null &&
    'name' in processor &&
    processor.name === 'satteri' &&
    'options' in processor &&
    typeof processor.options === 'object' &&
    processor.options !== null &&
    'hastPlugins' in processor.options &&
    Array.isArray(processor.options.hastPlugins)
  );
}

// Extend the configured Satteri processor, as the production site does.
const focusableRegions: AstroIntegration = {
  name: 'focusable-regions',
  hooks: {
    'astro:config:setup': ({ config }) => {
      const processor = config.markdown.processor;
      if (!isSatteriProcessor(processor)) throw new Error('Expected Satteri');
      processor.options.hastPlugins.push({
        name: 'focusable-regions',
        element: {
          filter: ['table', 'pre'],
          visit(node, context) {
            context.setProperty(node, 'tabIndex', 0);
          },
        },
      });
    },
  },
};

export default defineConfig({
  base: '/gvy',
  site: 'https://albertocavalcante.github.io',
  integrations: [focusableRegions, mdx()],
  // Avoid Vite's per-file discovery reaching the uninstalled parent website.
  vite: { tsconfig: fileURLToPath(new URL('../tsconfig.json', import.meta.url)) },
  markdown: {
    shikiConfig: {
      transformers: [
        {
          name: 'focusable-code',
          pre(node) {
            node.properties.tabIndex = 0;
          },
        },
      ],
    },
  },
});
