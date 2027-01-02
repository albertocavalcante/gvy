// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.strategies

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.ScriptCallDispatch
import com.github.albertocavalcante.groovyparser.ast.classifyScriptCall
import com.github.albertocavalcante.groovyparser.ast.directStatementCallPath
import com.github.albertocavalcante.gvy.gls.config.ModeResolver
import com.github.albertocavalcante.gvy.gls.project.JenkinsCapabilities
import com.github.albertocavalcante.gvy.gls.providers.completion.JenkinsStepCompletionProvider
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverContext
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.CodeFence
import com.github.albertocavalcante.gvy.gls.providers.hover.model.DeprecationNotice
import com.github.albertocavalcante.gvy.gls.providers.hover.model.DocumentedParam
import com.github.albertocavalcante.gvy.gls.providers.hover.model.FooterMetadata
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HtmlToMarkdownNormalizer
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceHeader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceTag
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SemanticNote
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SignatureBlock
import com.github.albertocavalcante.gvy.gls.providers.hover.model.StructuredDocumentation
import com.github.albertocavalcante.gvy.gls.providers.jenkins.CredentialBindingSite
import com.github.albertocavalcante.gvy.gls.providers.jenkins.credentialBindingSite
import com.github.albertocavalcante.gvy.gls.providers.jenkins.isDeclarativeNodeAgentPath
import com.github.albertocavalcante.gvy.jenkins.GlobalVariable
import com.github.albertocavalcante.gvy.jenkins.GlobalVariableCallSignature
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedDeclarativeOption
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedParameter
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedStepMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.SymbolKind
import com.github.albertocavalcante.gvy.jenkins.metadata.TypedParameter
import com.github.albertocavalcante.gvy.jenkins.metadata.TypedSymbol
import com.github.albertocavalcante.gvy.jenkins.metadata.declarative.DeclarativePipelineSchema
import com.github.albertocavalcante.gvy.semantics.native.extractCallArgumentTypeHints
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.MapEntryExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

private const val MAX_INLINE_SIGNATURE_PARAMS = 4
private const val MAX_OPTIONAL_IN_SIGNATURE = 3
private const val MAX_SIGNATURE_LINE_LENGTH = 56
private const val SIGNATURE_ENTRY_OVERHEAD = 5 // 4-space indent + trailing comma
private const val MAX_DOCUMENTED_PARAMS = 5
private const val MAX_OPTIONAL_DOCUMENTED_PARAMS = 4

/**
 * Hover strategy for Jenkins Pipeline steps and global variables.
 *
 * Provides structured 4-band hover documentation for:
 * - Jenkins steps (echo, sh, readFile) with progressive parameter compression from metadata
 * - Declarative Pipeline sections, directives, options, and `node` agent blocks
 * - vars/ global variables from shared libraries with optional .txt documentation
 *
 * This strategy is only active when Jenkins mode is enabled for the file.
 */
