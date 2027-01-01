// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.groovyparser.ast.directBlockCallPath
import com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex
import com.github.albertocavalcante.groovyparser.tokens.TokenContext
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.GroovyMode
import com.github.albertocavalcante.gvy.gls.config.ModeResolver
import com.github.albertocavalcante.gvy.gls.dsl.completion.CompletionsBuilder
import com.github.albertocavalcante.gvy.gls.dsl.completion.GroovyCompletions
import com.github.albertocavalcante.gvy.gls.dsl.completion.completions
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.CompletionStrategy
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.CompletionStrategyContext
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.ImportCompletionStrategy
import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.JenkinsBlockContext
import com.github.albertocavalcante.gvy.gls.providers.jenkins.isDeclarativeNodeAgentPath
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import com.github.albertocavalcante.gvy.jenkins.completion.JenkinsContextDetector
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.declarative.DeclarativePipelineSchema
import com.github.albertocavalcante.gvy.semantics.Receiver
import com.github.albertocavalcante.gvy.semantics.native.SymbolExtractor
import com.github.albertocavalcante.gvy.source.Utf16Offset
import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.net.URI

private val logger = KotlinLogging.logger {}
private const val MAX_TYPE_COMPLETION_RESULTS = 20
private const val MAX_INTERPOLATION_PREFIX = 65_536

/**
 * Keywords that have snippet versions in GroovyCompletions.basic().
 * These are excluded from addKeywords() to prevent duplicate completions (#857).
 */
private val SNIPPET_KEYWORDS = setOf("def", "class", "interface", "enum", "if", "for", "while")

/**
 * Provides best-effort completions when compilation or AST extraction fails.
 * This is intended for broken files (syntax errors, incomplete edits) so users
 * still get import, keyword, and snippet suggestions.
 */
internal suspend fun buildFallbackCompletions(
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

internal suspend fun buildCompletionsList(ctx: CompletionContext): List<CompletionItem> {
    ctx.moduleNode?.let { ctx.semantics.inject(it) }

    val importContext = CompletionContextDetector.detectImportCompletionContext(
        content = ctx.content,
        line = ctx.line,
        character = ctx.character,
        tokenIndex = ctx.tokenIndex,
    )
    if (importContext != null) {
        return completions { addImportCompletions(importContext, ctx.compilationService) }
    }

    val strategyContext = buildCompletionStrategyContext(ctx)
    val strategies = CompletionProvider.buildStrategies(
        strategyContext.mode,
        ctx.compilationService,
        ctx.workspaceSymbolIndex,
    )
    val strategyItems = CompletionStrategy.aggregate(strategies).complete(strategyContext).fold(
        ifLeft = { emptyList() },
        ifRight = { it },
    )

    return completions {
        strategyItems.forEach(::add)
        if (handleContextualCompletions(strategyContext.contextType, ctx, strategyContext.jenkinsMetadata)) {
            return@completions
        }
    }.filterNot {
        // The parsing copy declares the dummy (`def BrazilWorldCup2026` in a class body is a field);
        // it exists only there and must never reach the user.
        it.label?.contains(CompletionProvider.DUMMY_IDENTIFIER) == true
    }
}

private fun buildCompletionStrategyContext(ctx: CompletionContext): CompletionStrategyContext {
    val parserPosition = TextIndex(ctx.content).codePointPosition(Position(ctx.line, ctx.character))
    val symbolContext = SymbolExtractor.extractCompletionSymbols(
        ctx.ast,
        parserPosition?.line ?: ctx.line,
        parserPosition?.character ?: ctx.character,
        ctx.semantics,
    )

    val jenkinsCapabilities = ctx.compilationService.workspaceManager.getJenkinsCapabilities()
    val modeResolver = ModeResolver(
        configuredMode = ctx.compilationService.serverConfiguration.groovyMode,
        jenkinsCapabilities = jenkinsCapabilities,
    )
    val mode = modeResolver.resolveMode(ctx.uri)
    val isJenkinsFile = mode == GroovyMode.JENKINS

    val jenkinsBlockContext = buildJenkinsBlockContext(ctx, isJenkinsFile, parserPosition)
    // Node-agent ownership must come from the exact parser position.
    val nodeAgentCursor = parserPosition?.takeIf { jenkinsBlockContext?.isDeclarativeNodeAgent == true }
        ?.let { ctx.astModel.getNodeAt(ctx.uri, it.line, it.character) }
    val nodeAtCursor = nodeAgentCursor ?: CompletionContextDetector.findNodeAtOrBefore(
        ctx.astModel,
        ctx.uri,
        ctx.content,
        parserPosition?.line ?: ctx.line,
        parserPosition?.character ?: ctx.character,
    )
    val completionContext = CompletionContextDetector.detectCompletionContext(
        nodeAtCursor,
        ctx.astModel,
        ctx.semantics,
        ctx.moduleNode,
    )?.takeUnless {
        // A command or Jenkins block followed by the marker can parse as a property without a dot.
        it is CompletionProvider.ContextType.MemberAccess && it.receiver !is Receiver.ImplicitThis &&
            !followsMemberAccessDot(ctx.content, ctx.line, ctx.character)
    }
    val jenkinsMetadata = jenkinsCapabilities?.takeIf { isJenkinsFile }?.getAllMetadata(ctx.uri)

    return CompletionStrategyContext(
        baseContext = ctx,
        symbolContext = symbolContext,
        nodeAtCursor = nodeAtCursor,
        contextType = completionContext,
        mode = mode,
        isJenkinsFile = isJenkinsFile,
        jenkinsMetadata = jenkinsMetadata,
        jenkinsBlockContext = jenkinsBlockContext,
    )
}

/** Recognize only a bare identifier in a real GString, not comments, literals or member access. */
private fun isBareGStringInterpolation(content: String, position: Position, tokenIndex: GroovyTokenIndex?): Boolean {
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

@Suppress("UnusedParameter", "FunctionParameterNaming") // TODO: Use _metadata for Jenkins-specific completions
private suspend fun CompletionsBuilder.handleContextualCompletions(
    completionContext: CompletionProvider.ContextType?,
    ctx: CompletionContext,
    _metadata: MergedJenkinsMetadata?,
): Boolean = when (completionContext) {
    // MemberAccess is handled via strategy aggregation in buildCompletionsList
    is CompletionProvider.ContextType.MemberAccess -> false
    is CompletionProvider.ContextType.TypeParameter -> {
        logger.debug { "Adding type parameter classes for prefix '${completionContext.prefix}'" }
        addTypeParameterClasses(completionContext.prefix, ctx.compilationService)
        // Also add auto-import completions for unimported types
        addAutoImportCompletions(completionContext.prefix, ctx.uri, ctx.content, ctx.compilationService)
        false
    }

    null -> false
}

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

private suspend fun CompletionsBuilder.addImportCompletions(
    ctx: CompletionProvider.ImportCompletionContext,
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
