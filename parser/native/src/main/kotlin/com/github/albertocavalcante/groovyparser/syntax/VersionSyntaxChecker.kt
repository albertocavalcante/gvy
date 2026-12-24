// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.syntax

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeature
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersion
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFinding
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
 *
 * A keyword used as a name (`m.default`, `[switch: 1]`, `o.try(1)`) is never reported.
 *
 * Limits: a comment lexes as a line break, so `x /* c */ switch` reads as a new line (a miss, never a false
 * report). A switch expression is told from a statement by the token before `switch`, so one that follows a closure
 * arrow, a map key's colon or a line that ends without `=`, `,`, `(`, `[` or `?` is read as a statement and not
 * reported (its arrows still are). Syntax newer than 4.0 fails to parse as Groovy 4, so it is never seen here.
 *
 * Accepted edge case: Groovy 2.4 code that calls a user-defined method named `var` with a command expression
 * (`var y` at the start of a statement) is reported as a `var` declaration; it cannot be told apart by tokens.
 *
 * Not detected yet (3.0 and 4.0 syntax, to be added with the oracle agreement test): a comma in a `for` header,
 * multiple assignment in `for`, nested blocks, numbers such as `.5`, `<..` style ranges and Java-style inner `new`.
 *
 * Coordinates are 1-based line and column, UTF-16 columns, end exclusive (see [VersionSyntaxFinding]). Pass the
 * module of a parse at any compile phase from conversion on, with the exact source text that was parsed. Lines end
 * at `\n` only, as in Groovy's lexer; columns are converted from Groovy's code points to UTF-16 units.
 */
object VersionSyntaxChecker {
    /** Every construct in [module] whose feature was introduced after [target], in source order. */
    fun check(module: ModuleNode, source: String, target: GroovySyntaxVersion): List<VersionSyntaxFinding> =
        detect(module, source).filter { it.since > target }

    /** Every construct from the table found in [module], whatever the version that introduced it, in source order. */
    fun detect(module: ModuleNode, source: String): List<VersionSyntaxFinding> {
        val lines = SourceLines(source)
        val findings = LinkedHashSet<VersionSyntaxFinding>()
        val sink = { feature: GroovySyntaxFeature, range: SourceRange ->
            findings += VersionSyntaxFinding(
                featureId = feature.id,
                since = feature.since,
                startLine = range.startLine,
                startColumn = range.startColumn,
                endLine = range.endLine,
                endColumn = range.endColumn,
            )
        }
        AstSyntaxScan.scan(module, lines, sink)
        TokenSyntaxScan(lexSyntaxTokens(source), lines, sink).apply {
            scanTokens()
            scanClassHeaders(module)
        }
        return findings.sortedWith(
            compareBy({ it.startLine }, { it.startColumn }, { it.endLine }, { it.endColumn }, { it.featureId }),
        )
    }
}