class JenkinsStepHoverStrategy(
    private val jenkinsCapabilities: JenkinsCapabilities?,
    private val modeResolver: ModeResolver,
) : HoverStrategy {

    override fun canHandle(node: ASTNode): Boolean {
        if (node !is MethodCallExpression) return false
        return jenkinsCapabilities != null
    }

    override fun generateHover(node: ASTNode, context: HoverContext): HoverModel? {
        if (node !is MethodCallExpression) return null
        if (!modeResolver.isJenkinsModeEnabled(context.documentUri)) return null
        return generateStepCallHover(node, context)
    }

    private fun generateStepCallHover(node: MethodCallExpression, context: HoverContext): HoverModel? {
        val stepName = node.methodAsString ?: return null
        val dispatch = classifyScriptCall(
            call = node,
            astModel = context.astModel,
            uri = context.documentUri,
            dynamicReceiverNames = STEP_RECEIVERS,
        )
        return when (dispatch) {
            ScriptCallDispatch.OTHER -> null
            ScriptCallDispatch.SCRIPT_THIS -> tryCreateScriptThisHover(stepName, node, context)
            ScriptCallDispatch.DYNAMIC_RECEIVER ->
                tryCreateVarsGlobalVariableHover(stepName, node)
                    ?: tryCreateExecutableHover(stepName, node, context)
        }
    }

    /**
     * Declarative constructs and vars/ globals take precedence over executable steps.
     * Node also names a scripted step, so its Declarative hover requires the direct-call proof.
     */
    private fun tryCreateScriptThisHover(
        stepName: String,
        node: MethodCallExpression,
        context: HoverContext,
    ): HoverModel? = tryCreateNodeAgentHover(stepName, node, context)
        ?: stepName.takeUnless { it == "node" }?.let { tryCreateDeclarativeHover(it, node, context) }
        ?: tryCreateVarsGlobalVariableHover(stepName, node)
        ?: tryCreateExecutableHover(stepName, node, context)

    private fun tryCreateExecutableHover(
        stepName: String,
        node: MethodCallExpression,
        context: HoverContext,
    ): HoverModel? {
        // A structural credential candidate needs an AST; ordinary step hover still works without one.
        val model = context.astModel ?: return tryCreateStepMetadataHover(stepName, node, context)
        val metadata = jenkinsCapabilities?.getAllMetadata(context.documentUri) ?: return null
        return when (
            model.credentialBindingSite(
                node,
                context.documentUri,
                metadata,
                jenkinsCapabilities,
                context.reliableSource,
            )
        ) {
            CredentialBindingSite.UNKNOWN -> null
            CredentialBindingSite.BINDING -> metadata.nestedDescribables[stepName]?.let { binding ->
                tryCreateStepMetadataHover(stepName, node, context, binding)
            }
            CredentialBindingSite.NOT_BINDING -> tryCreateStepMetadataHover(stepName, node, context)
        }
    }

    private fun tryCreateNodeAgentHover(name: String, node: MethodCallExpression, context: HoverContext): HoverModel? {
        val options = DeclarativePipelineSchema.getStatementInstructions("node")
        val path = context.astModel
            ?.takeIf { name == "node" || name in options }
            ?.directStatementCallPath(node, context.moduleNode) ?: return null
        val isAgent = path.isDeclarativeNodeAgentPath()
        val isOption = name in options && path.dropLast(1).isDeclarativeNodeAgentPath()
        val metadata = jenkinsCapabilities
            ?.takeIf { isAgent || isOption }
            ?.getAllMetadata(context.documentUri) ?: return null
        val agent = metadata.catalogue.symbols.singleOrNull { it.kind == SymbolKind.AGENT && it.name == "node" }
        val documentationUrl = metadata.sections["node"]?.documentationUrl
        val range = hoverRangeOf(node.method) ?: hoverRangeOf(node)
        return if (isAgent) {
            buildNodeAgentModel(agent, options, documentationUrl, range)
        } else {
            val parameter = agent?.parameters?.singleOrNull { it.name == name }
            buildNodeAgentOptionModel(name, parameter, documentationUrl, range)
        }
    }

    /**
     * Hover for declarative options (a call directly in `options {}`) and for declarative sections and
     * directives (`pipeline`, `agent`, `stages`, `options`, `when`, ...), from the bundled enrichment.
     */
    private fun tryCreateDeclarativeHover(
        name: String,
        node: MethodCallExpression,
        context: HoverContext,
    ): HoverModel? {
        val metadata = jenkinsCapabilities?.getAllMetadata(context.documentUri) ?: return null
        val astModel = context.astModel ?: return null
        val enclosing = enclosingCallNames(node, astModel)
        // Sections and options only exist in Declarative Pipeline; a scripted `stage('x') {}` (also inside
        // `script {}` or `node {}`) is the step.
        val names = enclosing.map { it.name }
        // A closure passed as a map value (`parallel(a: { ... })`) is a scripted body, like `script {}`.
        val declarative = (name == PIPELINE || PIPELINE in names) &&
            enclosing.none { it.name in SCRIPTED_BODIES || !it.isBlockArgument }
        if (!declarative) return null
        val parent = names.firstOrNull()
        val option = metadata.declarativeOptions[name]?.takeIf { parent == OPTIONS_BLOCK }
        // A section or directive only where its schema allows it: `stage('x') {}` inside `steps {}` is the step.
        val section = metadata.sections[name]?.takeIf { isAllowedIn(it.allowedIn, parent) }
        val directive = metadata.directives[name]?.takeIf { isAllowedIn(it.allowedIn, parent) }
        // Only the name: a section's call spans its whole block (`pipeline` would highlight the file).
        val range = hoverRangeOf(node.method) ?: hoverRangeOf(node)
        return when {
            option != null -> buildDeclarativeOptionModel(name, option, range)
            section != null -> buildDeclarativeBlockModel(
                DeclarativeBlockSpec(
                    kind = HoverSymbolKind.JENKINS_DECLARATIVE_SECTION,
                    tagLabel = "Declarative Section",
                    name = name,
                    description = section.description,
                    allowedIn = section.allowedIn,
                    documentationUrl = section.documentationUrl,
                    range = range,
                ),
            )
            directive != null -> buildDeclarativeBlockModel(
                DeclarativeBlockSpec(
                    kind = HoverSymbolKind.JENKINS_DECLARATIVE_DIRECTIVE,
                    tagLabel = "Declarative Directive",
                    name = name,
                    description = directive.description,
                    allowedIn = directive.allowedIn,
                    documentationUrl = directive.documentationUrl,
                    range = range,
                ),
            )
            else -> null
        }
    }

    /** `root` (only `pipeline`) means top level, outside any block. */
    private fun isAllowedIn(allowedIn: List<String>, parent: String?): Boolean =
        if (parent == null) ROOT in allowedIn else parent in allowedIn

    /**
     * Names of the calls whose closures contain [call], innermost first (`[options, pipeline]` for
     * `pipeline { options { timeout(...) } }`).
     */
    private fun enclosingCallNames(call: MethodCallExpression, astModel: GroovyAstModel): List<EnclosingBlock> {
        val blocks = mutableListOf<EnclosingBlock>()
        var insideClosure = false
        var viaMapValue = false
        var current: ASTNode? = astModel.getParent(call)
        while (current != null) {
            when {
                current is ClosureExpression -> {
                    insideClosure = true
                    viaMapValue = false
                }
                insideClosure && (current is MapEntryExpression || current is MapExpression) -> viaMapValue = true
                insideClosure && current is MethodCallExpression -> {
                    current.methodAsString?.let { blocks += EnclosingBlock(it, isBlockArgument = !viaMapValue) }
                    insideClosure = false
                }
            }
            current = astModel.getParent(current)
        }
        return blocks
    }

    /** A call whose closure contains the hovered call; [isBlockArgument] is false for `call(key: { ... })`. */
    private data class EnclosingBlock(val name: String, val isBlockArgument: Boolean)

    /**
     * Try to create a hover for a vars/ global variable call.
     * Shows real `call(...)` signatures (including overloads) alongside companion .txt documentation.
     */
    private fun tryCreateVarsGlobalVariableHover(varName: String, node: MethodCallExpression): HoverModel? {
        val globalVariables = jenkinsCapabilities?.getGlobalVariables() ?: return null
        val globalVar = globalVariables.find { it.name == varName } ?: return null
        val argTypes = extractCallArgumentTypeHints(node)
        // Only the method name: block calls like `myPipeline { ... }` span the entire block.
        val range = hoverRangeOf(node.method) ?: hoverRangeOf(node)
        return buildVarsGlobalVariableModel(varName, globalVar, argTypes, range)
    }

    /**
     * Try to create a hover for a Jenkins step from bundled metadata.
     */
    private fun tryCreateStepMetadataHover(
        stepName: String,
        node: MethodCallExpression,
        context: HoverContext,
        binding: MergedStepMetadata? = null,
    ): HoverModel? {
        val metadata = jenkinsCapabilities?.getAllMetadata(context.documentUri) ?: return null
        val stepMetadata = binding ?: JenkinsStepCompletionProvider.getStepMetadata(stepName, metadata) ?: return null
        // Only the step name: block calls like `node { ... }` span the entire block.
        val hoverRange = hoverRangeOf(node.method) ?: hoverRangeOf(node)
        return buildStepModel(stepName, stepMetadata, hoverRange)
    }

    /**
     * Hover range of the call, or null for synthetic nodes without a source position (Groovy reports -1), so
     * that no negative LSP coordinate is ever emitted. Groovy's `lastColumnNumber` is 1-based and EXCLUSIVE; the
     * 0-based exclusive LSP end is `lastColumnNumber - 1`.
     */
    private fun hoverRangeOf(node: ASTNode): Range? {
        val positions = listOf(node.lineNumber, node.columnNumber, node.lastLineNumber, node.lastColumnNumber)
        if (positions.any { it < 1 }) return null
        return Range(
            Position(node.lineNumber - 1, node.columnNumber - 1),
            Position(node.lastLineNumber - 1, node.lastColumnNumber - 1),
        )
    }

    private companion object {
        const val OPTIONS_BLOCK = "options"
        const val PIPELINE = "pipeline"
        const val ROOT = "root"
        val SCRIPTED_BODIES = setOf("script", "node")
        val STEP_RECEIVERS = setOf("steps")
    }
}

