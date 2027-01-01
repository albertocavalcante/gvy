// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.gvy.gls.compilation.CompletionRepairResult
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.SnapshotSource
import com.github.albertocavalcante.gvy.gls.config.GroovyMode
import com.github.albertocavalcante.gvy.gls.dsl.completion.GroovyCompletions
import com.github.albertocavalcante.gvy.gls.indexing.WorkspaceSymbolIndex
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.CompletionStrategy
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.GroovyCompletionStrategy
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.JenkinsCompletionStrategy
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.MemberAccessCompletionStrategy
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.SpockCompletionStrategy
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.semantics.Receiver
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserDiagnostic
import com.github.albertocavalcante.nativeapi.ParserPosition
import com.github.albertocavalcante.nativeapi.ParserSeverity
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.control.CompilationFailedException
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.Position
import java.io.Closeable
import java.net.URI

/**
 * Request parameters for computing contextual completions at a cursor position.
 */
data class ContextualCompletionRequest(
    val uri: String,
    val line: Int,
    val character: Int,
    val compilationService: GroovyCompilationService,
    val semantics: GroovySemantics,
    val content: String,
)

/**
 * Context for completion operations.
 */
data class CompletionContext(
    val uri: URI,
    val line: Int,
    val character: Int,
    val ast: ASTNode,
    val astModel: GroovyAstModel,
    val tokenIndex: GroovyTokenIndex?,
    val compilationService: GroovyCompilationService,
    val content: String,
    val semantics: GroovySemantics,
    val moduleNode: ModuleNode?,
    val workspaceSymbolIndex: WorkspaceSymbolIndex? = null,
    val reliableSource: Boolean = false,
)

/**
 * Provides completion items for Groovy language constructs using clean DSL.
 */
object CompletionProvider {
    private val logger = KotlinLogging.logger {}

    // Stateless, so one instance of each serves every request and mode. Order is semantics: completions are
    // aggregated in list order.
    private val spockStrategy = SpockCompletionStrategy()
    private val groovyStrategy = GroovyCompletionStrategy()
    private val jenkinsStrategy = JenkinsCompletionStrategy()

    // After member access: Jenkins mode (and AUTO, which only resolves to it for Jenkins files) adds Jenkins steps.
    private val groovyModeStrategies: List<CompletionStrategy> = listOf(spockStrategy, groovyStrategy)
    private val jenkinsAwareStrategies: List<CompletionStrategy> =
        listOf(jenkinsStrategy, spockStrategy, groovyStrategy)

    // Note: IntelliJ uses "IntelliJIdeaRulezzz"
    // Kotlin LSP uses "RWwgUHN5IEtvbmdyb28g" (El Psy Kongroo)
    // See: https://github.com/Kotlin/kotlin-lsp/blob/main/features-impl/kotlin/src/com/jetbrains/ls/api/features/impl/common/kotlin/completion/rekot/completionUtils.kt
    internal const val DUMMY_IDENTIFIER = "BrazilWorldCup2026"

    /**
     * Get basic Groovy language completion items using DSL.
     */
    fun getBasicCompletions(): List<CompletionItem> = GroovyCompletions.basic()

    /**
     * Get contextual completions based on AST analysis.
     */
    @Suppress("LongParameterList") // Public API overload preserved for callers; prefer ContextualCompletionRequest
    suspend fun getContextualCompletions(
        uri: String,
        line: Int,
        character: Int,
        compilationService: GroovyCompilationService,
        semantics: GroovySemantics,
        content: String,
    ): List<CompletionItem> = getContextualCompletions(
        ContextualCompletionRequest(uri, line, character, compilationService, semantics, content),
    )

    /**
     * Get contextual completions based on AST analysis.
     */
    suspend fun getContextualCompletions(request: ContextualCompletionRequest): List<CompletionItem> {
        val uriObj = URI.create(request.uri)
        val compilationService = request.compilationService
        val content = request.content
        val line = request.line
        val character = request.character
        val source = compilationService.captureCompletion(uriObj, content) ?: return emptyList()
        RepairRequest(source, line, character, compilationService, content).use { repairRequest ->
            val items = try {
                val result = repairRequest.choose() ?: return emptyList()
                val selectedItems = repairRequest.lockFor(result).withLock {
                    val ast = result.ast
                    val repairedPreviousLine = CompletionContextDetector.repairsPreviousLineAssignment(content, line)
                    val contentTokenIndex = if (repairedPreviousLine) {
                        GroovyTokenIndex.build(content)
                    } else {
                        result.tokenIndex
                    }
                    if (ast == null) {
                        buildFallbackCompletions(
                            uriObj,
                            content,
                            Position(line, character),
                            contentTokenIndex,
                            compilationService,
                        )
                    } else {
                        buildCompletionsList(
                            CompletionContext(
                                uri = uriObj,
                                line = line,
                                character = character,
                                ast = ast,
                                astModel = result.astModel,
                                tokenIndex = contentTokenIndex,
                                compilationService = compilationService,
                                content = content,
                                semantics = request.semantics,
                                moduleNode = ast,
                                workspaceSymbolIndex = compilationService.getWorkspaceSymbolIndex(),
                                reliableSource = result.isSuccessful && !result.outcome.isDegraded,
                            ),
                        )
                    }
                }
                currentCoroutineContext().ensureActive()
                if (repairRequest.isCurrent()) repairRequest.remember(result)
                selectedItems
            } catch (e: CompilationFailedException) {
                logger.debug { "AST analysis failed for completion at $line:$character: ${e.message}" }
                buildFallbackCompletions(uriObj, content, Position(line, character), null, compilationService)
            }
            currentCoroutineContext().ensureActive()
            return if (repairRequest.isCurrent()) items else emptyList()
        }
    }

