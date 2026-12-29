// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.api.AnalysisCompilerPolicy
import com.github.albertocavalcante.groovyparser.api.GroovySourceNesting
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxCheckResult
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeatures
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFinding
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFindingKind
import com.github.albertocavalcante.groovyparser.ast.CompilationUnit
import com.github.albertocavalcante.groovyparser.internal.GroovyAstConverter
import groovy.lang.GroovyClassLoader
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.CompilationFailedException
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.ErrorCollector
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.control.io.StringReaderSource
import org.codehaus.groovy.control.messages.ExceptionMessage
import org.codehaus.groovy.control.messages.SimpleMessage
import org.codehaus.groovy.control.messages.SyntaxErrorMessage
import org.codehaus.groovy.control.messages.WarningMessage
import org.codehaus.groovy.syntax.SyntaxException
import java.util.ServiceConfigurationError
import org.codehaus.groovy.control.CompilationUnit as GroovyCompilationUnit

/**
 * Parses Groovy source code and creates Abstract Syntax Trees.
 *
 * This is the main entry point for parsing Groovy code. You can either use
 * this class directly with configuration, or use [StaticGroovyParser] for
 * convenience methods.
 *
 * Example usage:
 * ```kotlin
 * val parser = GroovyParser()
 * val result = parser.parse("class Foo {}")
 * if (result.isSuccessful) {
 *     val unit = result.result.get()
 *     println(unit.types[0].name) // "Foo"
 * }
 * ```
 *
 * Error Recovery:
 * By default, the parser operates in lenient mode, attempting to recover from
 * errors and return partial ASTs when possible. All errors are collected as
 * [Problem]s with appropriate severity levels.
 */
// TODO(#586): Address detekt lint debt in parser/core.
//   See: https://github.com/albertocavalcante/gvy/issues/586
class GroovyParser(val configuration: ParserConfiguration = ParserConfiguration()) {
    private val logger = KotlinLogging.logger {}

    companion object {
        /** Default tolerance level for lenient parsing mode */
        private const val DEFAULT_LENIENT_TOLERANCE = 10
        private const val MAX_NESTING = 100

        private const val LEVEL_CHECK_SOURCE_NAME = "Script.groovy"

        /**
         * Converts a native Groovy ModuleNode to our custom CompilationUnit.
         *
         * This is useful when you already have a ModuleNode from another parser
         * (like GroovyParserFacade) and want to use the JavaParser-like AST.
         *
         * Each call creates a new converter instance to ensure thread-safety.
         *
         * @param moduleNode the native Groovy ModuleNode
         * @param source optional source code for comment extraction
         * @return the converted CompilationUnit
         */
        fun convertFromNative(moduleNode: ModuleNode, source: String? = null): CompilationUnit =
            GroovyAstConverter().convert(moduleNode, source)
    }

    /**
     * Parses Groovy source code and returns a [ParseResult] containing
     * the [CompilationUnit] or any problems encountered.
     *
     * In lenient mode (default), the parser will attempt to recover from
     * errors and return a partial AST with problems. In strict mode,
     * a null result is returned when the source does not compile or cannot
     * be converted. A [ParserConfiguration.languageLevel] error does not
     * discard the AST: it is reported in the problems next to it.
     *
     * @param code the Groovy source code to parse
     * @return a [ParseResult] containing the parsed AST or problems
     */
    @Suppress("TooGenericExceptionCaught")
    fun parse(code: String): ParseResult<CompilationUnit> {
        GroovySourceNesting.scan(code, MAX_NESTING).exceededAt?.let { at ->
            val pos = Position(at.line, at.column + 1)
            val problem = Problem.error(
                "Source nesting exceeds maximum supported depth ($MAX_NESTING)",
                pos,
                Range(pos, pos),
            )
            return ParseResult(null, listOf(problem))
        }

        val problems = mutableListOf<Problem>()

        try {
            val config = createCompilerConfiguration()

            return GroovyClassLoader(Thread.currentThread().contextClassLoader).use { classLoader ->
                val compilationUnit = GroovyCompilationUnit(config, null, classLoader)
                val sourceUnit = SourceUnit(
                    "Script.groovy",
                    StringReaderSource(code, config),
                    config,
                    classLoader,
                    compilationUnit.errorCollector,
                )
                compilationUnit.addSource(sourceUnit)

                val hadCompilationError = runCompilation(compilationUnit, problems)
                if (hadCompilationError && !configuration.lenientMode) {
                    collectProblems(compilationUnit.errorCollector, problems)
                    return@use ParseResult(null, problems)
                }

                collectProblems(compilationUnit.errorCollector, problems)
                // Source that does not parse has its syntax errors already; a level check needs a readable tree.
                if (problems.none { it.isError }) checkLanguageLevel(code, problems)
                extractCompilationUnit(compilationUnit, code, problems)
            }
        } catch (e: Exception) {
            return handleInternalError(e, problems)
        }
    }