private data class DeclarativeBlockSpec(
    val kind: HoverSymbolKind,
    val tagLabel: String,
    val name: String,
    val description: String,
    val allowedIn: List<String>,
    val documentationUrl: String?,
    val range: Range?,
)

private fun buildStepModel(stepName: String, stepMetadata: MergedStepMetadata, range: Range?): HoverModel {
    val deprecation = stepMetadata.deprecation?.let { dep ->
        val message = buildString {
            append(HtmlToMarkdownNormalizer.normalize(dep.message))
            dep.replacement?.trim()?.takeIf { it.isNotEmpty() }?.let { replacement ->
                if (isNotEmpty()) append(' ')
                append("Use ${CodeFence.inlineCode(replacement)} instead.")
            }
        }
        DeprecationNotice(message = message, since = dep.since.trim().takeIf { it.isNotEmpty() })
    }
    val footer = if (stepMetadata.plugin != null || stepMetadata.documentationUrl != null) {
        FooterMetadata(
            artifact = stepMetadata.plugin,
            externalDocsUrl = stepMetadata.documentationUrl,
        )
    } else {
        null
    }
    return HoverModel(
        kind = HoverSymbolKind.JENKINS_STEP,
        provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("Jenkins Step"))),
        signature = buildStepSignature(stepName, stepMetadata.namedParams, stepMetadata.positionalParams),
        deprecation = deprecation,
        documentation = buildStepDocumentation(stepMetadata.documentation, stepMetadata.namedParams),
        footer = footer,
        range = range,
    )
}

