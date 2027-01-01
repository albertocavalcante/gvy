// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

/**
 * Target rendering profile negotiated with or selected for an LSP client.
 */
enum class HoverRenderProfile {
    STANDARD_MARKDOWN,
    VSCODE_RICH,
    PLAIN_TEXT,
}

/**
 * Built-in VS Code theme CSS variables allowlisted by VS Code's Markdown renderer.
 */
enum class ThemeColorToken(val cssVar: String) {
    MUTED("var(--vscode-descriptionForeground)"),
    BADGE_FG("var(--vscode-badge-foreground)"),
    BADGE_BG("var(--vscode-badge-background)"),
    TYPE_ACCENT("var(--vscode-symbolIcon-interfaceForeground)"),
    WARNING("var(--vscode-editorWarning-foreground)"),
}

/**
 * Safe builder for inline `<span>` elements constrained to VS Code's exact style allowlist.
 */
object VsCodeSpanStyle {

    private const val PILL_BORDER_RADIUS_PX = 3

    /**
     * Exact allowlist regex from VS Code's `markdownRenderer.ts` (`allowedStyles` for inline `<span>`).
     */
    internal val VSCODE_STYLE_REGEX = Regex(
        """^(color:(#[0-9a-fA-F]+|var\(--vscode(-[a-zA-Z0-9]+)+\));)?""" +
            """(background-color:(#[0-9a-fA-F]+|var\(--vscode(-[a-zA-Z0-9]+)+\));)?""" +
            """(display:inline-block;)?(border-radius:[0-9]+px;)?$""",
    )

    /**
     * Wraps HTML-escaped [rawText] in a `<span>` whose `style` attribute strictly matches [VSCODE_STYLE_REGEX].
     */
    fun span(
        rawText: String,
        color: ThemeColorToken? = null,
        background: ThemeColorToken? = null,
        pill: Boolean = false,
    ): String {
        val escaped = CodeFence.escapeHtml(rawText)
        val style = buildString {
            if (color != null) {
                append("color:").append(color.cssVar).append(';')
            }
            if (background != null) {
                append("background-color:").append(background.cssVar).append(';')
            }
            if (pill) {
                append("display:inline-block;border-radius:").append(PILL_BORDER_RADIUS_PX).append("px;")
            }
        }
        if (style.isEmpty()) return escaped
        check(VSCODE_STYLE_REGEX.matches(style)) { "Generated span style does not match VS Code allowlist: $style" }
        val inner = if (pill) "&nbsp;$escaped&nbsp;" else escaped
        return """<span style="$style">$inner</span>"""
    }
}