    /**
     * The strategies for one request in [mode]: member access first, then the shared per-mode list.
     *
     * Member access holds the request's [compilationService] (this provider is a process-wide object that
     * receives the service per call), so it is the one strategy built per request.
     */
    internal fun buildStrategies(
        mode: GroovyMode,
        compilationService: GroovyCompilationService,
        workspaceSymbolIndex: WorkspaceSymbolIndex?,
    ): List<CompletionStrategy> {
        val memberAccessStrategy = MemberAccessCompletionStrategy(compilationService, workspaceSymbolIndex)
        val modeStrategies = when (mode) {
            GroovyMode.GROOVY -> groovyModeStrategies
            GroovyMode.JENKINS, GroovyMode.AUTO -> jenkinsAwareStrategies
        }
        return listOf(memberAccessStrategy) + modeStrategies
    }

    internal data class ImportCompletionContext(
        val prefix: String,
        val isStatic: Boolean,
        val canSuggestStatic: Boolean,
        val line: Int,
        val replaceStartCharacter: Int,
        val replaceEndCharacter: Int,
    ) {
        // Static member completion is when we have a fully qualified class name followed by a dot
        // e.g., "import static java.lang.Math." (cursor after dot)
        // NOT "import static java.lang.Math" (cursor at end of class name)
        val isStaticMemberCompletion: Boolean
            get() = isStatic && prefix.endsWith('.') && prefix.substringBeforeLast('.').contains('.')

        val staticClassName: String?
            get() = if (isStaticMemberCompletion) prefix.substringBeforeLast('.') else null
    }

    internal sealed interface ContextType {
        /** Keep the variable name for Jenkins globals even when its type is unknown. */
        data class MemberAccess(val receiver: Receiver, val qualifier: Expression) : ContextType {
            val qualifierName: String? get() = (qualifier as? VariableExpression)?.name
        }
        data class TypeParameter(val prefix: String) : ContextType
    }

    /** Keep the freshness proofs of every copy that influenced the choice of completion context. */
    private class RepairRequest(
        private val source: SnapshotSource,
        private val line: Int,
        private val character: Int,
        private val service: GroovyCompilationService,
        private val content: String,
    ) : Closeable {
        private val repairs = mutableListOf<CompletionRepairResult>()
        private var reusedSelection = false

        // Groovy may resolve nodes lazily. Traverse a shared repair with one reader at a time.
        fun lockFor(result: ParseResult) = repairs.first { it.result === result }.identity.queryLock

        override fun close() = repairs.forEach { it.close() }

        fun isCurrent(): Boolean = source.isCurrent() && source.workerCurrent() && repairs.all { it.isCurrent() }

        fun remember(result: ParseResult) {
            if (reusedSelection || repairs.size < 2) return
            val selected = repairs.first { it.result === result }
            service.rememberCompletionSelection(
                source,
                content,
                line,
                character,
                selected,
                repairs.map {
                    it.isCurrent
                },
            )
        }

        private suspend fun compile(copy: String): ParseResult? {
            currentCoroutineContext().ensureActive()
            val repair = service.compileCompletionRepair(source, copy, line, character) ?: return null
            repairs.add(repair)
            return repair.result
        }

        private suspend fun initial(): ParseResult? {
            val copy = CompletionContextDetector.insertDummyIdentifier(content, line, character, withDef = false)
            val parsed = compile(copy) ?: return null
            val context = currentCoroutineContext()
            context.ensureActive()
            val constructor = if (parsed.ast == null) {
                CompletionContextDetector.constructorCompletionCopy(TextIndex(content), Position(line, character)) {
                    context.ensureActive()
                }
            } else {
                null
            }
            if (constructor == null) return parsed
            return compile(constructor)?.let { if (it.ast != null) it else parsed }
        }

        suspend fun choose(): ParseResult? {
            val selected = service.selectedCompletionRepair(source, content, line, character)
            if (selected != null) {
                repairs.add(selected)
                reusedSelection = true
                return selected.result
            }
            return chooseFresh()
        }

        private suspend fun chooseFresh(): ParseResult? {
            val first = initial() ?: return null
            // A bare name can be illegal in class bodies or static scopes. An unrelated error
            // would fail both copies, so only try a declaration when the dummy caused an error.
            val retry = !first.isSuccessful && CompletionContextDetector.isCleanInsertion(content, line, character) &&
                dummyCausedError(first.diagnostics, line, character)
            if (!retry) return first
            val declaration = CompletionContextDetector.insertDummyIdentifier(content, line, character, withDef = true)
            return compile(declaration)?.let { next ->
                val better = next.isSuccessful || next.diagnostics.size < first.diagnostics.size
                if (better && next.ast != null) next else first
            }
        }
    }
}

/** Whether an error diagnostic overlaps the dummy inserted at [line]:[character] (0-based). */
private fun dummyCausedError(diagnostics: List<ParserDiagnostic>, line: Int, character: Int): Boolean {
    val start = ParserPosition(line, character)
    val end = ParserPosition(line, character + CompletionProvider.DUMMY_IDENTIFIER.length)
    return diagnostics.any {
        it.severity == ParserSeverity.ERROR && !it.range.end.isBefore(start) && !end.isBefore(it.range.start)
    }
}

private fun ParserPosition.isBefore(other: ParserPosition): Boolean =
    line < other.line || (line == other.line && character < other.character)