private fun buildDeclarativeOptionModel(name: String, option: MergedDeclarativeOption, range: Range?): HoverModel =
    HoverModel(
        kind = HoverSymbolKind.JENKINS_DECLARATIVE_OPTION,
        provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("Declarative Option"))),
        signature = buildStepSignature(name, option.parameters, emptyList()),
        documentation = buildStepDocumentation(option.documentation, option.parameters),
        footer = option.plugin.takeIf { it.isNotBlank() }?.let { FooterMetadata(artifact = it) },
        range = range,
    )

private fun buildDeclarativeBlockModel(spec: DeclarativeBlockSpec): HoverModel = HoverModel(
    kind = spec.kind,
    provenance = ProvenanceHeader(tags = listOf(ProvenanceTag(spec.tagLabel))),
    signature = SignatureBlock(code = "${spec.name} { ... }"),
    semanticNotes = if (spec.allowedIn.isNotEmpty()) {
        listOf(SemanticNote("Allowed in", spec.allowedIn.joinToString(", ") { CodeFence.inlineCode(it) }))
    } else {
        emptyList()
    },
    documentation = HtmlToMarkdownNormalizer.normalize(spec.description)
        .takeIf { it.isNotBlank() }
        ?.let { StructuredDocumentation(summary = it) },
    footer = spec.documentationUrl?.takeIf { it.isNotBlank() }?.let { FooterMetadata(externalDocsUrl = it) },
    range = spec.range,
)

