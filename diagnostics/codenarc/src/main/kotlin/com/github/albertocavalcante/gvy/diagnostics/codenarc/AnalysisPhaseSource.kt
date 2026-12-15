// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ClassCodeVisitorSupport
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.codenarc.analyzer.SuppressionAnalyzer
import org.codenarc.source.AbstractSourceCode
import org.codenarc.source.SourceCode
import java.net.URI
import kotlin.math.min

private val logger = KotlinLogging.logger {}

/**
 * The source of a rule that asks for an AST past CodeNarc's default phase, compiled by gvy instead of by CodeNarc.
 *
 * CodeNarc's own decorator for such rules compiles the linted text with a plain compilation unit, which runs the
 * local AST transforms of that text outside gvy's analysis policy, and the server must not run workspace code during
 * analysis. This class never reaches that compile: [getAst] and [getMethodCallExpressions] are overridden, so the
 * inherited private `init()` is not called, and the AST comes from [GroovyParserFacade] with an empty class path.
 *
 * The compile stops at [Phases.SEMANTIC_ANALYSIS] at the latest. CodeNarc's bundled rules need nothing later, and a
 * workspace could otherwise ask for a later phase through a rule's `compilerPhase` property. The rule is still told
 * the phase it asked for ([getAstCompilerPhase]), because it refuses any other.
 *
 * As in CodeNarc, a source that does not compile has no AST and rules skip it (see [compiledAst]).
 */
internal class AnalysisPhaseSource(
    private val delegate: SourceCode,
    private val requestedPhase: Int,
    private val uri: URI,
    private val parser: () -> GroovyParserFacade = { GroovyParserFacade() },
) : AbstractSourceCode() {
    private val module: ModuleNode? by lazy(::compiledAst)

    private val methodCalls: Map<ClassNode, List<MethodCallExpression>> by lazy {
        module?.let(::collectMethodCalls).orEmpty()
    }

    override fun getAstCompilerPhase(): Int = requestedPhase

    override fun getName(): String? = delegate.name

    override fun getPath(): String? = delegate.path

    override fun getText(): String? = delegate.text

    override fun getSuppressionAnalyzer(): SuppressionAnalyzer? = delegate.suppressionAnalyzer

    override fun getAst(): ModuleNode? = module

    override fun getMethodCallExpressions(): Map<ClassNode, List<MethodCallExpression>> = methodCalls

    /** Valid means compiled, as for CodeNarc's own sources; the inherited check would read a field that stays unset. */
    override fun isValid(): Boolean = module != null

    override fun toString(): String = "AnalysisPhaseSource(${delegate.name}, phase=$requestedPhase)"

    /**
     * The module at the phase gvy compiled to, or null when the text does not compile. CodeNarc leaves the AST null
     * when its compile throws; here that is a result with an error, a parser that gave up the requested phase or
     * fell back to an earlier one (for example because a class did not resolve), or a parser failure.
     */
    @Suppress("TooGenericExceptionCaught") // Like CodeNarc, any failure to compile means the source has no AST.
    private fun compiledAst(): ModuleNode? = try {
        val request = ParseRequest(
            uri = uri,
            content = delegate.text.orEmpty(),
            compilePhase = min(requestedPhase, Phases.SEMANTIC_ANALYSIS),
            parseMode = ParseMode.MINIMAL,
        )
        val result = parser().parse(request)
        if (result.isSuccessful && !result.outcome.isFallback()) result.ast else null
    } catch (e: Exception) {
        logger.warn { "No AST for ${delegate.name}: ${e.message}" }
        null
    }

    private fun ParseOutcome.isFallback(): Boolean =
        typesUnresolved || fallback != null

    private fun collectMethodCalls(module: ModuleNode): Map<ClassNode, List<MethodCallExpression>> =
        module.classes.associateWith { MethodCallCollector().also { visitor -> visitor.visitClass(it) }.calls }
}

/** Collects every method call of a class once, in visiting order, as CodeNarc's own collector does. */
private class MethodCallCollector : ClassCodeVisitorSupport() {
    val calls = mutableListOf<MethodCallExpression>()

    override fun visitMethodCallExpression(call: MethodCallExpression) {
        if (call !in calls) calls += call
        super.visitMethodCallExpression(call)
    }

    override fun getSourceUnit(): SourceUnit = throw UnsupportedOperationException()
}
