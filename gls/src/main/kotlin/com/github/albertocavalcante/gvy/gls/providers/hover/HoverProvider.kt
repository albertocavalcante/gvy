// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.findNodeAt
import com.github.albertocavalcante.groovyparser.ast.isHoverable
import com.github.albertocavalcante.groovyparser.ast.resolveToDefinition
import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.groovyparser.tokens.TokenContext
import com.github.albertocavalcante.gvy.build.TargetDependencySnapshot
import com.github.albertocavalcante.gvy.common.UriPathConverter
import com.github.albertocavalcante.gvy.gls.compilation.ClassNameQuery
import com.github.albertocavalcante.gvy.gls.compilation.CompiledDocumentSnapshot
import com.github.albertocavalcante.gvy.gls.compilation.DocumentCompileContext
import com.github.albertocavalcante.gvy.gls.compilation.DocumentTargetSelector
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.TargetSelection
import com.github.albertocavalcante.gvy.gls.compilation.WorkspaceModel
import com.github.albertocavalcante.gvy.gls.config.GroovyMode
import com.github.albertocavalcante.gvy.gls.config.ModeResolver
import com.github.albertocavalcante.gvy.gls.converters.toGroovyPosition
import com.github.albertocavalcante.gvy.gls.documentation.DocExtractor
import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.albertocavalcante.gvy.gls.documentation.DocumentationProvider
import com.github.albertocavalcante.gvy.gls.errors.GroovyLspException
import com.github.albertocavalcante.gvy.gls.errors.InvalidPositionException
import com.github.albertocavalcante.gvy.gls.errors.NodeNotFoundAtPositionException
import com.github.albertocavalcante.gvy.gls.errors.SymbolResolutionException
import com.github.albertocavalcante.gvy.gls.errors.invalidPosition
import com.github.albertocavalcante.gvy.gls.providers.hover.injected.DocLinkReference
import com.github.albertocavalcante.gvy.gls.providers.hover.injected.InjectedCommentKind
import com.github.albertocavalcante.gvy.gls.providers.hover.injected.InjectedHoverContext
import com.github.albertocavalcante.gvy.gls.providers.hover.injected.InjectedHoverDispatcher
import com.github.albertocavalcante.gvy.gls.providers.hover.model.CrossFileSourceReader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.DocumentationInheritance
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverRenderProfile
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverRenderer
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SemanticNote
import com.github.albertocavalcante.gvy.gls.providers.hover.model.applyHoverDocumentationEnrichment
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.ClassDeclarationHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.ClosureHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.ConstructorCallHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.DeclarationExpressionHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.FieldDeclarationHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.GenericHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.ImportHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.JenkinsParameterHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.JenkinsStepHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.LiteralHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.MethodCallHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.MethodDeclarationHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.PropertyExpressionHoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.strategies.VariableExpressionHoverStrategy
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.services.reflectSafely
import com.github.albertocavalcante.gvy.gls.sources.DocLookupOutcome
import com.github.albertocavalcante.gvy.gls.sources.HoverSourceDocCache
import com.github.albertocavalcante.gvy.gls.sources.SourceDocCacheKey
import com.github.albertocavalcante.gvy.gls.sources.SourceDocMemberKind
import com.github.albertocavalcante.gvy.gls.sources.SourceNavigator
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import com.github.albertocavalcante.gvy.jenkins.JenkinsFileDetector
import com.github.albertocavalcante.gvy.jenkins.WorkspaceRoots
import com.github.albertocavalcante.gvy.semantics.native.findDestructuringDeclaration
import com.github.albertocavalcante.gvy.semantics.native.findTypeTokenAt
import com.github.albertocavalcante.gvy.semantics.native.isClosureClosingOrBodyPosition
import com.github.albertocavalcante.gvy.semantics.native.isClosureSpecialVariable
import com.github.albertocavalcante.gvy.semantics.native.unwrapClosureAtOpenBrace
import com.github.albertocavalcante.gvy.source.Utf16Offset
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotatedNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.eclipse.lsp4j.Hover
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.io.IOException
import java.net.URI
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

/**
 * Kotlin-idiomatic hover provider for Groovy symbols.
 * Uses coroutines, extension functions, and null safety for clean async processing.
 *
 * This provider uses a strategy pattern to handle different AST node types.
 * Strategies are evaluated in order, and the first one that can handle the node is used.
 */