private fun buildNodeAgentModel(
    agent: TypedSymbol?,
    options: Set<String>,
    documentationUrl: String?,
    range: Range?,
): HoverModel {
    val parameters = agent?.parameters.orEmpty().associateBy { it.name }
    val documentedOptions = options.map { optionName ->
        val parameter = parameters[optionName]
        DocumentedParam(
            name = optionName,
            type = parameter?.type,
            defaultValue = parameter?.defaultValue,
            description = parameter?.documentation?.let(HtmlToMarkdownNormalizer::normalize).orEmpty(),
        )
    }
    return HoverModel(
        kind = HoverSymbolKind.JENKINS_DECLARATIVE_AGENT,
        provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("Declarative Agent"))),
        signature = SignatureBlock(code = "node { ... }", parametersElidedInSignature = true),
        documentation = StructuredDocumentation(
            summary = agent?.documentation?.let(HtmlToMarkdownNormalizer::normalize).orEmpty(),
            params = documentedOptions,
        ),
        footer = documentationUrl?.takeIf { it.isNotBlank() }?.let { FooterMetadata(externalDocsUrl = it) },
        range = range,
    )
}

private fun buildNodeAgentOptionModel(
    name: String,
    parameter: TypedParameter?,
    documentationUrl: String?,
    range: Range?,
): HoverModel {
    val typeSuffix = parameter?.type?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
    val defaultSuffix = parameter?.defaultValue?.takeIf { it.isNotBlank() }?.let { " = $it" }.orEmpty()
    return HoverModel(
        kind = HoverSymbolKind.JENKINS_DECLARATIVE_AGENT_OPTION,
        provenance = ProvenanceHeader(
            container = "agent node",
            tags = listOf(ProvenanceTag("Declarative Agent Option")),
        ),
        signature = SignatureBlock(code = "$name$typeSuffix$defaultSuffix"),
        documentation = parameter?.documentation
            ?.let(HtmlToMarkdownNormalizer::normalize)
            ?.takeIf { it.isNotBlank() }
            ?.let { StructuredDocumentation(summary = it) },
        footer = documentationUrl?.takeIf { it.isNotBlank() }?.let { FooterMetadata(externalDocsUrl = it) },
        range = range,
    )
}

private fun buildStepSignature(
    stepName: String,
    namedParams: Map<String, MergedParameter>,
    positionalParams: List<String>,
): SignatureBlock {
    if (namedParams.isEmpty()) {
        val code = formatPositionalSignature(stepName, positionalParams)
        return SignatureBlock(code = code, parametersElidedInSignature = false)
    }

    val requiredParams = namedParams.values.filter { it.required == true }
    // Keep unknown requiredness (`null`, e.g. GDSL positional params) distinct from explicit optional (`false`).
    val unspecifiedParams = namedParams.values.filter { it.required == null }
    val optionalParams = namedParams.values.filter { it.required == false }
    val shouldElide = namedParams.size > MAX_INLINE_SIGNATURE_PARAMS &&
        optionalParams.size > MAX_OPTIONAL_IN_SIGNATURE
    val shownParams = if (shouldElide) {
        requiredParams + unspecifiedParams + optionalParams.take(MAX_OPTIONAL_IN_SIGNATURE)
    } else {
        requiredParams + unspecifiedParams + optionalParams
    }
    val omittedOptionalCount = if (shouldElide) optionalParams.size - MAX_OPTIONAL_IN_SIGNATURE else 0
    val formattedPairs = shownParams.map(::formatSignatureNamedParam)
    val formatted = formattedPairs.map { it.first }
    val anyEntryTruncated = formattedPairs.any { it.second }

    val singleLine = "$stepName(${formatted.joinToString(", ")})"
    if (omittedOptionalCount == 0 && singleLine.length <= MAX_SIGNATURE_LINE_LENGTH) {
        return SignatureBlock(code = singleLine, parametersElidedInSignature = anyEntryTruncated)
    }

    val lines = buildList {
        formatted.forEachIndexed { index, entry ->
            val trailingComma = if (index < formatted.lastIndex || omittedOptionalCount > 0) "," else ""
            add("    $entry$trailingComma")
        }
        if (omittedOptionalCount > 0) {
            val noun = if (omittedOptionalCount == 1) "parameter" else "parameters"
            add("    // +$omittedOptionalCount optional $noun")
        }
    }
    return SignatureBlock(
        code = "$stepName(\n${lines.joinToString("\n")}\n)",
        parametersElidedInSignature = omittedOptionalCount > 0 || anyEntryTruncated,
    )
}