    /**
     * Adds problems for what [ParserConfiguration.languageLevel] rejects or reads differently: an error for a
     * construct the level does not compile, a warning for one it reads with another meaning.
     *
     * Nothing is checked when no construct in the profile can be reported at the level (the level is the one the
     * bundled parser reads, or newer). Otherwise a missing checker is a warning, never a silent pass.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun checkLanguageLevel(code: String, problems: MutableList<Problem>) {
        val level = configuration.languageLevel
        val target = level.syntaxVersion
        if (target >= GroovySyntaxFeatures.all.maxOf { it.meaningSince }) return

        // A broken provider on the class path fails with an Error, at the lookup or in the check.
        val result = try {
            configuration.syntaxVersionCheckSource()?.check(code, LEVEL_CHECK_SOURCE_NAME, target)
                ?: GroovySyntaxCheckResult.NotParseable("no syntax version checker is available")
        } catch (e: Exception) {
            checkFailure(e)
        } catch (e: ServiceConfigurationError) {
            checkFailure(e)
        } catch (e: LinkageError) {
            checkFailure(e)
        }
        when (result) {
            is GroovySyntaxCheckResult.Checked -> result.findings.forEach { finding ->
                levelProblem(level, finding)?.let(problems::add)
            }
            is GroovySyntaxCheckResult.NotParseable -> problems.add(notChecked(level, result.reason))
        }
    }

    private fun checkFailure(failure: Throwable): GroovySyntaxCheckResult {
        logger.warn(failure) { "Language level check failed: ${failure.message}" }
        return GroovySyntaxCheckResult.NotParseable(failure.message ?: failure.javaClass.simpleName)
    }

    /** Added even when warnings are not collected: a skipped check must never read as a pass. */
    private fun notChecked(level: GroovyLanguageLevel, reason: String): Problem =
        Problem.warning("Language level ${level.name} was not checked: $reason")

    private fun levelProblem(level: GroovyLanguageLevel, finding: VersionSyntaxFinding): Problem? {
        val label = GroovySyntaxFeatures.find(finding.featureId)?.label ?: finding.featureId
        val range =
            Range(Position(finding.startLine, finding.startColumn), Position(finding.endLine, finding.endColumn))
        return when (finding.kind) {
            VersionSyntaxFindingKind.UNSUPPORTED -> Problem.error(
                "$label: not accepted before Groovy ${finding.compilesSince} (language level ${level.version})",
                range.begin,
                range,
            )
            VersionSyntaxFindingKind.MEANING_DIFFERS -> if (
                configuration.collectWarnings && GroovySyntaxFeatures.find(finding.featureId)?.changesMeaning == true
            ) {
                Problem.warning(
                    "$label: read differently before Groovy ${finding.meaningSince} " +
                        "(language level ${level.version}): ${finding.meaningDiffersReason}",
                    range.begin,
                    range,
                )
            } else {
                null
            }
        }
    }

    private fun runCompilation(compilationUnit: GroovyCompilationUnit, problems: MutableList<Problem>): Boolean = try {
        compilationUnit.compile(Phases.CONVERSION)
        false
    } catch (e: CompilationFailedException) {
        logger.debug { "Compilation failed: ${e.message}" }
        true
    } catch (e: NoClassDefFoundError) {
        // A transform needed a class the server does not ship; keep the rest of the pipeline alive.
        logger.warn(e) { "Compilation hit a missing class" }
        val cause = e.cause?.message?.let { " (caused by: $it)" }.orEmpty()
        problems.add(Problem.error("Compilation hit a missing class: NoClassDefFoundError: ${e.message}$cause"))
        true
    }

