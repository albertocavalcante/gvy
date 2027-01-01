// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

/**
 * Classification of the enclosing comment token when known from the Groovy lexer.
 */
enum class InjectedCommentKind {
    LINE,
    BLOCK,
}

/**
 * Parsed `{@link}` / `{@linkplain}` reference target passed to the host symbol-lookup callback.
 *
 * @property qualifier Class or FQN before `#`, or null for local `#member` links.
 * @property member Member name after `#`, or null for type-only links.
 * @property parameterTypes Normalized parameter types inside `(...)`, or null when omitted.
 * @property docCommentEndLine 0-based line where the enclosing doc comment ends.
 * @property followingDeclarationLine 0-based line of the first non-blank, non-annotation declaration line
 *   immediately following the doc comment, or null if none exists.
 */
data class DocLinkReference(
    val qualifier: String?,
    val member: String?,
    val parameterTypes: List<String>? = null,
    val docCommentEndLine: Int,
    val followingDeclarationLine: Int? = null,
)

/**
 * Read-only snapshot context for injected-language hover providers evaluated ahead of host AST strategies.
 *
 * @property sourceText Full source text of the document.
 * @property utf16Offset 0-based UTF-16 offset of the hover position in [sourceText].
 * @property position 0-based LSP hover position.
 * @property isInComment True when [utf16Offset] lies inside a comment token.
 * @property isInString True when [utf16Offset] lies inside a string or GString token.
 * @property isJenkinsFile True when Jenkins mode is active for the document.
 * @property textIndex Prebuilt UTF-16 line/offset index for [sourceText].
 * @property hasLexerTokenInfo True when lexer token ranges/predicates come from `GroovyTokenIndex`.
 * @property enclosingStringRange Half-open UTF-16 range (`start until end`) of the enclosing non-interpolated
 *   string literal token when known from the lexer, or null when unavailable or inside an interpolated GString.
 * @property enclosingCommentRange Half-open UTF-16 range (`start until end`) of the enclosing comment token
 *   when known from the lexer.
 * @property commentKind Whether [enclosingCommentRange] is a line or block comment.
 * @property isCodeAt Predicate returning true when a UTF-16 offset is a Groovy code token (not comment/string).
 * @property stringLiteralRangeAt Lookup returning the half-open UTF-16 range of a non-interpolated string literal
 *   token at the given UTF-16 offset when lexer info is available.
 * @property resolveDocLink Host symbol-lookup callback for resolving `{@link}` targets into a [HoverModel].
 */
data class InjectedHoverContext(
    val sourceText: String,
    val utf16Offset: Int,
    val position: Position,
    val isInComment: Boolean,
    val isInString: Boolean,
    val isJenkinsFile: Boolean,
    val textIndex: TextIndex = TextIndex(sourceText),
    val hasLexerTokenInfo: Boolean = false,
    val enclosingStringRange: IntRange? = null,
    val enclosingCommentRange: IntRange? = null,
    val commentKind: InjectedCommentKind? = null,
    val isCodeAt: (Int) -> Boolean = { true },
    val stringLiteralRangeAt: ((Int) -> IntRange?)? = null,
    val resolveDocLink: suspend (DocLinkReference, Range) -> HoverModel? = { _, _ -> null },
)
