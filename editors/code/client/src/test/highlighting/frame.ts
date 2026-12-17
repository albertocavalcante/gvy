// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0
/// <reference lib="dom" />

export interface Style {
  color: string;
  fontStyle: string;
  fontWeight: string;
}
export interface Frame {
  time: number;
  background: string;
  uri: string;
  lines: {
    number: number;
    visible: boolean;
    runs: (Style & { text: string })[];
  }[];
}

/** Runs in the editor's renderer: keep this function independent of module scope. */
export function observe(uri: string): Frame | null {
  const editors = Array.from(
    document.querySelectorAll<HTMLElement>(".monaco-editor[data-uri]"),
  )
    .filter((e) => e.getAttribute("data-uri") === uri)
    .filter((e) => {
      const r = e.getBoundingClientRect();
      return (
        r.width > 0 &&
        r.height > 0 &&
        getComputedStyle(e).visibility === "visible"
      );
    });
  if (document.visibilityState !== "visible" || editors.length !== 1)
    return null;
  const editor = editors[0];
  const viewport = editor.querySelector<HTMLElement>(
    ".monaco-scrollable-element",
  );
  if (!viewport) return null;
  const v = viewport.getBoundingClientRect();
  const margins = Array.from(
    editor.querySelectorAll<HTMLElement>(".margin-view-overlays .line-numbers"),
  );
  const rows = Array.from(
    editor.querySelectorAll<HTMLElement>(".view-lines > .view-line"),
  );
  if (!rows.length || !margins.length) return null;
  const lines = rows.map((row) => {
    const r = row.getBoundingClientRect();
    const matching = margins.filter(
      (m) => Math.abs(m.getBoundingClientRect().top - r.top) < 1,
    );
    const label = matching.length === 1 ? matching[0].textContent?.trim() : "";
    const number = label && /^\d+$/.test(label) ? Number(label) : 0;
    const leaves = Array.from(row.querySelectorAll<HTMLElement>("span")).filter(
      (s) => !s.querySelector("span"),
    );
    const visible =
      r.height > 0 &&
      r.top >= v.top &&
      r.bottom <= v.bottom &&
      leaves.every((leaf) => {
        const box = leaf.getBoundingClientRect();
        return (
          box.left >= v.left &&
          box.right <= v.right &&
          box.top >= v.top &&
          box.bottom <= v.bottom
        );
      });
    return {
      number,
      visible,
      runs: leaves.map((leaf) => {
        const css = getComputedStyle(leaf);
        return {
          text: leaf.textContent ?? "",
          color: css.color,
          fontStyle: css.fontStyle,
          fontWeight: css.fontWeight,
        };
      }),
    };
  });
  const css = getComputedStyle(editor);
  const background =
    css.backgroundColor === "rgba(0, 0, 0, 0)"
      ? css.getPropertyValue("--vscode-editor-background").trim()
      : css.backgroundColor;
  return { time: performance.now(), background, uri, lines };
}

/** Validate complete unwrapped rows and expand styles per UTF-16 unit. */
export function styles(frame: Frame, source: string): Style[][] {
  if (
    !frame ||
    !frame.background ||
    !Number.isFinite(frame.time) ||
    frame.time < 0 ||
    typeof frame.uri !== "string" ||
    !frame.uri.startsWith("file:") ||
    /[\t\r]/.test(source)
  )
    throw new Error("invalid frame or source");
  const lines = source.split("\n");
  if (!Array.isArray(frame.lines) || frame.lines.length !== lines.length)
    throw new Error("incomplete rows");
  return lines.map((text, index) => {
    const row = frame.lines[index];
    if (
      !row ||
      row.number !== index + 1 ||
      row.visible !== true ||
      !Array.isArray(row.runs)
    )
      throw new Error("invalid row");
    let position = 0;
    const result: Style[] = [];
    for (const run of row.runs) {
      if (
        typeof run.text !== "string" ||
        !run.color ||
        !run.fontStyle ||
        !run.fontWeight ||
        typeof run.color !== "string" ||
        typeof run.fontStyle !== "string" ||
        typeof run.fontWeight !== "string"
      )
        throw new Error("invalid style");
      for (let i = 0; i < run.text.length; i++) {
        const actual = run.text[i],
          expected = text[position];
        if (actual !== expected && !(actual === "\u00a0" && expected === " "))
          throw new Error("source mismatch");
        const unit = run.text.charCodeAt(i);
        if (
          unit >= 0xd800 &&
          unit <= 0xdbff &&
          (i + 1 >= run.text.length ||
            run.text.charCodeAt(i + 1) < 0xdc00 ||
            run.text.charCodeAt(i + 1) > 0xdfff)
        )
          throw new Error("split surrogate");
        if (
          unit >= 0xdc00 &&
          unit <= 0xdfff &&
          (i === 0 ||
            run.text.charCodeAt(i - 1) < 0xd800 ||
            run.text.charCodeAt(i - 1) > 0xdbff)
        )
          throw new Error("split surrogate");
        result.push({
          color: run.color,
          fontStyle: run.fontStyle,
          fontWeight: run.fontWeight,
        });
        position++;
      }
    }
    if (position !== text.length) throw new Error("incomplete text");
    return result;
  });
}
