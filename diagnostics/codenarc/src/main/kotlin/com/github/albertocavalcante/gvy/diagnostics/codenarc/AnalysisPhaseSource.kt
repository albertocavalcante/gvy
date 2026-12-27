// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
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
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import kotlin.math.min

/**
 * The source of a rule that asks for an AST past CodeNarc's default phase, compiled by gvy instead of by CodeNarc.
 *
 * CodeNarc's own decorator for such rules compiles the linted text with a plain compilation unit, which runs the
 * local AST transforms of that text outside gvy's analysis policy, and the server must not run workspace code during
 * analysis. This class never reaches that compile: [getAst] and [getMethodCallExpressions] are overridden, so the
 * inherited private `init()` is not called, and the AST comes from [GroovyParserFacade]. The inherited `isValid()`
 * calls [getAst] and so follows the override.
 *
 * The compile resolves classes through [GroovyModuleClassPath], the server's own Groovy module jars (trusted, not
 * workspace code), as CodeNarc's compile did; without them an `import groovy.json.JsonOutput` would not resolve and
 * every later-phase rule would go silent. The facade disables global AST transforms it finds on a request class path,
 * and the classes of these jars reach the compiler as class-file nodes under the same analysis policy.
 *
 * A Jenkins-profile file ([AnalysisCompileProfile.JenkinsPipeline]) also gets Jenkins' default imports and, on its
 * class path, the process's private directory of the server's own Pipeline annotation declarations
 * ([JenkinsPipelineAnnotations]),
 * so `@NonCPS` and `@Library` resolve as they do in Jenkins (#2257). Nothing else is added: a plugin class such as
 * `hudson.model.Result` still does not resolve (#2751), and no path of the workspace is ever on the class path.
 *
 * The compile stops at [Phases.SEMANTIC_ANALYSIS] at the latest. CodeNarc's bundled rules need nothing later, and a
 * workspace could otherwise ask for a later phase through a rule's `compilerPhase` property. The rule is still told
 * the phase it asked for ([getAstCompilerPhase]), because it refuses any other.
 *
 * As in CodeNarc, a source that does not compile has no AST and rules skip it (see [compiledAst]); [skipped] says
 * so. Failures of the engine itself, and cancellation, are not compile failures and propagate out of [getAst].
 * Later-phase rules see a script class named after the file, where CodeNarc's own compile names it `None`.
 *
 * The caller owns the class loader of the parse result: [close] releases it, after all rules ran.
 */
