// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

// Where a long setting name may wrap: after each dot and before each capital.
export function nameParts(text) {
  return text.startsWith("groovy.")
    ? text.split(/(?<=\.)|(?<=[a-z])(?=[A-Z])/)
    : [text];
}

// Narrow screens otherwise break setting headings in the middle of a word.
export function settingNameBreaks() {
  return {
    name: "gvy-setting-name-breaks",
    hooks: {
      "astro:config:setup": ({ config }) => {
        const processor = config.markdown.processor;
        if (processor.name !== "satteri")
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
                children: parts.flatMap((value, index) => [
                  ...(index
                    ? [
                        {
                          type: "element",
                          tagName: "wbr",
                          properties: {},
                          children: [],
                        },
                      ]
                    : []),
                  { type: "text", value },
                ]),
              });
            },
          },
        });
      },
    },
  };
}