class HoverProvider(
    private val compilationService: GroovyCompilationService,
    private val documentProvider: DocumentProvider,
    private val contentGenerator: HoverContentGenerator,
    private val sourceNavigator: SourceNavigator? = null,
    /**
     * The workspace-independent strategies, evaluated in order after any Jenkins ones; the first that handles a
     * node and returns a hover wins. Built once and shared by every request, so they must hold no per-request
     * state. The last one should be a fallback.
     */
    baseStrategies: List<HoverStrategy> = DEFAULT_STRATEGIES,
    private val sourceDocCache: HoverSourceDocCache = compilationService.hoverSourceDocCache,
) {
    // The shared default is already immutable and is used as is; an injected list is copied defensively.
    private val baseStrategies: List<HoverStrategy> =
        if (baseStrategies === DEFAULT_STRATEGIES) DEFAULT_STRATEGIES else baseStrategies.toList()

    private val logger = KotlinLogging.logger {}

    // Groovydoc read from the current buffer, for a hover without a compiled snapshot
    private val documentationProvider = DocumentationProvider(documentProvider)

    /**
     * The strategies for this request, most specific first.
     *
     * The Jenkins strategies come first and exist only when a Jenkins strategy is active. They capture the
     * workspace's current [com.github.albertocavalcante.gvy.gls.project.JenkinsCapabilities] and server mode,
     * both of which change after construction, so they are built per request (two objects and a combined list).
     * Every other strategy is stateless and shared by every provider: with no Jenkins project this returns
     * [baseStrategies] itself and allocates nothing.
     */
    internal val strategies: List<HoverStrategy>
        get() {
            val jenkinsCapabilities = compilationService.workspaceManager.getJenkinsCapabilities()
                ?: return baseStrategies
            val modeResolver = ModeResolver.fromConfig(compilationService.serverConfiguration, jenkinsCapabilities)
            return listOf(
                // Jenkins step hover has high priority for method calls in Jenkins files
                JenkinsStepHoverStrategy(jenkinsCapabilities, modeResolver),
                JenkinsParameterHoverStrategy(jenkinsCapabilities, modeResolver),
            ) + baseStrategies
        }

    /**
     * Provide hover information for the symbol at the given position.
     * Returns null if no hover information is available.
     */
    suspend fun provideHover(
        uri: String,
        position: Position,
        renderProfile: HoverRenderProfile = HoverRenderProfile.STANDARD_MARKDOWN,
    ): Hover? = provideHoverInternal(uri, position, null, renderProfile)

    internal suspend fun provideHover(
        uri: String,
        position: Position,
        snapshot: CompiledDocumentSnapshot,
        renderProfile: HoverRenderProfile = HoverRenderProfile.STANDARD_MARKDOWN,
    ): Hover? = provideHoverInternal(uri, position, snapshot, renderProfile)

    private suspend fun provideHoverInternal(
        uri: String,
        position: Position,
        snapshot: CompiledDocumentSnapshot?,
        renderProfile: HoverRenderProfile,
    ): Hover? = withContext(Dispatchers.Default) {
        try {
            hoverForSource(uri, position, snapshot, renderProfile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: NodeNotFoundAtPositionException) {
            logger.debug { "No node found at position for hover: $e" }
            null
        } catch (e: InvalidPositionException) {
            logger.warn { "Invalid position for hover: $e" }
            null
        } catch (e: SymbolResolutionException) {
            logger.debug { "Symbol resolution failed for hover: $e" }
            null
        } catch (e: IllegalStateException) {
            logger.error(e) { "Error providing hover for $uri at ${position.line}:${position.character}" }
            null
        } catch (e: IllegalArgumentException) {
            val documentUri = URI.create(uri)
            val specificException = documentUri.invalidPosition(
                position.line,
                position.character,
                e.message ?: "Invalid arguments",
            )
            logger.error(e) { "Invalid arguments for hover: $specificException" }
            null
        } catch (e: GroovyLspException) {
            logger.error(e) { "LSP error providing hover for $uri at ${position.line}:${position.character}" }
            null
        } catch (e: IOException) {
            logger.error(e) { "I/O error providing hover for $uri at ${position.line}:${position.character}" }
            null
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // LSP hover boundary catch-all so unexpected provider/AST failures do not crash the server
            rethrowIfCancellationOrError(e)
            logger.error(e) { "Unexpected error providing hover for $uri at ${position.line}:${position.character}" }
            null
        }
    }

    private suspend fun hoverForSource(
        uri: String,
        position: Position,
        snapshot: CompiledDocumentSnapshot?,
        renderProfile: HoverRenderProfile,
    ): Hover? {
        val documentUri = URI.create(uri)
        if (snapshot == null) ensureAstPrepared(documentUri)
        val compiled = snapshot ?: compilationService.getCompiledSnapshot(documentUri)
        val source = compiled?.sourceText ?: documentProvider.get(documentUri) ?: return null
        val index = TextIndex(source)
        if (!index.isValidPosition(position)) return null

        val parseResult = compiled?.parseResult ?: compilationService.getParseResult(documentUri)
        val tokens = parseResult?.tokenIndex
        val request = HoverRenderRequest(
            documentUri = documentUri,
            snapshot = compiled,
            sourceText = source,
            reliableSource = parseResult?.isSuccessful == true && !parseResult.outcome.isDegraded,
            renderProfile = renderProfile,
            tokens = tokens,
        )
        val injectedContext = buildInjectedHoverContext(compilationService, request, index, position) { r, rng ->
            resolveDocLinkModel(r, rng, request)
        }
        val injected = DEFAULT_INJECTED_DISPATCHER.provideHover(injectedContext)
        return when {
            injected != null -> HoverRenderer.render(injected, renderProfile)
            !isHoverPosition(index, position, tokens) -> null
            else -> resolveHostHover(index, position, request)
        }
    }

    private suspend fun resolveHostHover(index: TextIndex, position: Position, request: HoverRenderRequest): Hover? {
        val codePointPos = checkNotNull(index.codePointPosition(position))
        val currentModule = module(request.documentUri, request.snapshot)
        resolveTokenOrOperatorHover(currentModule, index, position, codePointPos, request)?.let { return it }
        val rawNode = resolveHoverNode(request.documentUri, codePointPos.toGroovyPosition(), request.snapshot)
        val node = rawNode?.let { unwrapClosureAtOpenBrace(it, codePointPos.line + 1, codePointPos.character + 1) }
        val shouldSkip = node == null ||
            !node.isHoverable() ||
            isClosureClosingOrBodyPosition(node, codePointPos.line + 1, codePointPos.character + 1)
        return if (shouldSkip) {
            null
        } else {
            createHoverContent(node, request)?.apply {
                range = range?.let { index.utf16Range(it) } ?: hoverIdentifierRange(index, position)
            }
        }
    }

    private suspend fun resolveTokenOrOperatorHover(
        currentModule: ModuleNode?,
        index: TextIndex,
        position: Position,
        codePointPos: Position,
        request: HoverRenderRequest,
    ): Hover? {
        if (currentModule == null || findImportNodeAtLine(currentModule, codePointPos.line) != null) return null
        val offset = index.offsetOf(position)
        val typeHit = findTypeTokenAt(currentModule, request.sourceText, offset, codePointPos.line + 1)
        if (typeHit != null) {
            val targetType = enrichExternalClassNode(typeHit.type)
            val tightRange = Range(index.positionOf(typeHit.startOffset), index.positionOf(typeHit.endOffset))
            return createHoverContent(ClassExpression(targetType), request)?.apply { range = tightRange }
        }
        val operatorModel = contentGenerator.findOperatorHoverModel(
            moduleNode = currentModule,
            sourceText = request.sourceText,
            cursorOffset = offset,
            cursorLine1Based = codePointPos.line + 1,
        ) { start, end -> Range(index.positionOf(start), index.positionOf(end)) }
        return operatorModel?.let { HoverRenderer.render(it, request.renderProfile) }
    }

    private fun enrichExternalClassNode(type: ClassNode): ClassNode {
        val redirected = type.redirect()
        if (redirected.isPrimaryClassNode || redirected.isResolved) return type
        return reflectSafely({ "enriching external class node ${redirected.name}" }, type) {
            compilationService.classpathService.loadClass(redirected.name)?.let(ClassFileClassNodes::of)
                ?: ClassFileClassNodes.resolve(redirected.name, ClassFileClassNodes::class.java.classLoader)
                ?: type
        }
    }

    private suspend fun resolveDocLinkModel(
        reference: DocLinkReference,
        range: Range,
        request: HoverRenderRequest,
    ): HoverModel? {
        val currentModule = module(request.documentUri, request.snapshot)
        val workspace = compilationService.workspaceManager.current()
        val requestCompileContext = compilationService.workspaceManager
            .compileContextFor(request.documentUri, request.sourceText, workspace)
        return ExternalDocLinkResolver(
            compilationService = compilationService,
            documentProvider = documentProvider,
            excludeUri = request.documentUri,
            workspace = workspace,
            requestCompileContext = requestCompileContext,
        ).use { externalResolver ->
            val targetNode = reflectSafely({ "doc-link target resolution for ${reference.qualifier ?: ""}" }, null) {
                DocLinkTargetResolver.resolve(reference, currentModule, externalResolver::lookup)
            } ?: return@use null

            val astModel =
                request.snapshot?.parseResult?.astModel ?: compilationService.getAstModel(request.documentUri)
            val baseModel = reflectSafely({ "doc-link hover model for ${targetNode.javaClass.simpleName}" }, null) {
                contentGenerator.generateHoverModel(targetNode, currentModule, astModel, request.sourceText)
            } ?: return@use null
            val hoverContext = HoverContext(
                moduleNode = currentModule,
                contentGenerator = contentGenerator,
                documentUri = request.documentUri,
                astModel = astModel,
                reliableSource = request.reliableSource,
                sourceText = request.sourceText,
            )
            val enrichment = reflectSafely({ "doc-link documentation enrichment" }, HoverDocEnrichment()) {
                try {
                    resolveHoverDocumentation(targetNode, targetNode, hoverContext, request)
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    rethrowIfCancellationOrError(e)
                    logger.debug(e) { "Failed to enrich doc-link hover documentation" }
                    HoverDocEnrichment()
                }
            }
            baseModel.applyHoverDocumentationEnrichment(
                doc = enrichment.doc,
                inheritedFrom = enrichment.inheritedFrom,
                statusNoticeOverride = HoverSourceDocCache.LOADING_NOTICE.takeIf { enrichment.loading },
                clearExistingDoc = enrichment.clearExistingDoc,
            ).copy(range = range)
        }
    }

    private suspend fun ensureAstPrepared(documentUri: URI) {
        val hasAst = compilationService.getAst(documentUri) != null
        val hasVisitor = compilationService.getAstModel(documentUri) != null

        if (hasAst && hasVisitor) {
            return
        }

        val content = documentProvider.get(documentUri) ?: return

        runCatching {
            compilationService.compile(documentUri, content)
        }.onFailure { error ->
            rethrowIfCancellationOrError(error)
            logger.debug(error) { "HoverProvider: failed to compile $documentUri before hover" }
        }
    }

    /**
     * Resolve the appropriate node for hover display.
     */
    private fun resolveHoverNode(
        documentUri: URI,
        position: com.github.albertocavalcante.groovyparser.ast.types.Position,
        snapshot: CompiledDocumentSnapshot?,
    ): ASTNode? {
        val astVisitor = snapshot?.parseResult?.astModel ?: compilationService.getAstModel(documentUri)
        val symbolTable = snapshot?.parseResult?.symbolTable ?: compilationService.getSymbolTable(documentUri)

        // 1. Find the node at position
        val importNodeAtLine = findImportNodeAtLine(module(documentUri, snapshot), position.line)
        val nodeAtPosition = if (astVisitor != null) {
            astVisitor.getNodeAt(documentUri, position)
        } else {
            val ast = module(documentUri, snapshot)
            ast?.findNodeAt(position.line, position.character)
        } ?: importNodeAtLine ?: return null

        // Special-case imports:
        // Even when the position query returns a ClassNode (e.g. hovering on `List` in `import java.util.List`),
        // it is more intuitive to show the import statement hover rather than the referenced class.
        val importAwareNode = when {
            nodeAtPosition is ClassNode && importNodeAtLine != null -> importNodeAtLine
            else -> nodeAtPosition
        }

        logger.debug { "Found node at position: ${importAwareNode.javaClass.simpleName}" }

        // 2. If we have visitor/symbol table, try enhanced resolution
        if (astVisitor != null && symbolTable != null) {
            return resolveWithVisitor(importAwareNode, astVisitor, symbolTable, module(documentUri, snapshot))
        }

        // 3. Fallback resolution
        return resolveFallback(importAwareNode, astVisitor)
    }

    private fun module(documentUri: URI, snapshot: CompiledDocumentSnapshot?): ModuleNode? =
        if (snapshot != null) snapshot.parseResult.ast else compilationService.getAst(documentUri) as? ModuleNode

    /**
     * Create hover content using the strategy pattern with documentation enhancement, rendering once at the boundary.
     */
    private suspend fun createHoverContent(node: ASTNode, request: HoverRenderRequest): Hover? {
        val documentUri = request.documentUri
        val snapshot = request.snapshot
        val module = module(documentUri, snapshot)
        val context = HoverContext(
            moduleNode = module,
            contentGenerator = contentGenerator,
            documentUri = documentUri,
            astModel = snapshot?.parseResult?.astModel ?: compilationService.getAstModel(documentUri),
            reliableSource = request.reliableSource,
            sourceText = request.sourceText,
        )

        // A property access is described by what it reads: its resolved declaration and documentation.
        val declaration = (node as? PropertyExpression)?.let {
            val symbols = snapshot?.parseResult?.symbolTable ?: compilationService.getSymbolTable(documentUri)
            propertyDeclaration(it, context.astModel, symbols)
        }

        // Use strategy pattern to generate the base HoverModel unless a property access resolved to a declaration.
        val baseModel = if (node is PropertyExpression && declaration != null) {
            buildResolvedPropertyHoverModel(node, declaration, compilationService.classpathService::loadClass)
        } else {
            strategies
                .asSequence()
                .filter { it.canHandle(node) }
                .mapNotNull { it.generateHover(node, context) }
                .firstOrNull()
        } ?: return null

        logger.debug { "Generated base hover model for ${node.javaClass.simpleName}: ${baseModel.kind}" }

        val described = declaration ?: node
        val enrichment = try {
            if (node is PropertyExpression && declaration == null) {
                HoverDocEnrichment()
            } else {
                resolveHoverDocumentation(node, described, context, request)
            }
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Best-effort documentation enrichment; fall back to base hover on unexpected extractor errors
            rethrowIfCancellationOrError(e)
            logger.debug(e) { "Failed to get documentation for node" }
            HoverDocEnrichment()
        }

        val finalModel = baseModel.applyHoverDocumentationEnrichment(
            doc = enrichment.doc,
            inheritedFrom = enrichment.inheritedFrom,
            statusNoticeOverride = HoverSourceDocCache.LOADING_NOTICE.takeIf { enrichment.loading },
            replaceExistingDoc = node is MethodCallExpression,
            clearExistingDoc = enrichment.clearExistingDoc,
        )
        return HoverRenderer.render(finalModel, request.renderProfile)
    }

    @Suppress("ReturnCount")
    private suspend fun resolveHoverDocumentation(
        node: ASTNode,
        described: ASTNode,
        context: HoverContext,
        request: HoverRenderRequest,
    ): HoverDocEnrichment {
        // 1. Parameter declaration or parameter usage -> show enclosing method's @param documentation
        contentGenerator.resolveParameterOwner(described, context.moduleNode, context.astModel)
            ?.let { (paramName, enclosingMethod) ->
                val methodResult = resolveMethodDocumentation(enclosingMethod, context.moduleNode, request)
                val paramDesc = methodResult.doc.params[paramName]?.takeIf { it.isNotBlank() }
                return if (paramDesc != null) {
                    HoverDocEnrichment(doc = Documentation(summary = paramDesc, description = paramDesc))
                } else {
                    HoverDocEnrichment(loading = methodResult.loading)
                }
            }

        // 2. Method declaration or call resolving to a source MethodNode -> run full doc + inheritance pipeline
        val targetMethod = (described as? MethodNode)
            ?: contentGenerator.resolveMethodCallTarget(described, context.moduleNode, context.astModel)
                ?.targetMethodNode
        if (targetMethod != null) {
            return resolveMethodDocumentation(targetMethod, context.moduleNode, request)
        }

        // 3. Direct workspace / open-buffer / disk Groovydoc
        val direct = resolveDirectDocumentation(described, request.documentUri, request.snapshot)
        if (!direct.doc.isEmpty()) {
            return HoverDocEnrichment(doc = direct.doc)
        }
        if (direct.fromAuthoritativeOpenBuffer && !(node is ImportNode && node.isStar)) {
            return HoverDocEnrichment(clearExistingDoc = true)
        }

        // 4. Bounded source-JAR lookup for binary types, methods, constructors, fields, and annotation members
        val sourceTarget = contentGenerator.resolveSourceDocTarget(
            node,
            described,
            context.moduleNode,
            context.astModel,
        ) ?: return HoverDocEnrichment()
        return lookupSourceDoc(sourceTarget)
    }

    private suspend fun resolveDirectDocumentation(
        node: ASTNode,
        uri: URI,
        snapshot: CompiledDocumentSnapshot?,
    ): DirectDocResolution {
        val declaration = when (node) {
            is ClassNode -> node.redirect()
            is ClassExpression -> node.type.redirect()
            is ImportNode -> node.type?.redirect()
            else -> null
        } ?: node
        val attached = (declaration as? AnnotatedNode)?.let(DocExtractor::extractAttachedDocumentation)
            ?: Documentation.EMPTY
        val currentModule = module(uri, snapshot)

        if (declaration.isDeclaredInAnotherModule(currentModule)) {
            return resolveCrossFileDocumentation(declaration, attached)
        }
        val liveBuffer = documentProvider.get(uri)
        if (declaration.isWorkspaceDocDeclaration() && liveBuffer != null && declaration.lineNumber > 0) {
            return DirectDocResolution(
                doc = extractLiveSameFileDoc(liveBuffer, snapshot, declaration, contentGenerator),
                fromAuthoritativeOpenBuffer = true,
            )
        }
        val resolved = when {
            !attached.isEmpty() -> attached
            snapshot != null -> DocExtractor.extractDocumentation(snapshot.sourceText, declaration)
            else -> documentationProvider.getDocumentation(declaration, uri)
        }
        return DirectDocResolution(doc = resolved)
    }

    private suspend fun resolveCrossFileDocumentation(
        declaration: ASTNode,
        attached: Documentation,
    ): DirectDocResolution {
        val allowedRoots = compilationService.workspaceManager.trustedDocRoots()
        val targetSource = CrossFileSourceReader.read(
            declaringModuleOf(declaration)?.context?.name,
            documentProvider,
            allowedRoots,
        )
        val descriptor = contentGenerator.declarationLookupDescriptor(declaration)
        if (targetSource != null && targetSource.fromOpenBuffer) {
            val liveDoc = CrossFileSourceReader.extractAtLineOrShifted(
                targetSource.text,
                declaration.lineNumber,
                declaration.columnNumber,
                descriptor,
            )
            return DirectDocResolution(doc = liveDoc, fromAuthoritativeOpenBuffer = true)
        }
        val resolved = if (!attached.isEmpty()) {
            attached
        } else {
            targetSource?.let {
                CrossFileSourceReader.extractAtLineOrShifted(
                    it.text,
                    declaration.lineNumber,
                    declaration.columnNumber,
                    descriptor,
                )
            } ?: Documentation.EMPTY
        }
        return DirectDocResolution(doc = resolved)
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private suspend fun resolveMethodDocumentation(
        method: MethodNode,
        currentModule: ModuleNode?,
        request: HoverRenderRequest,
    ): HoverDocEnrichment {
        val direct = resolveDirectDocumentation(method, request.documentUri, request.snapshot)
        var doc = direct.doc
        var loading = false

        if (doc.isEmpty() && !direct.fromAuthoritativeOpenBuffer) {
            val binaryTarget = contentGenerator.resolveSourceDocTarget(method, method, currentModule, null)
            if (binaryTarget != null) {
                val outcome = lookupSourceDoc(binaryTarget)
                if (!outcome.doc.isEmpty()) doc = outcome.doc
                loading = loading || outcome.loading
            }
        }

        val needsInheritance = doc.isEmpty() || DocumentationInheritance.containsInheritDoc(doc)
        if (!needsInheritance) {
            return HoverDocEnrichment(doc = doc, loading = loading)
        }

        val hadOwnDoc = !doc.isEmpty()
        var inheritedFrom: SemanticNote? = null
        val candidates = overriddenMethodCandidates(method) { className ->
            currentModule?.classes?.firstOrNull { it.name == className }
        }
        for (candidate in candidates) {
            val candidateMethod = candidate.method
            val workspaceDoc = candidateMethod?.let {
                resolveDirectDocumentation(it, request.documentUri, request.snapshot).doc
            } ?: Documentation.EMPTY
            val parentResult = if (!workspaceDoc.isEmpty()) {
                HoverDocEnrichment(doc = workspaceDoc)
            } else {
                val paramTypes = (candidateMethod ?: method).parameters.map { it.type.name }
                lookupSourceDoc(
                    SourceDocTarget(
                        candidate.owner.name,
                        SourceDocMemberKind.METHOD,
                        method.name,
                        paramTypes.size,
                        paramTypes,
                    ),
                )
            }
            loading = loading || parentResult.loading
            if (!parentResult.doc.isEmpty()) {
                val paramNameMap = buildInheritedParamNameMap(method, candidateMethod, parentResult.doc)
                doc = DocumentationInheritance.merge(doc, parentResult.doc, paramNameMap)
                if (!hadOwnDoc && inheritedFrom == null) {
                    inheritedFrom =
                        DocumentationInheritance.inheritedFromNote(candidate.owner.nameWithoutPackage, method.name)
                }
                if (!doc.isEmpty() && !DocumentationInheritance.containsInheritDoc(doc)) break
            }
        }

        return HoverDocEnrichment(doc, inheritedFrom, loading, direct.fromAuthoritativeOpenBuffer && doc.isEmpty())
    }

    private suspend fun lookupSourceDoc(target: SourceDocTarget): HoverDocEnrichment {
        val navigator = sourceNavigator ?: return HoverDocEnrichment()
        val generation = sourceDocCache.generation()
        val classpathUri = compilationService.findClasspathClass(target.className) ?: return HoverDocEnrichment()
        val key = SourceDocCacheKey(
            generation = generation,
            className = target.className,
            kind = target.kind,
            memberName = target.memberName,
            arity = target.arity,
            paramSignature = target.parameterTypes?.joinToString(","),
            artifactUri = classpathUri.toString(),
        )
        return when (
            val outcome = sourceDocCache.lookupResult(key) {
                HoverSourceDocCache.fetchResultFromNavigator(navigator, classpathUri, key, target.parameterTypes)
            }
        ) {
            is DocLookupOutcome.Hit -> HoverDocEnrichment(doc = outcome.doc ?: Documentation.EMPTY)
            DocLookupOutcome.Loading -> HoverDocEnrichment(loading = true)
        }
    }

    private companion object {
        val DEFAULT_INJECTED_DISPATCHER: InjectedHoverDispatcher = InjectedHoverDispatcher()

        /**
         * The default workspace-independent strategies (order matters: more specific first, fallback last).
         * Stateless, so one list serves every provider; production builds a provider for each hover request.
         */
        val DEFAULT_STRATEGIES: List<HoverStrategy> = listOf(
            MethodDeclarationHoverStrategy(),
            ClassDeclarationHoverStrategy(),
            FieldDeclarationHoverStrategy(),
            ImportHoverStrategy(),
            DeclarationExpressionHoverStrategy(),
            VariableExpressionHoverStrategy(),
            MethodCallHoverStrategy(),
            ConstructorCallHoverStrategy(),
            PropertyExpressionHoverStrategy(),
            ClosureHoverStrategy(),
            LiteralHoverStrategy(),
            GenericHoverStrategy(),
        )
    }
}

private data class HoverRenderRequest(
    val documentUri: URI,
    val snapshot: CompiledDocumentSnapshot?,
    val sourceText: String,
    val reliableSource: Boolean,
    val renderProfile: HoverRenderProfile,
    val tokens: GroovyTokenIndex? = null,
)

private data class DirectDocResolution(val doc: Documentation, val fromAuthoritativeOpenBuffer: Boolean = false)

private data class HoverDocEnrichment(
    val doc: Documentation = Documentation.EMPTY,
    val inheritedFrom: SemanticNote? = null,
    val loading: Boolean = false,
    val clearExistingDoc: Boolean = false,
)

private fun ASTNode.isWorkspaceDocDeclaration(): Boolean =
    this is ClassNode || this is MethodNode || this is FieldNode || this is PropertyNode

private fun extractLiveSameFileDoc(
    liveBuffer: String,
    snapshot: CompiledDocumentSnapshot?,
    declaration: ASTNode,
    contentGenerator: HoverContentGenerator,
): Documentation = if (snapshot != null && liveBuffer == snapshot.sourceText) {
    DocExtractor.extractDocumentation(liveBuffer, declaration)
} else {
    CrossFileSourceReader.extractAtLineOrShifted(
        liveBuffer,
        declaration.lineNumber,
        declaration.columnNumber,
        contentGenerator.declarationLookupDescriptor(declaration),
    )
}

private fun buildInheritedParamNameMap(
    childMethod: MethodNode,
    parentMethod: MethodNode?,
    parentDoc: Documentation,
): Map<String, String> {
    val childParams = childMethod.parameters
    if (childParams.isEmpty() || parentDoc.params.isEmpty()) return emptyMap()
    val hasRealParentNames = parentMethod != null &&
        parentMethod.parameters.size == childParams.size &&
        parentMethod.parameters.any { it.name in parentDoc.params }
    if (hasRealParentNames) {
        val parent = requireNotNull(parentMethod)
        return parent.parameters.indices.associate { index ->
            parent.parameters[index].name to childParams[index].name
        }
    }
    // For binary parents without real parameter names, only remap unambiguously when there is a single parameter
    // (Javadoc @param tag order is not guaranteed to match formal parameter order for multi-parameter methods).
    val singleParam = childParams.size == 1 && parentDoc.params.size == 1
    return if (singleParam) {
        val parentKey = parentDoc.params.keys.single()
        val childName = childParams.single().name
        if (parentKey == childName) emptyMap() else mapOf(parentKey to childName)
    } else {
        emptyMap()
    }
}

private fun declaringModuleOf(node: ASTNode): ModuleNode? = when (node) {
    is ClassNode -> node.module
    is FieldNode -> node.declaringClass?.module ?: node.owner?.module
    is PropertyNode -> node.declaringClass?.module
    is MethodNode -> node.declaringClass?.module
    else -> null
}

/** Whether this class or member is declared in a module other than [current]. */
private fun ASTNode.isDeclaredInAnotherModule(current: ModuleNode?): Boolean {
    val declaring = declaringModuleOf(this)
    return when (this) {
        is ClassNode -> declaring !== current
        is MethodNode,
        is FieldNode,
        is PropertyNode,
        -> current != null && declaring !== current
        else -> declaring != null && current != null && declaring !== current
    }
}

private val TYPE_DECLARATION_KEYWORDS = setOf("class", "interface", "trait", "enum", "record")

private sealed interface TargetResolvedClass {
    data class Resolved(val identity: String, val classNode: ClassNode) : TargetResolvedClass
    data object Ambiguous : TargetResolvedClass
    data object NotFound : TargetResolvedClass
}

/**
 * Resolves external `{@link}` targets against the requesting document's target scope without
 * scanning the full compilation cache or returning stale cached declarations.
 *
 * Implements [AutoCloseable] so any per-target ordered classpath [URLClassLoader]s created for
 * binary class-file resolution stay open while lazy AST members are inspected and close cleanly
 * once the hover model has been rendered.
 */
private class ExternalDocLinkResolver(
    private val compilationService: GroovyCompilationService,
    private val documentProvider: DocumentProvider,
    excludeUri: URI,
    private val workspace: WorkspaceModel,
    requestCompileContext: DocumentCompileContext,
) : AutoCloseable {
    private val requestSelection: TargetSelection = requestCompileContext.selection
    private val excludeKey: String = canonicalFileKey(excludeUri)
    private val targetLoaders = LinkedHashMap<TargetDependencySnapshot, URLClassLoader>()
    private val targetCanonicalRoots = LinkedHashMap<TargetDependencySnapshot, List<Path>>()

    suspend fun lookup(fqn: String): DocLinkClassLookupResult = when (val req = requestSelection) {
        is TargetSelection.Selected -> when (val res = resolveForTarget(req.snapshot, fqn)) {
            is TargetResolvedClass.Resolved -> DocLinkClassLookupResult.Found(res.classNode)
            TargetResolvedClass.Ambiguous -> DocLinkClassLookupResult.Ambiguous
            TargetResolvedClass.NotFound -> DocLinkClassLookupResult.NotFound
        }
        is TargetSelection.Ambiguous -> lookupAcrossAmbiguousTargets(req.candidates, fqn)
        is TargetSelection.NotComplete -> lookupWithWorkspaceClasspath(fqn) { uri ->
            isInTargetRoots(uri, req.snapshot)
        }
        TargetSelection.Unowned -> lookupWithWorkspaceClasspath(fqn) { uri ->
            workspace.compileContextFor(UriPathConverter.toPath(uri)).selection == TargetSelection.Unowned
        }
        TargetSelection.LegacyOnly,
        TargetSelection.StrategyOverride,
        -> lookupWithWorkspaceClasspath(fqn) { true }
    }

    override fun close() {
        targetLoaders.values.forEach { loader ->
            runCatching { loader.close() }.onFailure { error -> rethrowIfCancellationOrError(error) }
        }
        targetLoaders.clear()
    }

    private suspend fun lookupAcrossAmbiguousTargets(
        candidates: List<TargetDependencySnapshot>,
        fqn: String,
    ): DocLinkClassLookupResult {
        var agreedId: String? = null
        var agreedNode: ClassNode? = null
        var sawFound = false
        var sawNotFound = false
        for (target in candidates) {
            when (val res = resolveForTarget(target, fqn)) {
                TargetResolvedClass.Ambiguous -> return DocLinkClassLookupResult.Ambiguous
                TargetResolvedClass.NotFound -> sawNotFound = true
                is TargetResolvedClass.Resolved -> {
                    if (sawNotFound || (agreedId != null && agreedId != res.identity)) {
                        return DocLinkClassLookupResult.Ambiguous
                    }
                    agreedId = res.identity
                    agreedNode = res.classNode
                    sawFound = true
                }
            }
        }
        return when {
            sawFound && sawNotFound -> DocLinkClassLookupResult.Ambiguous
            agreedNode != null -> DocLinkClassLookupResult.Found(agreedNode)
            else -> DocLinkClassLookupResult.NotFound
        }
    }

    private suspend fun resolveForTarget(target: TargetDependencySnapshot, fqn: String): TargetResolvedClass {
        val workspaceResult = resolveWorkspaceClass(fqn) { uri -> isInTargetRoots(uri, target) }
        if (workspaceResult !is TargetResolvedClass.NotFound) return workspaceResult
        return resolveBinaryForTarget(target, fqn)
    }

    private suspend fun lookupWithWorkspaceClasspath(
        fqn: String,
        isVisible: (URI) -> Boolean,
    ): DocLinkClassLookupResult = when (val workspaceResult = resolveWorkspaceClass(fqn, isVisible)) {
        is TargetResolvedClass.Resolved -> DocLinkClassLookupResult.Found(workspaceResult.classNode)
        TargetResolvedClass.Ambiguous -> DocLinkClassLookupResult.Ambiguous
        TargetResolvedClass.NotFound -> lookupWorkspaceClasspathClass(fqn)
    }

    private suspend fun resolveWorkspaceClass(fqn: String, isVisible: (URI) -> Boolean): TargetResolvedClass {
        var matchedKey: String? = null
        var matchedNode: ClassNode? = null
        for ((physicalKey, uri) in collectDeduplicatedCandidates(fqn, isVisible)) {
            val found = resolveCurrentClassInUri(uri, fqn) ?: continue
            if (matchedNode != null) return TargetResolvedClass.Ambiguous
            matchedKey = physicalKey
            matchedNode = found
        }
        return if (matchedNode != null && matchedKey != null) {
            TargetResolvedClass.Resolved("workspace:$matchedKey", matchedNode)
        } else {
            TargetResolvedClass.NotFound
        }
    }

    private val openUriByPhysicalKey: Map<String, URI> by lazy {
        documentProvider.getAllUris().associateBy(::canonicalFileKey)
    }

    private fun collectDeduplicatedCandidates(fqn: String, isVisible: (URI) -> Boolean): LinkedHashMap<String, URI> {
        val byPhysicalKey = LinkedHashMap<String, URI>()
        val simpleName = fqn.substringAfterLast('.').substringAfterLast('$')
        // Prefer open buffers over shadowed disk spellings with the same canonical physical file.
        for ((key, uri) in openUriByPhysicalKey) {
            if (key != excludeKey && isVisible(uri) && isOpenCandidateFor(uri, fqn, simpleName)) {
                byPhysicalKey[key] = uri
            }
        }
        val simpleKeys = buildSet {
            add(fqn.substringAfterLast('.'))
            if ('$' in fqn) add(simpleName)
        }
        simpleKeys.asSequence()
            .flatMap { key ->
                compilationService.symbolIndexingService.findClasses(ClassNameQuery.Exact(key)).asSequence()
            }
            .filter { symbol -> symbol.fullyQualifiedName == fqn && isVisible(symbol.uri) }
            .forEach { symbol ->
                val physicalKey = canonicalFileKey(symbol.uri)
                if (physicalKey != excludeKey) {
                    byPhysicalKey.putIfAbsent(physicalKey, openUriByPhysicalKey[physicalKey] ?: symbol.uri)
                }
            }
        return byPhysicalKey
    }

    private fun isOpenCandidateFor(uri: URI, fqn: String, simpleName: String): Boolean {
        val snapshot = documentProvider.getSnapshot(uri) ?: return false
        val cached = compilationService.getCompiledSnapshot(uri)
        val alreadyDeclares = cached != null &&
            cached.sourceText == snapshot.content &&
            cached.parseResult.ast?.classes?.any { !it.isScript && it.name == fqn } == true
        return alreadyDeclares || mightDeclareType(snapshot.content, simpleName)
    }

    private suspend fun resolveCurrentClassInUri(uri: URI, fqn: String): ClassNode? {
        val openSnapshot = documentProvider.getSnapshot(uri)
        val module = if (openSnapshot != null) {
            val cached = compilationService.getCompiledSnapshot(uri)
            if (cached != null && cached.sourceText == openSnapshot.content && cached.parseResult.isSuccessful) {
                cached.parseResult.ast
            } else {
                val result = compilationService.ensureCompiled(uri, openSnapshot)
                if (result.parseCompleted && result.sourceText == openSnapshot.content) {
                    result.ast as? ModuleNode
                } else {
                    null
                }
            }
        } else {
            val result = compilationService.ensureCompiled(uri)
            if (result != null && result.parseCompleted) result.ast as? ModuleNode else null
        }
        return module?.classes?.firstOrNull { cls -> !cls.isScript && cls.name == fqn }
    }

    private fun isInTargetRoots(uri: URI, target: TargetDependencySnapshot): Boolean {
        val path = UriPathConverter.toPath(uri) ?: return false
        val canonicalPath = DocumentTargetSelector.canonical(path)
        val roots = targetCanonicalRoots.getOrPut(target) {
            val project = target.target.projectDirectory
            target.sourceRoots.map { root ->
                DocumentTargetSelector.canonical(if (root.isAbsolute) root else project.resolve(root))
            }
        }
        return roots.any(canonicalPath::startsWith)
    }

    private fun resolveBinaryForTarget(target: TargetDependencySnapshot, fqn: String): TargetResolvedClass {
        val loader = targetClassLoader(target)
        val node = reflectSafely({ "loading target binary doc-link class $fqn" }, null) {
            ClassFileClassNodes.resolve(fqn, loader)
        } ?: return TargetResolvedClass.NotFound
        val resourceId = loader.getResource(fqn.replace('.', '/') + ".class")?.toString() ?: "builtin:$fqn"
        return TargetResolvedClass.Resolved("binary:$resourceId", node)
    }

    private fun targetClassLoader(target: TargetDependencySnapshot): ClassLoader {
        val runtimeParent = ClassFileClassNodes::class.java.classLoader
        if (target.artifacts.isEmpty()) return runtimeParent
        return targetLoaders.getOrPut(target) {
            val urls = target.artifacts
                .map { it.path }
                .filter { Files.exists(it) }
                .map { it.toUri().toURL() }
                .toTypedArray()
            URLClassLoader(urls, runtimeParent)
        }
    }

    private fun lookupWorkspaceClasspathClass(fqn: String): DocLinkClassLookupResult {
        if (compilationService.findClasspathClass(fqn) == null) return DocLinkClassLookupResult.NotFound
        val loaded = reflectSafely({ "loading classpath doc-link class $fqn" }, null) {
            compilationService.classpathService.loadClass(fqn)?.let(ClassFileClassNodes::of)
        }
        return if (loaded != null) DocLinkClassLookupResult.Found(loaded) else DocLinkClassLookupResult.NotFound
    }
}

private fun canonicalFileKey(uri: URI): String {
    val path = UriPathConverter.toPath(uri) ?: return uri.normalize().toString()
    return DocumentTargetSelector.canonical(path).toUri().normalize().toString()
}

private fun mightDeclareType(content: String, simpleName: String): Boolean {
    if (simpleName.isEmpty() || simpleName !in content) return false
    var fromIndex = 0
    while (fromIndex < content.length) {
        val match = content.indexOf(simpleName, fromIndex)
        if (match < 0) return false
        val end = match + simpleName.length
        val startBoundary = match == 0 || !Character.isJavaIdentifierPart(content[match - 1])
        val endBoundary = end == content.length || !Character.isJavaIdentifierPart(content[end])
        if (startBoundary && endBoundary && isPrecededByTypeKeyword(content, match)) return true
        fromIndex = match + 1
    }
    return false
}

private fun isPrecededByTypeKeyword(content: String, nameStart: Int): Boolean {
    var i = nameStart - 1
    while (i >= 0 && content[i].isWhitespace()) i--
    val keywordEnd = i + 1
    while (i >= 0 && Character.isJavaIdentifierPart(content[i])) i--
    val keywordStart = i + 1
    return keywordStart < keywordEnd && content.substring(keywordStart, keywordEnd) in TYPE_DECLARATION_KEYWORDS
}

private fun isJenkinsFileForHover(compilationService: GroovyCompilationService, documentUri: URI): Boolean {
    val config = compilationService.serverConfiguration
    val jenkinsCapabilities = compilationService.workspaceManager.getJenkinsCapabilities()
    if (jenkinsCapabilities != null) {
        return ModeResolver.fromConfig(config, jenkinsCapabilities)
            .isJenkinsModeEnabled(documentUri)
    }
    return when (config.groovyMode) {
        GroovyMode.JENKINS -> true
        GroovyMode.GROOVY -> false
        GroovyMode.AUTO -> {
            val patternRoots = WorkspaceRoots(listOfNotNull(compilationService.workspaceManager.getWorkspaceRoot()))
            JenkinsFileDetector(config.jenkinsConfig.filePatterns).isJenkinsFile(documentUri, patternRoots)
        }
    }
}

private fun enclosingStringRange(tokens: GroovyTokenIndex?, offset: Int): IntRange? {
    val span = tokens?.tokenAt(Utf16Offset(offset)) ?: return null
    if (span.context != TokenContext.StringLiteral || span.start >= span.end) return null
    return span.start until span.end
}

private fun enclosingCommentInfo(tokens: GroovyTokenIndex?, offset: Int): Pair<IntRange, InjectedCommentKind>? {
    val span = tokens?.tokenAt(Utf16Offset(offset)) ?: return null
    if (span.start >= span.end) return null
    val kind = when (span.context) {
        TokenContext.LineComment -> InjectedCommentKind.LINE
        TokenContext.BlockComment -> InjectedCommentKind.BLOCK
        else -> return null
    }
    return (span.start until span.end) to kind
}

private fun buildInjectedHoverContext(
    compilationService: GroovyCompilationService,
    request: HoverRenderRequest,
    index: TextIndex,
    position: Position,
    resolveDocLink: suspend (DocLinkReference, Range) -> HoverModel?,
): InjectedHoverContext {
    val tokens = request.tokens
    val offset = index.offsetOf(position)
    val stringRange = enclosingStringRange(tokens, offset)
    val commentInfo = enclosingCommentInfo(tokens, offset)
    return InjectedHoverContext(
        sourceText = request.sourceText,
        utf16Offset = offset,
        position = position,
        isInComment = tokens?.isInComment(offset) == true,
        isInString = tokens?.isInString(offset) == true,
        isJenkinsFile = isJenkinsFileForHover(compilationService, request.documentUri),
        textIndex = index,
        hasLexerTokenInfo = tokens != null,
        enclosingStringRange = stringRange,
        enclosingCommentRange = commentInfo?.first,
        commentKind = commentInfo?.second,
        isCodeAt = { off -> tokens == null || tokens.tokenAt(Utf16Offset(off))?.context == TokenContext.Code },
        stringLiteralRangeAt = tokens?.let { tok -> { off -> enclosingStringRange(tok, off) } },
        resolveDocLink = resolveDocLink,
    )
}

private fun findImportNodeAtLine(module: ModuleNode?, lspLine: Int): ImportNode? {
    module ?: return null
    val groovyLine = lspLine + 1

    // NOTE: Heuristic / tradeoff:
    // We match ImportNode by its start line to detect "hover inside import". This is intentionally simple,
    // but could be wrong for unusual formatting (multi-line imports) or synthetic imports. If this becomes
    // a real-world issue, prefer a position-aware import range check (requires reliable end coordinates).
    val allImports = sequenceOf(
        module.imports?.asSequence() ?: emptySequence(),
        module.starImports?.asSequence() ?: emptySequence(),
        module.staticImports?.values?.asSequence() ?: emptySequence(),
        module.staticStarImports?.values?.asSequence() ?: emptySequence(),
    ).flatten()

    return allImports.firstOrNull { it.lineNumber == groovyLine }
}

private fun resolveWithVisitor(
    node: ASTNode,
    visitor: GroovyAstModel,
    symbolTable: com.github.albertocavalcante.groovyparser.ast.SymbolTable,
    moduleNode: ModuleNode?,
): ASTNode = when (node) {
    is ClassNode -> {
        // For hover, prefer the import statement container when hovering inside an import.
        // This provides a more intuitive hover (shows the full import text), while definition still
        // resolves the referenced class via definition/type definition.
        val parent = visitor.getParent(node)
        if (parent is ImportNode) parent else node
    }

    is VariableExpression -> resolveVariable(node, visitor, symbolTable, moduleNode)
    is ConstantExpression -> resolveFallback(node, visitor)
    else -> node
}

private fun resolveVariable(
    node: VariableExpression,
    visitor: GroovyAstModel,
    symbolTable: com.github.albertocavalcante.groovyparser.ast.SymbolTable,
    moduleNode: ModuleNode?,
): ASTNode {
    val parent = visitor.getParent(node)
    return when {
        parent is DeclarationExpression && parent.leftExpression == node -> parent
        findDestructuringDeclaration(node, moduleNode) != null -> node
        isClosureSpecialVariable(node, moduleNode) -> node
        parent is MethodCallExpression && parent.isImplicitThis && parent.objectExpression === node -> parent
        else -> {
            val definition = node.resolveToDefinition(visitor, symbolTable, strict = false)
            when {
                definition == null -> node
                definition is DeclarationExpression && definition.isMultipleAssignmentDeclaration -> node
                else -> definition
            }
        }
    }
}

private fun resolveFallback(node: ASTNode, visitor: GroovyAstModel?): ASTNode {
    if (node is ConstantExpression) {
        val parent = visitor?.getParent(node)
        if (parent is MethodCallExpression && parent.method == node) {
            return parent
        }
    }
    return node
}
