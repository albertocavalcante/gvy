// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.source

import java.util.Collections

/** Half-open absolute UTF-16 code-unit offsets into the snapshot's original string. */
public data class TextRange(public val start: Utf16Offset, public val endExclusive: Utf16Offset) {
    init {
        require(start.value <= endExclusive.value) { "Range ends before it starts" }
    }
}

/** A language and dialect understood by a frontend; neither identifies a loaded compiler. */
public data class SyntaxProfile(public val language: String, public val dialect: String)

/** One immutable element of a syntax tree. */
public sealed interface SyntaxElement {
    public val kind: String
    public val range: TextRange
}

/** An ordered, immutable group; error nodes use [isError]. */
public class SyntaxNode(
    override val kind: String,
    override val range: TextRange,
    children: List<SyntaxElement>,
    public val isError: Boolean = false,
) : SyntaxElement {
    public val children: List<SyntaxElement> = Collections.unmodifiableList(children.toList())

    init {
        var previous = range.start.value
        for (child in this.children) {
            require(child.range.start.value == previous && child.range.endExclusive.value <= range.endExclusive.value) {
                "Children must cover their parent in order, without gaps or overlaps"
            }
            previous = child.range.endExclusive.value
        }
        require(previous == range.endExclusive.value) { "Children must cover their parent" }
    }
}

/** Distinguishes source tokens from whitespace and comments, which must also be retained. */
public enum class SyntaxTokenKind { TOKEN, TRIVIA }

/** A source-backed token or trivia. Its text is obtained from the snapshot and [range]. */
public data class SyntaxToken(
    override val kind: String,
    override val range: TextRange,
    public val tokenKind: SyntaxTokenKind,
) : SyntaxElement

/** An expected element absent from the original text. */
public data class SyntaxMissing(override val kind: String, override val range: TextRange) : SyntaxElement {
    init {
        require(range.start == range.endExclusive) { "A missing element must be zero-width" }
    }
}

/** A diagnostic refers to the same original UTF-16 text as the tree. */
public data class SyntaxDiagnostic(public val message: String, public val range: TextRange)

/**
 * The producer owns incarnation allocation. Within one ownership domain it must advance [incarnation]
 * on every reopen of [documentId], even when the client reuses [revision]. Reusing the same epoch and
 * revision gives equal values. Compare these keys only within the domain that issued them.
 */
public data class SyntaxDocumentRevision(
    public val documentId: String,
    public val incarnation: OwnershipEpoch,
    public val revision: DocumentVersion,
)

/**
 * An immutable source capture and its syntax. Offsets are UTF-16 code units, including isolated
 * surrogates. A transport that cannot preserve them must refuse the input rather than replace it.
 * The caller supplies the document identity according to [SyntaxDocumentRevision].
 */
public class SyntaxSnapshot(
    public val text: String,
    public val document: SyntaxDocumentRevision,
    public val profile: SyntaxProfile,
    public val grammarRevision: String,
    public val root: SyntaxNode,
    diagnostics: List<SyntaxDiagnostic>,
) {
    public val diagnostics: List<SyntaxDiagnostic> = Collections.unmodifiableList(diagnostics.toList())
    public val lineIndex: Utf16LineIndex = Utf16LineIndex(text)

    init {
        require(root.range.start.value == 0 && root.range.endExclusive.value == text.length) {
            "The root must cover the original text"
        }
        require(this.diagnostics.all { it.range.endExclusive.value <= text.length }) {
            "Diagnostics must refer to the original text"
        }
    }
}

/** Cancellation and failure do not masquerade as an empty successful tree. */
public sealed interface SyntaxResult {
    public data class Success(public val snapshot: SyntaxSnapshot) : SyntaxResult
    public data object Cancelled : SyntaxResult
    public data class Failed(public val message: String) : SyntaxResult
}
