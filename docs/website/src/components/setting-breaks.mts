// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import type { AstroIntegration } from "astro";

interface HastTextNode {
  type: "text";
  value: string;
}

interface HastElementNode {
  type: "element";
  tagName: string;
  properties: Record<string, unknown>;
  children: (HastElementNode | HastTextNode)[];
}

interface SatteriElementContext {
  textContent(node: HastElementNode): string;
  replaceNode(node: HastElementNode, replacement: HastElementNode): void;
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

// Where a long setting name may wrap: after each dot and before each capital.
export function nameParts(text: string): string[] {
  return text.startsWith("groovy.")
    ? text.split(/(?<=\.)|(?<=[a-z])(?=[A-Z])/)
    : [text];
}

// Narrow screens otherwise break setting headings in the middle of a word.
export function settingNameBreaks(): AstroIntegration {
  return {
    name: "gvy-setting-name-breaks",
    hooks: {
      "astro:config:setup": ({ config }) => {
        const processor = config.markdown.processor;
        if (!isSatteriProcessor(processor))
          throw new Error("Setting name breaks require the Satteri processor");
        processor.options.hastPlugins.push({
          name: "setting-name-breaks",
          element: {
            filter: ["h3"],
            visit(node, context) {
              const parts = nameParts(context.textContent(node));
              if (parts.length === 1) return;
              context.replaceNode(node, {
                type: "element",
                tagName: "h3",
                properties: { ...node.properties },
                children: parts.flatMap(
                  (value, index): (HastElementNode | HastTextNode)[] => [
                    ...(index
                      ? [
                          {
                            type: "element" as const,
                            tagName: "wbr",
                            properties: {},
                            children: [],
                          },
                        ]
                      : []),
                    { type: "text" as const, value },
                  ],
                ),
              });
            },
          },
        });
      },
    },
  };
}
