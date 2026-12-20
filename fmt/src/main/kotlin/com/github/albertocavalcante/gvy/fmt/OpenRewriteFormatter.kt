// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.fmt

import com.github.albertocavalcante.gvy.common.text.ShebangUtils
import org.openrewrite.ParseExceptionResult
import org.openrewrite.SourceFile
import org.openrewrite.groovy.GroovyIsoVisitor
import org.openrewrite.groovy.marker.LambdaStyle
import org.openrewrite.groovy.marker.MultiVariable
import org.openrewrite.java.marker.TrailingComma
import org.openrewrite.java.tree.J
import org.openrewrite.java.tree.Space
import org.openrewrite.java.tree.Statement
import org.openrewrite.tree.ParseError
import org.slf4j.LoggerFactory
import java.util.UUID

class OpenRewriteFormatter internal constructor(
    private val checker: (original: String, edited: String) -> TokenStreamVerdict,
    private val operations: RewriteOperations,
) {
    internal constructor(checker: (String, String) -> TokenStreamVerdict) : this(checker, RewriteOperations())
    constructor() : this(TokenStreamGuard::check)

    /**
     * Formats [text], or returns it unchanged when formatting would change more than layout.
     *
     * Same as [formatChecked], for callers that only need the text. A refusal is logged at WARN
     * with the first token difference; callers that know the document should use [formatChecked]
     * and report the refusal themselves.
     */
    fun format(text: String): String {
        val outcome = formatChecked(text)
        if (outcome is FormatOutcome.Refused) {
            logger.warn("Refusing formatting result that would change the program: {}", outcome.reason, outcome.cause)
        }
        return outcome.text
    }

    /**
     * Formats [text] and checks the result with [TokenStreamGuard] before it leaves the formatter,
     * so the LSP formatting request, the "Format document" code action and `gls format` all share
     * the check. Does not log refusals: the caller knows which document they belong to.
     */
    fun formatChecked(text: String): FormatOutcome = preserveEngineFailure { checked(text) }

    private fun checked(text: String): FormatOutcome {
        val outcome = rewrite(text)
        if (outcome is FormatOutcome.Refused || outcome.text == text) return outcome

        val formatted = outcome.text
        val verdict = checker(text, formatted)
        return if (verdict.isSafe) {
            FormatOutcome.Formatted(formatted)
        } else {
            FormatOutcome.Refused(text, verdict.describe())
        }
    }

    /**
     * The formatter's own output, before [TokenStreamGuard] checks it.
     *
     * Tests use this to assert what the formatter produces, independent of whether the guard would refuse it.
     */
    internal fun formatUnchecked(text: String): String = preserveEngineFailure { rewrite(text).text }

    private inline fun <T> preserveEngineFailure(action: () -> T): T =
        runCatching(action).getOrElse { throw it.originalRecipeFailure() }

    private fun rewrite(text: String): FormatOutcome {
        if (text.isBlank()) return FormatOutcome.Unchanged(text)

        // NOTE: Shebang extraction is a heuristic workaround. OpenRewrite's GroovyParser doesn't
        // recognize shebangs because they're Unix shell directives, not Groovy syntax. We extract
        // them before parsing to prevent mangling, then restore them after formatting.
        //
        // Delegated to shared ShebangUtils to avoid duplication.
        val extraction = ShebangUtils.extractShebang(text)

        // Handle shebang-only files (no content to format)
        extraction.shebang?.let { shebang ->
            if (extraction.content.isBlank()) return result(text, shebang.trimEnd())
        }

        return rewriteContent(text, extraction.content, extraction.shebang)
    }

    private fun rewriteContent(original: String, content: String, shebang: String?): FormatOutcome {
        val operation = RewriteOperation()
        val sourceFiles = operations.parse(content, operation.context)
        val parseErrors = sourceFiles.filterIsInstance<ParseError>()
        operation.throwIfFailed(allowSourceErrors = parseErrors.isNotEmpty())
        if (parseErrors.isNotEmpty()) {
            val refusalReason = if (operation.hasUnsupportedSwitchExpressionFailure) {
                "formatting Groovy switch expressions is not yet supported by OpenRewrite (#2968)"
            } else {
                val unknown = parseErrors.firstOrNull { !it.isExpectedSourceRefusal() }
                if (unknown != null) throw unknown.toException()
                "the formatter cannot safely parse this source"
            }
            return FormatOutcome.Refused(original, refusalReason)
        }
        if (sourceFiles.size != 1 || sourceFiles.single().printAll() != content) {
            return FormatOutcome.Refused(original, "the formatter cannot reproduce this source before formatting")
        }

        val formattedText = printFormatted(sourceFiles, content, operation)

        // Restore shebang with normalized spacing (always one blank line)
        val restored = shebang?.let {
            "$it\n${formattedText.trimStart()}"
        } ?: formattedText
        return result(original, restored)
    }

    private fun printFormatted(sources: List<SourceFile>, original: String, operation: RewriteOperation): String {
        val restoreLayout = sourceLayoutRestorer(sources)
        val hiddenText = HiddenSpaceTextRestorer.recording(sources)
        val formattedSource = operations.rewrite(sources, operation.context)
        operation.throwIfFailed()
        if (formattedSource == null) return original

        // Change the LST only: a text-level pass would also rewrite string literals and comments (#1524).
        val layoutFixed = restoreLayout.visit(formattedSource, Unit) as SourceFile
        val declarationsFixed = DeclarationSpacing().visit(layoutFixed, Unit) as SourceFile
        val enumsFixed = EnumClosingBraceSpacing().visit(declarationsFixed, Unit) as SourceFile
        val collapsedSource = PostFormatWhitespaceCollapser().visit(enumsFixed, Unit) as SourceFile
        // Last, so no later pass can drop the text again; TokenStreamGuard still judges the printed result.
        val normalizedSource = hiddenText.restore(collapsedSource)
        val printed = operations.print(normalizedSource).normalizeLineEndings()
        operation.throwIfFailed()
        return printed
    }

    private fun ParseError.isExpectedSourceRefusal(): Boolean {
        val kind = markers.findFirst(ParseExceptionResult::class.java).orElse(null)?.exceptionType
            ?.substringAfterLast('.')
        return kind == "MultipleCompilationErrorsException" || kind == "CompilationFailedException" ||
            kind == "GroovySyntaxError" ||
            (kind == "IllegalStateException" && erroneous != null)
    }

    private fun result(original: String, formatted: String): FormatOutcome =
        if (original == formatted) FormatOutcome.Unchanged(original) else FormatOutcome.Formatted(formatted)

    /**
     * Normalizes line endings to Unix style (LF) for consistency.
     */
    private fun String.normalizeLineEndings(): String = replace("\r\n", "\n")

    /**
     * AutoFormat's Java text-block indenter also visits Groovy triple-quoted literals, where the
     * opening newline is optional and indentation belongs to the value (#1598). Formatting must
     * preserve literal spelling. Restore it by the original LST identity, leaving surrounding layout
     * to AutoFormat and retaining the token guard as the final check. Record inline closures during
     * the same traversal so restoring their layout needs no extra tree walks.
     *
     * TODO(#1598): remove after raw upstream formatting preserves Groovy literal spelling.
     *   See: https://github.com/albertocavalcante/gvy/issues/1598
     */
    private fun sourceLayoutRestorer(sources: List<SourceFile>): GroovyIsoVisitor<Unit> {
        val inlineClosures = mutableSetOf<UUID>()
        val originalLiterals = mutableMapOf<UUID, J.Literal>()
        val recorder = object : GroovyIsoVisitor<Unit>() {
            override fun visitLambda(lambda: J.Lambda, p: Unit): J.Lambda {
                if (lambda.hasInlineBody()) inlineClosures.add(lambda.id)
                return super.visitLambda(lambda, p)
            }

            override fun visitLiteral(literal: J.Literal, p: Unit): J.Literal {
                originalLiterals[literal.id] = literal
                return super.visitLiteral(literal, p)
            }
        }
        sources.forEach { recorder.visit(it, Unit) }
        return object : GroovyIsoVisitor<Unit>() {
            override fun visitLambda(lambda: J.Lambda, p: Unit): J.Lambda =
                super.visitLambda(lambda, p).restoreClosureLayout(lambda.id in inlineClosures)

            override fun visitLiteral(literal: J.Literal, p: Unit): J.Literal {
                val visited = super.visitLiteral(literal, p)
                val original = originalLiterals[visited.id] ?: return visited
                return visited.withValue(original.value).withValueSource(original.valueSource)
            }
        }
    }

    /**
     * AutoFormat clears the first parameter's prefix and treats a closure body like a Java block.
     * Keep explicit Groovy parameters separated from the opening brace. For a single statement
     * originally inline, restore only the two boundary spaces, retaining all edits within the body.
     *
     * TODO(#393): remove when raw rewrite-groovy preserves both layouts.
     *   See: https://github.com/albertocavalcante/gvy/issues/393
     */
    private fun J.Lambda.restoreClosureLayout(inlineBody: Boolean): J.Lambda {
        val style = markers.findFirst(LambdaStyle::class.java).orElse(null) ?: return this
        val first = parameters.parameters.firstOrNull()
        if (style.isJavaStyle || !style.isArrow || first !is J.VariableDeclarations) return this

        val spaced = if (parameters.prefix == Space.EMPTY && first.prefix == Space.EMPTY) {
            withParameters(parameters.withPrefix(Space.SINGLE_SPACE))
        } else {
            this
        }

        val block = body as? J.Block ?: return spaced
        return if (inlineBody) spaced.withBody(block.restoreInlineSpacing()) else spaced
    }

    private fun J.Block.restoreInlineSpacing(): J.Block {
        val statement = statements.singleOrNull() ?: return this
        if (!statement.prefix.isPlainLayout() || !end.isPlainLayout()) return this
        val inline = statement.withPrefix<Statement>(Space.SINGLE_SPACE)
        return withStatements(listOf(inline)).withEnd(Space.SINGLE_SPACE)
    }

    private fun J.Lambda.hasInlineBody(): Boolean {
        val block = body as? J.Block ?: return false
        val statement = block.statements.singleOrNull() ?: return false
        return statement.prefix.isInline() && block.end.isInline()
    }

    private fun Space.isInline(): Boolean = comments.isEmpty() && '\n' !in whitespace && '\r' !in whitespace

    private fun Space.isPlainLayout(): Boolean = comments.isEmpty() && whitespace.isBlank()

    /**
     * Visitor that collapses multiple consecutive spaces within code.
     *
     * TODO(#formatter-upstream): once OpenRewrite collapses redundant spaces for Groovy scripts, drop this visitor.
     */
    private class PostFormatWhitespaceCollapser : GroovyIsoVisitor<Unit>() {
        override fun visitSpace(space: Space?, loc: Space.Location, p: Unit): Space {
            val actualSpace = space ?: return super.visitSpace(null, loc, p)

            val shouldCollapse = actualSpace.whitespace.length > 1 &&
                '\n' !in actualSpace.whitespace &&
                actualSpace.comments.isEmpty()

            val updatedSpace = if (shouldCollapse) {
                val collapsed = MULTIPLE_SPACES_REGEX.replace(actualSpace.whitespace, " ")
                actualSpace.withWhitespace(collapsed)
            } else {
                actualSpace
            }

            return super.visitSpace(updatedSpace, loc, p)
        }

        companion object {
            private val MULTIPLE_SPACES_REGEX = Regex(" {2,}")
        }
    }

    /**
     * Removes the extra spaces `AutoFormat` puts into variable and parameter declarations (#1524).
     *
     * rewrite-groovy stores the space in front of a declared name in the name's own prefix, and gives an
     * untyped declaration (`def x = 1`, the parameter in `f(x)`) an empty identifier as its type, or no
     * type at all (`for (x in xs)`). `AutoFormat` then adds a space in the variable's prefix as well, so
     * `String s` prints as `String  s`, `def x` as `def  x` and `f(x)` as `f( x)`. Each of those runs is
     * split across adjacent LST nodes, so [PostFormatWhitespaceCollapser] cannot see it as one run. It
     * also puts a space before the `,` of a multi-variable declaration (`def a = 1 , b`).
     *
     * This visitor merges the adjacent prefixes. In an untyped declaration, the name keeps one space
     * when an annotation, a modifier or the `,` of a multi-variable declaration precedes it, and none
     * otherwise, because the declaration's own prefix already separates it from the previous token.
     *
     * TODO(#1598): drop this visitor once rewrite-groovy keeps the spacing of Groovy declarations.
     *   See: https://github.com/albertocavalcante/gvy/issues/1598
     */
    private class DeclarationSpacing : GroovyIsoVisitor<Unit>() {
        override fun visitMethodDeclaration(method: J.MethodDeclaration, p: Unit): J.MethodDeclaration {
            val declaration = super.visitMethodDeclaration(method, p)
            return declaration.withParameters(
                declaration.parameters.mapIndexed { index, parameter ->
                    if (index > 0 && parameter is J.VariableDeclarations && parameter.prefix.isInlineWhitespace()) {
                        parameter.withPrefix(parameter.prefix.withWhitespace(" "))
                    } else {
                        parameter
                    }
                },
            )
        }

        override fun visitVariable(
            variable: J.VariableDeclarations.NamedVariable,
            p: Unit,
        ): J.VariableDeclarations.NamedVariable {
            val named = super.visitVariable(variable, p)
            val namePrefix = named.name.prefix
            val mergeable = named.prefix.isInlineWhitespace() && '\n' !in namePrefix.whitespace &&
                (namePrefix.whitespace.isNotEmpty() || namePrefix.comments.isNotEmpty())
            if (!mergeable) return named
            // The variable's prefix and its name's prefix print back to back: move the name's prefix,
            // comments included, into the variable's prefix and keep a single run of whitespace.
            val whitespace = named.prefix.whitespace.ifEmpty { namePrefix.whitespace }
            val merged = namePrefix.withWhitespace(whitespace)
            return named.withPrefix(merged).withName(named.name.withPrefix(Space.EMPTY))
        }

        override fun visitVariableDeclarations(
            multiVariable: J.VariableDeclarations,
            p: Unit,
        ): J.VariableDeclarations {
            val declarations = super.visitVariableDeclarations(multiVariable, p).withoutSpaceBeforeComma()
            val firstVariable = declarations.variables.firstOrNull()
            if (firstVariable == null || !declarations.isUntypedWithInlineSpacing(firstVariable)) {
                return declarations
            }

            val precededByText = declarations.leadingAnnotations.isNotEmpty() ||
                declarations.modifiers.isNotEmpty() ||
                declarations.markers.findFirst(MultiVariable::class.java).isPresent
            val separator = if (precededByText) " " else ""
            val typePrefix = declarations.typeExpression?.prefix ?: Space.EMPTY
            return if (typePrefix.comments.isEmpty()) {
                // The empty type prints nothing: one separator before the name, comments included.
                declarations
                    .withTypeExpression(declarations.typeExpression?.withPrefix(Space.EMPTY))
                    .withVariables(
                        listOf(firstVariable.withPrefix(firstVariable.prefix.withWhitespace(separator))) +
                            declarations.variables.drop(1),
                    )
            } else {
                // A comment sits where the type would be (`def /* c */ x`): its suffix separates it
                // from the name, so the name needs no space of its own.
                declarations
                    .withTypeExpression(declarations.typeExpression?.withPrefix(typePrefix.withWhitespace(separator)))
                    .withVariables(listOf(firstVariable.withPrefix(Space.EMPTY)) + declarations.variables.drop(1))
            }
        }

        /**
         * The `,` that continues a multi-variable declaration directly follows the previous variable.
         * rewrite-groovy prints the declaration's own prefix and the marker's prefix before that `,`.
         * A comment before the `,` keeps one space in front of it.
         */
        private fun J.VariableDeclarations.withoutSpaceBeforeComma(): J.VariableDeclarations {
            val comma = markers.findFirst(MultiVariable::class.java).orElse(null) ?: return this
            val commaFirst = leadingAnnotations.isEmpty() && modifiers.isEmpty()
            if (!commaFirst || '\n' in prefix.whitespace || !comma.prefix.isInlineWhitespace()) return this
            val beforeComma = if (prefix.comments.isEmpty()) Space.EMPTY else prefix.withWhitespace(" ")
            return withPrefix(beforeComma).withMarkers(markers.setByType(comma.withPrefix(Space.EMPTY)))
        }

        /**
         * True when the declaration prints no type, so only the name follows its modifiers, and the
         * spaces in front of the name sit on one line. Comments may sit in the empty type's slot or in
         * front of the name, but not in both.
         */
        private fun J.VariableDeclarations.isUntypedWithInlineSpacing(
            firstVariable: J.VariableDeclarations.NamedVariable,
        ): Boolean {
            val type = typeExpression
            val untyped = type == null ||
                (type is J.Identifier && type.simpleName.isEmpty() && type.annotations.isEmpty())
            val typePrefix = type?.prefix ?: Space.EMPTY
            val variablePrefix = firstVariable.prefix
            val oneLine = '\n' !in typePrefix.whitespace && '\n' !in variablePrefix.whitespace &&
                (typePrefix.comments.isEmpty() || variablePrefix.isInlineWhitespace())
            return untyped && varargs == null && oneLine
        }

        private fun Space.isInlineWhitespace(): Boolean =
            comments.isEmpty() && '\n' !in whitespace && '\r' !in whitespace
    }

    /**
     * Keeps the whitespace between the last constant of a `;`-less enum and its closing `}` in one place (#1639).
     *
     * `AutoFormat` spreads that whitespace over the last constant's trailing space, the constant list's
     * trailing space and the body's end, and adds a line break and indentation on every pass, so each format
     * left one more blank line before the `}`. This visitor sums the three into the body's end: a line break and
     * the enum declaration's own indentation, or nothing when the enum stays on one line. Enums with a `;`, or
     * with comments in that whitespace, are left to `AutoFormat`.
     *
     * TODO(#1639): drop this visitor once rewrite-groovy formats `;`-less enums idempotently.
     *   See: https://github.com/albertocavalcante/gvy/issues/1639
     */
    private class EnumClosingBraceSpacing : GroovyIsoVisitor<Unit>() {
        override fun visitClassDeclaration(classDecl: J.ClassDeclaration, p: Unit): J.ClassDeclaration {
            val declaration = super.visitClassDeclaration(classDecl, p)
            return if (declaration.kind == J.ClassDeclaration.Kind.Type.Enum) tidied(declaration) else declaration
        }

        private fun tidied(declaration: J.ClassDeclaration): J.ClassDeclaration {
            val body = declaration.body
            val statement = body.padding.statements.singleOrNull()
            val constants = (statement?.element as? J.EnumValueSet)?.takeUnless { it.isTerminatedWithSemicolon }
            val enumValues = constants?.padding?.enums.orEmpty()
            val last = enumValues.lastOrNull()
            if (statement == null || constants == null || last == null) return declaration

            val trailingComma = last.markers.findFirst(TrailingComma::class.java).orElse(null)
            val spaces = listOfNotNull(last.after, statement.after, body.end, trailingComma?.suffix)
            val hasLineBreak = spaces.any { '\n' in it.whitespace }
            if (!hasLineBreak || spaces.any { it.comments.isNotEmpty() }) return declaration

            val closing = Space.EMPTY.withWhitespace("\n" + declaration.indentation())
            // A trailing comma keeps the whitespace after it in its marker, which prints before `after`.
            val tidyLast = last.withAfter(Space.EMPTY).let { padded ->
                if (trailingComma == null) {
                    padded
                } else {
                    padded.withMarkers(padded.markers.setByType(trailingComma.withSuffix(Space.EMPTY)))
                }
            }
            val tidyConstants = constants.padding.withEnums(enumValues.dropLast(1) + tidyLast)
            val tidyStatement = statement.withElement(tidyConstants).withAfter(Space.EMPTY)
            return declaration.withBody(body.padding.withStatements(listOf(tidyStatement)).withEnd(closing))
        }

        /** The indentation of the line the declaration starts on, or none when it follows other code. */
        private fun J.ClassDeclaration.indentation(): String {
            val afterBreaks = prefix.comments.map { it.suffix }.asReversed() + prefix.whitespace
            val lineStart = afterBreaks.firstOrNull { '\n' in it } ?: return ""
            return lineStart.substringAfterLast('\n')
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(OpenRewriteFormatter::class.java)
    }
}
