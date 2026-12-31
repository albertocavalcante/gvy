// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import type { AstroIntegration } from "astro";

interface HastElementNode {
  type: "element";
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
  name: "satteri";
  options: {
    hastPlugins: SatteriHastPlugin[];
  };
}

function isSatteriProcessor(processor: unknown): processor is SatteriProcessor {
  return (
    typeof processor === "object" &&
    processor !== null &&
    "name" in processor &&
    processor.name === "satteri" &&
    "options" in processor &&
    typeof processor.options === "object" &&
    processor.options !== null &&
    "hastPlugins" in processor.options &&
    Array.isArray(processor.options.hastPlugins)
  );
}

// Extend Astro's configured processor rather than importing a second copy of it.
export function focusableTables(): AstroIntegration {
  return {
    name: "gvy-focusable-tables",
    hooks: {
      "astro:config:setup": ({ config }) => {
        const processor = config.markdown.processor;
        if (!isSatteriProcessor(processor))
          throw new Error("Focusable tables require the Satteri processor");
        processor.options.hastPlugins.push({
          name: "focusable-tables",
          element: {
            filter: ["table"],
            visit(node, context) {
              context.setProperty(node, "tabIndex", 0);
            },
          },
        });
      },
    },
  };
}
