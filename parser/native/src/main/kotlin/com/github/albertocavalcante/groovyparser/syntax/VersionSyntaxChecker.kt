// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.syntax

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeature
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersion
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFinding
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFindingKind
import org.codehaus.groovy.ast.ModuleNode

/**
 * Reports syntax that a target Groovy version does not accept, in source that the bundled Groovy 4 compiler parsed.
 *
 * No per-version compiler runs. The source was parsed once, as Groovy 4; this reads the resulting [ModuleNode] and
 * one lexer pass, and compares each construct it finds with the compiler-free table in
 * [com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeatures].
 *
 * | Feature | Detected from |
 * |---|---|
 * | lambda, method-reference, do-while | the AST node of that name |
 * | not-in, not-instanceof, identity-comparison, elvis-assignment | the operator token of a `BinaryExpression` |
 * | safe-index | a `BinaryExpression` on the `[` operator with `isSafe` |
 * | array-initializer | an `ArrayExpression` with no size expressions |
 * | var-declaration | a `var` token that starts a declaration, with a name after it on the same line |
 * | try-with-resources | the `(` after `try` (the AST desugars the resources) |
 * | interface-default-method | a `default` modifier in the body of an interface the AST turned into a trait |
 * | switch-arrow | the `->` of a `case` or `default` label (the AST drops it) |
 * | switch-expression | a `switch` token that does not start a statement |
 * | record, sealed, non-sealed, permits | the keyword token in the header of a class the AST shows as such |
 * | for-classic-comma | a `ClosureListExpression` nested in the initializer or update slot of a `for` header |
 * | for-multi-assignment | a multiple-assignment `DeclarationExpression` in the initializer of a `for` header |
 * | nested-code-block | a `BlockStatement` directly in a block, not a `case`, `default`, `finally` or `L: { }` |
 * | decimal-no-leading-zero | a floating-point token that starts with `.` |
 * | range-exclusive-left | a `<..` or `<..<` token |
 * | inner-class-new | a `new` token after `.`, followed by a name and `(` or `<` on the same line |
 * | intersection-cast-lambda | `( Name & Name )` followed by a lambda head, parameters in parentheses and `->` |
 * | var-multi-assignment | a `var` token, a parenthesised list and `=`, at the start of a declaration |
 *
 * A keyword used as a name (`m.default`, `[switch: 1]`, `o.try(1)`) is never reported.
 *
 * Limits: a comment lexes as a line break, so `x /* c */ switch` reads as a new line (a miss, never a false
 * report). A switch expression is told from a statement by the token before `switch`, so one that follows a closure
 * arrow, a map key's colon or a line that ends without `=`, `,`, `(`, `[` or `?` is read as a statement and not
 * reported (its arrows still are). Syntax newer than 4.0 fails to parse as Groovy 4, so it is never seen here.
 *
 * Not detected, a miss and never a false report: a bare `{ }` block at the top level of a script. Accepted edge case: a
 * user method named `new` called as `F.new String('a')` is reported as an inner creation (a warning on 2.4).
 *
 * Accepted edge case: a closure parameter whose default value is `(X & Y) (args)` followed by the closure arrow,
 * such as `def c = { v = (Runnable & Serializable) (2) -> v }`, is reported as intersection-cast-lambda on 2.x
 * although 2.4.21 compiles it.
 *
 * Accepted edge case: Groovy 2.4 code that calls a user-defined method named `var` with a command expression
 * (`var y` at the start of a statement) is reported as a `var` declaration; it cannot be told apart by tokens.
 *
 * Not detected (the oracle corpus has the case; the reason is why a Groovy 4 parse cannot tell it apart):
 *
 * - `val-declaration`: Groovy 4 reads `val x = 1` as a declaration of a type called `val`, the same tree as any type
 *   name. Only 6.0 gives `val` a meaning.
 * - A closure after an intersection cast, `(Runnable & Serializable) { }`: valid and unchanged on every level, so
 *   there is nothing to report. Only the lambda form is.
 *
 * Features of 5.0 and 6.0 (`yield` returns, `instanceof` patterns, `_` placeholders, destructuring, `defer`) fail
 * to parse as Groovy 4, so no AST exists to read; the agreement test lists their cases as not parseable.
 *
 * Each construct is an error ([VersionSyntaxFindingKind.UNSUPPORTED])
 * on a target below the level that compiles it and a warning ([VersionSyntaxFindingKind.MEANING_DIFFERS])
 * from there until the level that gives it its modern meaning. Both levels come from the real-compiler oracle and are
 * kept equal to it by `VersionSyntaxOracleAgreementTest`.
 *
 * Coordinates are 1-based line and column, UTF-16 columns, end exclusive (see [VersionSyntaxFinding]). Pass the
 * module of a parse at any compile phase from conversion on, with the exact source text that was parsed. Lines end
 * at `\n` only, as in Groovy's lexer; columns are converted from Groovy's code points to UTF-16 units.
 */
object VersionSyntaxChecker {
    /**
     * Every construct in [module] that [target] rejects or reads differently, in source order. A construct the target
     * rejects is [VersionSyntaxFindingKind.UNSUPPORTED]; one it accepts but reads differently is
     * [VersionSyntaxFindingKind.MEANING_DIFFERS].
     */
    fun check(module: ModuleNode, source: String, target: GroovySyntaxVersion): List<VersionSyntaxFinding> =
        detect(module, source).mapNotNull { it.findingFor(target) }

    /** Every construct from the table found in [module], whatever the target, in source order. */
    internal fun detect(module: ModuleNode, source: String): List<SyntaxOccurrence> =
        detect(module, source, lexSyntaxTokens(source))

    internal fun detect(module: ModuleNode, source: String, tokens: List<SyntaxToken>): List<SyntaxOccurrence> {
        val lines = SourceLines(source)
        val findings = LinkedHashSet<SyntaxOccurrence>()
        val sink = { feature: GroovySyntaxFeature, range: SourceRange ->
            findings += SyntaxOccurrence(
                feature = feature,
                startLine = range.startLine,
                startColumn = range.startColumn,
                endLine = range.endLine,
                endColumn = range.endColumn,
            )
        }
        AstSyntaxScan.scan(module, lines, sink)
        ShapeSyntaxScan(source, tokens, lines, sink).scan()
        TokenSyntaxScan(tokens, lines, sink).apply {
            scanTokens()
            scanClassHeaders(module)
        }
        return findings.sortedWith(
            compareBy({ it.startLine }, { it.startColumn }, { it.endLine }, { it.endColumn }, { it.feature.id }),
        )
    }
}

/** One use of [feature] in a source, before a target version decides what it means. */
internal data class SyntaxOccurrence(
    val feature: GroovySyntaxFeature,
    val startLine: Int,
    val startColumn: Int,
    val endLine: Int,
    val endColumn: Int,
) {
    val featureId: String get() = feature.id

    /** The finding for a project on [target], or `null` when the target accepts the construct with its meaning. */
    fun findingFor(target: GroovySyntaxVersion): VersionSyntaxFinding? = feature.kindFor(target)?.let { kind ->
        VersionSyntaxFinding(
            featureId = feature.id,
            kind = kind,
            compilesSince = feature.compilesSince,
            meaningSince = feature.meaningSince,
            meaningDiffersReason = feature.meaningDiffersReason,
            startLine = startLine,
            startColumn = startColumn,
            endLine = endLine,
            endColumn = endColumn,
        )
    }
}