internal class AnalysisPhaseSource(
    private val delegate: SourceCode,
    private val requestedPhase: Int,
    private val uri: URI,
    private val compileProfile: AnalysisCompileProfile = AnalysisCompileProfile.PlainGroovy,
    private val parser: () -> GroovyParserFacade = { GroovyParserFacade() },
) : AbstractSourceCode(),
    AutoCloseable {
    private var loader: AutoCloseable? = null

    private val module: ModuleNode? by lazy(::compiledAst)

    private var currentRule: String? = null
    private val askedWithoutAst = linkedSetOf<String>()
    private var failure: CompileFailure? = null

    private val methodCalls: Map<ClassNode, List<MethodCallExpression>> by lazy {
        Collections.unmodifiableMap(module?.let(::collectMethodCalls).orEmpty())
    }

    override fun getAstCompilerPhase(): Int = requestedPhase

    override fun getName(): String? = delegate.name

    override fun getPath(): String? = delegate.path

    override fun getText(): String? = delegate.text

    override fun getSuppressionAnalyzer(): SuppressionAnalyzer? = delegate.suppressionAnalyzer

    override fun getAst(): ModuleNode? = module.also(::recordAsk)

    override fun getMethodCallExpressions(): Map<ClassNode, List<MethodCallExpression>> =
        methodCalls.also { recordAsk(module) }

    /** Names the rule whose [getAst] and [getMethodCallExpressions] calls are recorded, until the next call. */
    fun beginRule(name: String) {
        currentRule = name
    }

    /**
     * The skip this source caused, or null when it compiled or no rule asked for its AST. Only rules that did ask
     * (so were enabled and applied to the file) are counted: a rule that never reached the AST skipped nothing.
     */
    fun skipped(): CompileFailure? = failure?.takeIf {
        askedWithoutAst.isNotEmpty()
    }?.copy(rules = askedWithoutAst.toList())

    private fun recordAsk(ast: ModuleNode?) {
        if (ast == null) currentRule?.let(askedWithoutAst::add)
    }

    override fun toString(): String = "AnalysisPhaseSource(${delegate.name}, phase=$requestedPhase)"

    /** Closes the class loader of the parse result, if the source was parsed. */
    override fun close() {
        loader?.close()
        loader = null
    }

    /**
     * The module at the phase gvy compiled to, or null when the text does not compile. CodeNarc leaves the AST null
     * when its compile throws; here that is a result with an error, or a degraded result (a parser that fell back to
     * an earlier phase, for example because a class did not resolve). Anything the parser throws propagates.
     */
    private fun compiledAst(): ModuleNode? {
        val request = compileRequest()
        val result = parser().parse(request)
        loader = result.compilationUnit.classLoader
        if (result.isSuccessful && !result.outcome.isDegraded) return result.ast
        // A file that does not even parse already has its syntax errors reported; only a file that parses but fails
        // the semantic compile (unresolved classes) is a silent skip, so only that one is recorded (#2749).
        if (parsesWithoutSyntaxErrors(request, result)) failure = CompileFailure.of(result)
        return null
    }

    /** The compile of [compileProfile]. */
    private fun compileRequest(): ParseRequest {
        val plain = ParseRequest(
            uri = uri,
            content = delegate.text.orEmpty(),
            classpath = GroovyModuleClassPath.jars,
            compilePhase = min(requestedPhase, Phases.SEMANTIC_ANALYSIS),
            parseMode = ParseMode.MINIMAL,
        )
        return when (compileProfile) {
            AnalysisCompileProfile.PlainGroovy -> plain
            is AnalysisCompileProfile.JenkinsPipeline -> {
                plain.copy(
                    // A Path is Iterable<Path>: `+ path` alone would add its name segments instead.
                    classpath = plain.classpath + listOf(JenkinsPipelineAnnotations.directory()),
                    defaultStarImports = compileProfile.starImports,
                    defaultImports = compileProfile.classImports,
                )
            }
        }
    }

    private fun parsesWithoutSyntaxErrors(request: ParseRequest, result: ParseResult): Boolean {
        if (request.compilePhase <= Phases.CONVERSION) return false
        // A clean retry with stubs passed conversion. Its result still carries the original missing-class
        // diagnostics, so it cannot supply a rule AST, but we already know the source parses.
        val unit = result.compilationUnit
        if (result.ast != null && unit.phase > Phases.CONVERSION && !unit.errorCollector.hasErrors()) return true

        val parsed = parser().parse(request.copy(compilePhase = Phases.CONVERSION))
        // The throwaway parse is only asked whether it succeeded; failing to release it must not fail the file.
        runCatching { (parsed.compilationUnit.classLoader as? AutoCloseable)?.close() }
        return parsed.isSuccessful
    }

    private fun collectMethodCalls(module: ModuleNode): Map<ClassNode, List<MethodCallExpression>> =
        module.classes.associateWith { MethodCallCollector().also { visitor -> visitor.visitClass(it) }.calls }
}

/**
 * The jars (or class directories) of the server's own Groovy modules, found by the code source of a marker class each.
 * They are trusted, not workspace code. Markers are looked up without initialising them, and a module the server does
 * not ship is skipped. Only modules without dependencies outside Groovy and the JDK are listed: a class whose
 * supertype is missing from the class path fails a rule that reads its members. When the server is one jar, every
 * marker names that jar.
 */
private object GroovyModuleClassPath {
    private val markers = listOf(
        "groovy.json.JsonSlurper",
        "groovy.xml.XmlSlurper",
        "groovy.text.SimpleTemplateEngine",
        "groovy.sql.Sql",
        "org.apache.groovy.datetime.extensions.DateTimeExtensions",
    )

    val jars: List<Path> by lazy { markers.mapNotNull(::locationOf).distinct() }

    private fun locationOf(className: String): Path? {
        val type = runCatching { Class.forName(className, false, AnalysisPhaseSource::class.java.classLoader) }
            .getOrElse { if (it is ClassNotFoundException || it is LinkageError) return null else throw it }
        val location = type.protectionDomain?.codeSource?.location ?: return null
        val path = runCatching { Path.of(location.toURI()) }.getOrNull()
        return path?.takeIf { Files.exists(it) }
    }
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