private fun formatPositionalSignature(stepName: String, positionalParams: List<String>): String {
    if (positionalParams.isEmpty()) return "$stepName()"
    val singleLine = "$stepName(${positionalParams.joinToString(", ")})"
    if (singleLine.length <= MAX_SIGNATURE_LINE_LENGTH) return singleLine
    val bounded = positionalParams.map { truncateSignatureEntry(it).first }
    return "$stepName(\n${bounded.joinToString(",\n") { "    $it" }}\n)"
}

private fun formatSignatureNamedParam(param: MergedParameter): Pair<String, Boolean> {
    val prefix = "${param.name}: ${param.type}"
    val defaultValue = param.defaultValue?.takeIf { it.isNotBlank() }
    val full = if (defaultValue != null) "$prefix = $defaultValue" else prefix
    return truncateSignatureEntry(full)
}

private fun truncateSignatureEntry(entry: String): Pair<String, Boolean> {
    // Reserve 4-space indentation + trailing comma so every wrapped line stays within MAX_SIGNATURE_LINE_LENGTH.
    val maxEntryLength = MAX_SIGNATURE_LINE_LENGTH - SIGNATURE_ENTRY_OVERHEAD
    if (entry.length <= maxEntryLength) return entry to false
    return "${entry.take((maxEntryLength - 1).coerceAtLeast(1)).trimEnd()}…" to true
}

private fun buildStepDocumentation(
    documentation: String?,
    namedParams: Map<String, MergedParameter>,
): StructuredDocumentation? {
    val requiredParams = namedParams.values.filter { it.required == true }
    val optionalParams = namedParams.values.filter { it.required != true }
    val displayedParams = if (namedParams.size <= MAX_DOCUMENTED_PARAMS) {
        requiredParams + optionalParams
    } else {
        val chosenRequired = requiredParams.take(MAX_DOCUMENTED_PARAMS)
        val optionalBudget = (MAX_DOCUMENTED_PARAMS - chosenRequired.size)
            .coerceAtMost(MAX_OPTIONAL_DOCUMENTED_PARAMS)
        chosenRequired + optionalParams.take(optionalBudget)
    }
    val omittedCount = (namedParams.size - displayedParams.size).coerceAtLeast(0)

    val summary = documentation?.let(HtmlToMarkdownNormalizer::normalize).orEmpty()
    if (summary.isEmpty() && displayedParams.isEmpty() && omittedCount == 0) {
        return null
    }
    return StructuredDocumentation(
        summary = summary,
        params = displayedParams.map { param ->
            DocumentedParam(
                name = param.name,
                type = param.type,
                defaultValue = param.defaultValue,
                required = param.required == true,
                validValues = param.validValues.orEmpty(),
                description = param.description?.let(HtmlToMarkdownNormalizer::normalize).orEmpty(),
            )
        },
        omittedParamCount = omittedCount,
    )
}

private const val VARS_ARG_EXACT_SCORE = 4
private const val VARS_ARG_COMPATIBLE_SCORE = 3
private const val VARS_ARG_DYNAMIC_SCORE = 1
private const val VARS_ARG_MISMATCH_SCORE = -4

private fun buildVarsGlobalVariableModel(
    varName: String,
    globalVar: GlobalVariable,
    argTypes: List<String?>,
    range: Range?,
): HoverModel {
    val signatures = globalVar.callSignatures
    val primary = selectPrimaryVarsSignature(signatures, argTypes)
    val others = signatures.filterNot { it === primary }

    val signatureCode = primary?.let { formatVarsCallSignature(varName, it, wrap = true) } ?: "$varName(...)"
    val tags = buildList {
        add(ProvenanceTag("Jenkins Shared Library"))
        if (others.isNotEmpty()) {
            val noun = if (others.size == 1) "overload" else "overloads"
            add(ProvenanceTag("+${others.size} $noun", BadgeTone.MUTED))
        }
    }
    val notes = if (others.isNotEmpty()) {
        val formattedOthers = others.joinToString(", ") {
            CodeFence.inlineCode(formatVarsCallSignature(varName, it, wrap = false))
        }
        listOf(SemanticNote("Overloads", formattedOthers))
    } else {
        emptyList()
    }
    return HoverModel(
        kind = HoverSymbolKind.JENKINS_SHARED_LIBRARY,
        provenance = ProvenanceHeader(tags = tags),
        signature = SignatureBlock(code = signatureCode),
        semanticNotes = notes,
        documentation = HtmlToMarkdownNormalizer.normalize(globalVar.documentation)
            .takeIf { it.isNotEmpty() }
            ?.let { StructuredDocumentation(summary = it) },
        footer = FooterMetadata(artifact = "vars/${globalVar.path.fileName}"),
        range = range,
    )
}