    private fun extractCompilationUnit(
        compilationUnit: GroovyCompilationUnit,
        code: String,
        problems: MutableList<Problem>,
    ): ParseResult<CompilationUnit> {
        val moduleNode = compilationUnit.ast?.modules?.firstOrNull()

        return when {
            moduleNode != null -> convertModuleNode(moduleNode, code, problems)
            problems.isEmpty() || configuration.lenientMode -> ParseResult(CompilationUnit(), problems)
            else -> ParseResult(null, problems)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun convertModuleNode(
        moduleNode: ModuleNode,
        code: String,
        problems: MutableList<Problem>,
    ): ParseResult<CompilationUnit> = try {
        val sourceForComments = if (configuration.attributeComments) code else null
        val unit = GroovyAstConverter().convert(moduleNode, sourceForComments)
        ParseResult(unit, problems)
    } catch (e: Exception) {
        logger.warn(e) { "AST conversion error: ${e.message}" }
        problems.add(Problem.error("AST conversion error: ${e.message}"))
        if (configuration.lenientMode) ParseResult(CompilationUnit(), problems) else ParseResult(null, problems)
    }

    private fun handleInternalError(e: Exception, problems: MutableList<Problem>): ParseResult<CompilationUnit> {
        logger.error(e) { "Unexpected error during parsing" }
        problems.add(
            Problem(
                message = "Internal error: ${e.message}",
                position = null,
                range = null,
                severity = ProblemSeverity.ERROR,
                cause = e,
            ),
        )
        return ParseResult(null, problems)
    }

    private fun createCompilerConfiguration(): CompilerConfiguration = CompilerConfiguration().apply {
        targetDirectory = null
        sourceEncoding = configuration.characterEncoding.name()
        // Configure tolerance level for parsing
        tolerance = if (configuration.lenientMode) DEFAULT_LENIENT_TOLERANCE else 0
        // Never run transforms that need dependencies the server does not ship (or that fetch from the network).
        AnalysisCompilerPolicy.apply(this)
    }

    private fun collectProblems(errorCollector: ErrorCollector?, problems: MutableList<Problem>) {
        if (errorCollector == null) return

        errorCollector.errors?.forEach { error ->
            when (error) {
                is SyntaxErrorMessage -> handleSyntaxError(error.cause, problems)
                is ExceptionMessage -> handleExceptionMessage(error.cause, problems)
                is SimpleMessage -> problems.add(Problem.error(error.message ?: "Error"))
                else -> problems.add(Problem.error(error.toString()))
            }
        }

        if (configuration.collectWarnings) {
            errorCollector.warnings?.forEach { warning ->
                if (warning is WarningMessage) {
                    problems.add(Problem.warning(warning.message ?: "Warning"))
                }
            }
        }
    }

    private fun handleSyntaxError(cause: Exception?, problems: MutableList<Problem>) {
        if (cause !is SyntaxException) {
            problems.add(Problem.error(cause?.message ?: "Syntax error"))
            return
        }

        val range = createRange(cause)
        val position = range?.begin ?: if (cause.line > 0 && cause.startColumn > 0) {
            Position(cause.line, cause.startColumn)
        } else {
            null
        }

        problems.add(
            Problem(
                message = cause.message ?: "Syntax error",
                position = position,
                range = range,
                severity = ProblemSeverity.ERROR,
                cause = cause,
            ),
        )
    }

    private fun handleExceptionMessage(cause: Throwable?, problems: MutableList<Problem>) {
        problems.add(
            Problem(
                message = cause?.message ?: "Compilation error",
                position = null,
                range = null,
                severity = ProblemSeverity.ERROR,
                cause = cause,
            ),
        )
    }

    /**
     * Creates a Range from a SyntaxException if possible.
     */
    private fun createRange(e: SyntaxException): Range? {
        val startLine = e.line
        val startCol = e.startColumn
        val endLine = e.endLine
        val endCol = e.endColumn

        return if (startLine > 0 && startCol > 0) {
            val begin = Position(startLine, startCol)
            val end = if (endLine > 0 && endCol > 0) {
                Position(endLine, endCol)
            } else {
                // Fallback: end at same position
                begin
            }
            Range(begin, end)
        } else {
            null
        }
    }
}
