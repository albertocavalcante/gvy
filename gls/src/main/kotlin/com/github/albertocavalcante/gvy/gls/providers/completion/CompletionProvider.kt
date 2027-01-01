// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.directBlockCallPath
import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.groovyparser.tokens.TokenContext
import com.github.albertocavalcante.gvy.gls.compilation.CompletionRepairResult
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.SnapshotSource
import com.github.albertocavalcante.gvy.gls.config.GroovyMode
import com.github.albertocavalcante.gvy.gls.config.ModeResolver
import com.github.albertocavalcante.gvy.gls.dsl.completion.CompletionsBuilder
import com.github.albertocavalcante.gvy.gls.dsl.completion.GroovyCompletions
import com.github.albertocavalcante.gvy.gls.dsl.completion.completions
import com.github.albertocavalcante.gvy.gls.indexing.WorkspaceSymbolIndex
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.CompletionStrategy
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.CompletionStrategyContext
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.GroovyCompletionStrategy
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.ImportCompletionStrategy
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.JenkinsBlockContext
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.JenkinsCompletionStrategy
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.MemberAccessCompletionStrategy
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.SpockCompletionStrategy
import com.github.albertocavalcante.gvy.gls.providers.jenkins.isDeclarativeNodeAgentPath
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.jenkins.completion.JenkinsContextDetector
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.declarative.DeclarativePipelineSchema
import com.github.albertocavalcante.gvy.semantics.Receiver
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import com.github.albertocavalcante.gvy.semantics.native.SymbolExtractor
import com.github.albertocavalcante.gvy.source.Utf16Offset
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
import org.eclipse.lsp4j.Range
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
    private const val MAX_TYPE_COMPLETION_RESULTS = 20
    private const val MAX_INTERPOLATION_PREFIX = 65_536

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

    /** Whether an error diagnostic overlaps the dummy inserted at [line]:[character] (0-based). */
    private fun dummyCausedError(diagnostics: List<ParserDiagnostic>, line: Int, character: Int): Boolean {
        val start = ParserPosition(line, character)
        val end = ParserPosition(line, character + DUMMY_IDENTIFIER.length)
        return diagnostics.any {
            it.severity == ParserSeverity.ERROR && !it.range.end.isBefore(start) && !end.isBefore(it.range.start)
        }
    }

    private fun ParserPosition.isBefore(other: ParserPosition): Boolean =
        line < other.line || (line == other.line && character < other.character)

    /**
     * Provides best-effort completions when compilation or AST extraction fails.
     * This is intended for broken files (syntax errors, incomplete edits) so users
     * still get import, keyword, and snippet suggestions.
     */
    private suspend fun buildFallbackCompletions(
        uri: URI,
        content: String,
        position: Position,
        tokenIndex: GroovyTokenIndex?,
        compilationService: GroovyCompilationService,
    ): List<CompletionItem> {
        val importContext = CompletionContextDetector.detectImportCompletionContext(
            content = content,
            line = position.line,
            character = position.character,
            tokenIndex = tokenIndex,
        )
        if (importContext != null) {
            return completions { addImportCompletions(importContext, compilationService) }
        }
        val jenkins = compilationService.workspaceManager.getJenkinsCapabilities()
        val mode = ModeResolver.fromConfig(compilationService.serverConfiguration, jenkins)
        val metadata = if (mode.isJenkinsModeEnabled(uri) &&
            isBareGStringInterpolation(content, position, tokenIndex)
        ) {
            jenkins?.getAllMetadata(uri)
        } else {
            null
        }
        return completions {
            addKeywords()
            GroovyCompletions.basic().forEach(::add)
            if (metadata != null) {
                // Workspace vars/ completions scan scripts and insert calls. Only references belong here.
                with(JenkinsCompletionProvider) { addJenkinsGlobalVariables(metadata, jenkinsCapabilities = null) }
            }
        }
    }

    /** Recognize only a bare identifier in a real GString, not comments, literals or member access. */
    private fun isBareGStringInterpolation(
        content: String,
        position: Position,
        tokenIndex: GroovyTokenIndex?,
    ): Boolean {
        val index = TextIndex(content)
        val range = index.lineRange(position.line) ?: return false
        val start = index.offsetOf(range.start)
        val end = index.offsetOf(Position(position.line, position.character.coerceIn(0, range.end.character)))
        val prefix = content.substring(start, end)
        val marker = prefix.lastIndexOf("\${")
        if (marker < 0) return false
        val expression = prefix.substring(marker + 2).trimStart()
        val bare = (expression.isEmpty() || Character.isJavaIdentifierStart(expression.first())) &&
            expression.all(Character::isJavaIdentifierPart)
        val tokens = when {
            !bare -> null
            tokenIndex != null -> tokenIndex
            end <= MAX_INTERPOLATION_PREFIX -> GroovyTokenIndex.build(content.substring(0, end))
            else -> null
        }
        // Only a real opener ends a GString token at the dollar sign. Escaped markers are inside its text.
        val dollar = start + marker
        val span = tokens?.tokenAt(Utf16Offset(dollar))
        return span?.context == TokenContext.GString && span.end == dollar + 1
    }

    private suspend fun buildCompletionsList(ctx: CompletionContext): List<CompletionItem> {
        ctx.moduleNode?.let { ctx.semantics.inject(it) }

        // Extract symbol context
        val parserPosition = TextIndex(ctx.content).codePointPosition(Position(ctx.line, ctx.character))
        val symbolContext = SymbolExtractor.extractCompletionSymbols(
            ctx.ast,
            parserPosition?.line ?: ctx.line,
            parserPosition?.character ?: ctx.character,
            ctx.semantics,
        )

        // Get Jenkins capabilities and create mode resolver
        val jenkinsCapabilities = ctx.compilationService.workspaceManager.getJenkinsCapabilities()
        val modeResolver = ModeResolver(
            configuredMode = ctx.compilationService.serverConfiguration.groovyMode,
            jenkinsCapabilities = jenkinsCapabilities,
        )
        val mode = modeResolver.resolveMode(ctx.uri)
        val isJenkinsFile = mode == GroovyMode.JENKINS

        // Handle import completions (early return)
        val importContext = CompletionContextDetector.detectImportCompletionContext(
            content = ctx.content,
            line = ctx.line,
            character = ctx.character,
            tokenIndex = ctx.tokenIndex,
        )
        if (importContext != null) {
            return completions { addImportCompletions(importContext, ctx.compilationService) }
        }

        // Detect completion context. Node-agent ownership must come from the exact parser position.
        val jenkinsBlockContext = buildJenkinsBlockContext(ctx, isJenkinsFile, parserPosition)
        val nodeAgentCursor = parserPosition?.takeIf { jenkinsBlockContext?.isDeclarativeNodeAgent == true }
            ?.let { ctx.astModel.getNodeAt(ctx.uri, it.line, it.character) }
        val nodeAtCursor = nodeAgentCursor ?: CompletionContextDetector.findNodeAtOrBefore(
            ctx.astModel,
            ctx.uri,
            ctx.content,
            parserPosition?.line ?: ctx.line,
            parserPosition?.character ?: ctx.character,
        )

        val completionContext =
            CompletionContextDetector.detectCompletionContext(
                nodeAtCursor,
                ctx.astModel,
                ctx.semantics,
                ctx.moduleNode,
            )?.takeUnless {
                // A command or Jenkins block followed by the marker can parse as a property without a dot.
                it is ContextType.MemberAccess && it.receiver !is Receiver.ImplicitThis &&
                    !followsMemberAccessDot(ctx.content, ctx.line, ctx.character)
            }

        // Build strategy context
        val jenkinsMetadata = jenkinsCapabilities?.takeIf { isJenkinsFile }?.getAllMetadata(ctx.uri)

        val strategyContext = CompletionStrategyContext(
            baseContext = ctx,
            symbolContext = symbolContext,
            nodeAtCursor = nodeAtCursor,
            contextType = completionContext,
            mode = mode,
            isJenkinsFile = isJenkinsFile,
            jenkinsMetadata = jenkinsMetadata,
            jenkinsBlockContext = jenkinsBlockContext,
        )

        // Use strategies for general completions (call suspend function outside of completions builder)
        val strategies = buildStrategies(mode, ctx.compilationService, ctx.workspaceSymbolIndex)
        val strategyItems = CompletionStrategy.aggregate(strategies).complete(strategyContext).fold(
            ifLeft = { emptyList() },
            ifRight = { it },
        )

        return completions {
            // Add strategy items (includes member access, Spock, Jenkins, and Groovy completions)
            strategyItems.forEach(::add)

            // Handle contextual completions (TypeParameter - keep existing)
            if (handleContextualCompletions(completionContext, ctx, jenkinsMetadata)) {
                return@completions
            }
        }.filterNot {
            // The parsing copy declares the dummy (`def BrazilWorldCup2026` in a class body is a field);
            // it exists only there and must never reach the user.
            it.label?.contains(DUMMY_IDENTIFIER) == true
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

    private fun buildJenkinsBlockContext(
        ctx: CompletionContext,
        isJenkinsFile: Boolean,
        parserPosition: Position?,
    ): JenkinsBlockContext? {
        if (!isJenkinsFile) return null

        // Derive enclosing blocks from the parsed AST first; fall back to text scanning on
        // syntax errors, missing cursor nodes, or non-direct closure boundaries (e.g. `if` / `wrap(...)`).
        val cursorNode = parserPosition?.let { ctx.astModel.getNodeAt(ctx.uri, it.line, it.character) }
        val astPath = ctx.moduleNode?.let { ctx.astModel.directBlockCallPath(cursorNode, it) }
            ?.takeIf { it.isNotEmpty() || ctx.reliableSource }
        val isDeclarativeNodeAgent = astPath?.isDeclarativeNodeAgentPath() == true
        val enclosingBlocks = astPath?.map { it.name }
            ?: JenkinsContextDetector.detectFromDocument(ctx.content.lines(), ctx.line, ctx.character).enclosingBlocks
        val currentBlock = if (isDeclarativeNodeAgent) {
            "node"
        } else {
            enclosingBlocks.asReversed().firstOrNull {
                it != "node" && DeclarativePipelineSchema.containsBlock(it)
            }
        }
        val contextual = DeclarativePipelineSchema.getContextualStatementInstructions(
            currentBlock,
            enclosingBlocks,
        )
        val isDeclarativeBody = "pipeline" in enclosingBlocks && currentBlock != null && currentBlock != "script"
        val isStrictDeclarative = isDeclarativeNodeAgent || (isDeclarativeBody && "node" !in enclosingBlocks)

        return JenkinsBlockContext(
            currentBlock = currentBlock,
            blockCategories = DeclarativePipelineSchema.getCompletionCategories(currentBlock),
            innerInstructions = DeclarativePipelineSchema.getInnerInstructions(currentBlock) + contextual,
            isStrictDeclarative = isStrictDeclarative,
            enclosingBlocks = enclosingBlocks,
            statementInstructions = DeclarativePipelineSchema.getStatementInstructions(currentBlock) + contextual,
            isDeclarativeNodeAgent = isDeclarativeNodeAgent,
        )
    }

    // TODO(#864): Fix UnusedReceiverParameter warnings in CompletionsBuilder extensions.
    //   Several extension functions below don't use `this` but are defined as extensions for
    //   DSL consistency. Consider suppressing warnings or refactoring.
    //   See: https://github.com/albertocavalcante/gvy/issues/864

    @Suppress("UnusedParameter", "FunctionParameterNaming") // TODO: Use _metadata for Jenkins-specific completions
    private suspend fun CompletionsBuilder.handleContextualCompletions(
        completionContext: ContextType?,
        ctx: CompletionContext,
        _metadata: MergedJenkinsMetadata?,
    ): Boolean = when (completionContext) {
        // MemberAccess is handled via early return in buildCompletionsList
        is ContextType.MemberAccess -> false
        is ContextType.TypeParameter -> {
            logger.debug { "Adding type parameter classes for prefix '${completionContext.prefix}'" }
            addTypeParameterClasses(completionContext.prefix, ctx.compilationService)
            // Also add auto-import completions for unimported types
            addAutoImportCompletions(completionContext.prefix, ctx.uri, ctx.content, ctx.compilationService)
            false
        }

        null -> false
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

    /**
     * Keywords that have snippet versions in GroovyCompletions.basic().
     * These are excluded from addKeywords() to prevent duplicate completions (#857).
     */
    private val SNIPPET_KEYWORDS = setOf("def", "class", "interface", "enum", "if", "for", "while")

    private fun CompletionsBuilder.addKeywords() {
        val allKeywords = listOf(
            // Types
            "def", "void", "int", "boolean", "char", "byte",
            "short", "long", "float", "double", "String", "Object",
            // Control flow
            "if", "else", "for", "while", "do", "switch", "case", "default",
            "break", "continue", "return", "try", "catch", "finally", "throw",
            // Structure
            "class", "interface", "trait", "enum", "package", "import",
            // Modifiers
            "public", "protected", "private", "static", "final", "abstract",
            "synchronized", "transient", "volatile", "native",
            // Values/Other
            "true", "false", "null", "this", "super", "new", "in", "as", "assert",
        )
        // Filter out keywords that have snippet versions in GroovyCompletions.basic()
        allKeywords.filterNot { it in SNIPPET_KEYWORDS }.forEach { k ->
            keyword(
                keyword = k,
                doc = "Keyword/Type: $k",
            )
        }
    }

    /**
     * Adds import-specific completions (static keyword and matching class names).
     */
    private suspend fun CompletionsBuilder.addImportCompletions(
        ctx: ImportCompletionContext,
        compilationService: GroovyCompilationService,
    ) {
        val strategy = ImportCompletionStrategy(compilationService)
        strategy.addImportCompletions(
            ImportCompletionStrategy.ImportContext(
                prefix = ctx.prefix,
                isStatic = ctx.isStatic,
                canSuggestStatic = ctx.canSuggestStatic,
                line = ctx.line,
                replaceRange = Range(
                    Position(ctx.line, ctx.replaceStartCharacter),
                    Position(ctx.line, ctx.replaceEndCharacter),
                ),
            ),
            this,
        )
    }

    /**
     * Add class completions for type parameters (e.g., List<I...> → Integer).
     */
    private suspend fun CompletionsBuilder.addTypeParameterClasses(
        prefix: String,
        compilationService: GroovyCompilationService,
    ) {
        val classes =
            compilationService.classpathService.findClassesByPrefix(prefix, maxResults = MAX_TYPE_COMPLETION_RESULTS)
        logger.debug { "Found ${classes.size} classes for prefix $prefix" }

        classes.forEach { classInfo ->
            clazz(
                name = classInfo.simpleName,
                packageName = classInfo.packageName,
                doc = "Class: ${classInfo.fullName}",
            )
        }
    }

    /**
     * Add auto-import completions for types not yet imported.
     * Searches both workspace and classpath for matching types.
     */
    private suspend fun CompletionsBuilder.addAutoImportCompletions(
        prefix: String,
        uri: URI,
        content: String,
        compilationService: GroovyCompilationService,
    ) {
        val completions = AutoImportCompletionProvider.getTypeCompletions(
            prefix = prefix,
            uri = uri,
            content = content,
            compilationService = compilationService,
            classpathService = compilationService.classpathService,
        )

        // Add pre-built completion items directly (they already have additionalTextEdits)
        addAll(completions)
    }
}