private fun selectPrimaryVarsSignature(
    signatures: List<GlobalVariableCallSignature>,
    argTypes: List<String?>,
): GlobalVariableCallSignature? {
    val arityMatches = signatures.filter { sig ->
        val required = sig.parameters.count { it.defaultValue == null }
        argTypes.size in required..sig.parameters.size
    }
    if (arityMatches.isEmpty()) return signatures.firstOrNull()
    return arityMatches.withIndex()
        .maxWithOrNull(
            compareBy(
                { (_, sig) -> scoreVarsOverload(sig, argTypes) },
                { (_, sig) -> if (sig.parameters.size == argTypes.size) 1 else 0 },
                { (idx, _) -> -idx },
            ),
        )
        ?.value
}

private fun scoreVarsOverload(sig: GlobalVariableCallSignature, argTypes: List<String?>): Int {
    var score = 0
    for (i in argTypes.indices) {
        val paramBase = sig.parameters[i].type.substringBefore('<').trim()
        score += scoreVarsArgMatch(paramBase, argTypes[i])
    }
    return score
}

private fun scoreVarsArgMatch(paramBase: String, argHint: String?): Int {
    if (argHint == null || paramBase == "def" || paramBase == "Object") return VARS_ARG_DYNAMIC_SCORE
    val pNorm = normalizeVarsType(paramBase)
    val aNorm = normalizeVarsType(argHint)
    return when {
        pNorm == aNorm -> VARS_ARG_EXACT_SCORE
        isCompatibleVarsType(pNorm, aNorm) -> VARS_ARG_COMPATIBLE_SCORE
        else -> VARS_ARG_MISMATCH_SCORE
    }
}

private fun normalizeVarsType(raw: String): String = when (raw) {
    "Integer", "int" -> "int"
    "Long", "long" -> "long"
    "Boolean", "boolean" -> "boolean"
    "Double", "double" -> "double"
    "Float", "float" -> "float"
    "LinkedHashMap", "HashMap", "TreeMap", "ConcurrentHashMap" -> "Map"
    "ArrayList", "LinkedList" -> "List"
    "GString" -> "String"
    else -> raw
}

private val NUMERIC_VARS_TYPES = setOf("int", "long", "double", "float", "BigDecimal", "BigInteger")
private val DOUBLE_COMPAT_VARS_TYPES = setOf("int", "long", "float", "BigDecimal")

private fun isCompatibleVarsType(paramType: String, argType: String): Boolean = when (paramType) {
    "CharSequence" -> argType == "String"
    "Collection", "Iterable" -> argType == "List" || argType == "Set"
    "Number" -> argType in NUMERIC_VARS_TYPES
    "long" -> argType == "int"
    "double" -> argType in DOUBLE_COMPAT_VARS_TYPES
    else -> false
}

private fun formatVarsCallSignature(varName: String, sig: GlobalVariableCallSignature, wrap: Boolean): String {
    val formattedParams = sig.parameters.map { param ->
        val base = "${param.type} ${param.name}"
        if (param.defaultValue != null) "$base = ${param.defaultValue}" else base
    }
    val prefix = "${sig.returnType} $varName"
    val singleLine = "$prefix(${formattedParams.joinToString(", ")})"
    if (!wrap || singleLine.length <= MAX_SIGNATURE_LINE_LENGTH || formattedParams.size <= 1) {
        return singleLine
    }
    return "$prefix(\n${formattedParams.joinToString(",\n") { "    $it" }}\n)"
}
