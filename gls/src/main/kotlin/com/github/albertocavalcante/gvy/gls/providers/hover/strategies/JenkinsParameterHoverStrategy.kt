// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.strategies

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.ScriptCallDispatch
import com.github.albertocavalcante.groovyparser.ast.classifyScriptCall
import com.github.albertocavalcante.gvy.gls.config.ModeResolver
import com.github.albertocavalcante.gvy.gls.project.JenkinsCapabilities
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverContext
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverStrategy
import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.CodeFence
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
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedGlobalVariable
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedParameter
import com.github.albertocavalcante.gvy.semantics.native.JenkinsWorkspaceEnvDeclaration
import com.github.albertocavalcante.gvy.semantics.native.JenkinsWorkspaceParamDeclaration
import com.github.albertocavalcante.gvy.semantics.native.JenkinsWorkspaceSymbolHit
import com.github.albertocavalcante.gvy.semantics.native.isJenkinsEnvOrParamAccessNode
import com.github.albertocavalcante.gvy.semantics.native.resolveJenkinsWorkspaceEnvOrParam
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.DynamicVariable
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.MapEntryExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range

/**
 * Hover for the parts of a Jenkinsfile that are not step calls themselves:
 * - a named argument of a step, declarative option or directive entry (`sh(returnStdout: true)`,
 *   `parameters { string(trim: true) }`) shows that parameter's type, default and description;
 * - a Jenkins global variable (`env`, `currentBuild`, `params`) shows its documentation.
 *
 * Only active in Jenkins mode. A local variable that shadows a global keeps the ordinary hover.
 */
class JenkinsParameterHoverStrategy(
    private val jenkinsCapabilities: JenkinsCapabilities?,
    private val modeResolver: ModeResolver,
) : HoverStrategy {

    override fun canHandle(node: ASTNode): Boolean = jenkinsCapabilities != null &&
        (node is ConstantExpression || node is VariableExpression || isJenkinsEnvOrParamAccessNode(node))

    override fun generateHover(node: ASTNode, context: HoverContext): HoverModel? {
        if (!modeResolver.isJenkinsModeEnabled(context.documentUri)) return null
        resolveJenkinsWorkspaceEnvOrParam(node, context.moduleNode, context.sourceText)?.let { hit ->
            return buildWorkspaceSymbolModel(hit, rangeOf(hit.keyNode))
        }
        val metadata = jenkinsCapabilities?.getAllMetadata(context.documentUri) ?: return null
        return when (node) {
            is ConstantExpression -> context.astModel?.let { astModel ->
                parameterHover(node, astModel, metadata, context)
            }
            is VariableExpression -> globalVariableHover(node, metadata)
            else -> null
        }
    }

    private data class OwnedArgumentCall(
        val call: MethodCallExpression,
        val callName: String,
        val dispatch: ScriptCallDispatch,
    )

    private fun parameterHover(
        key: ConstantExpression,
        astModel: GroovyAstModel,
        metadata: MergedJenkinsMetadata,
        context: HoverContext,
    ): HoverModel? {
        val name = key.value as? String ?: return null
        val owned = callOwningArgumentKey(key, astModel, context.documentUri) ?: return null
        val parameter = parametersForCall(owned, astModel, metadata, context.documentUri, context.reliableSource)
            ?.get(name)
            ?: return null

        return buildParameterModel(owned.callName, parameter, rangeOf(key))
    }

    private fun parametersForCall(
        owned: OwnedArgumentCall,
        astModel: GroovyAstModel,
        metadata: MergedJenkinsMetadata,
        uri: java.net.URI,
        reliableSource: Boolean,
    ): Map<String, MergedParameter>? {
        val site = astModel.credentialBindingSite(owned.call, uri, metadata, jenkinsCapabilities, reliableSource)
        return when (site) {
            CredentialBindingSite.BINDING -> metadata.nestedDescribables[owned.callName]?.namedParams
            CredentialBindingSite.UNKNOWN -> null
            CredentialBindingSite.NOT_BINDING -> parametersOf(
                owned.callName,
                enclosingCallName(owned.call, astModel),
                owned.dispatch,
                metadata,
            )
        }
    }

    /**
     * The Jenkins-owned call whose named arguments [key] belongs to, or null. The key's map must be the
     * call's own argument list (`sh(returnStdout: true)`) or a map passed directly as an argument (`sh([...])`),
     * and the call must be an unshadowed script `this` call or explicit `steps` call, so a key of a nested map
     * value (`step(opt: [file: 'x'])`), a map literal elsewhere, or a qualified/shadowed call
     * (`myClient.sh(returnStdout: true)`) does not pick up Jenkins parameters. The AST model may link a key
     * straight to its map or through its `MapEntryExpression`.
     */
    private fun callOwningArgumentKey(
        key: ConstantExpression,
        astModel: GroovyAstModel,
        uri: java.net.URI,
    ): OwnedArgumentCall? {
        val map = when (val parent = astModel.getParent(key)) {
            is MapEntryExpression -> parent.takeIf { it.keyExpression === key }?.let { astModel.getParent(it) }
            is MapExpression -> parent.takeIf { map -> map.mapEntryExpressions.any { it.keyExpression === key } }
            else -> null
        } as? MapExpression ?: return null
        val call = when (val owner = astModel.getParent(map)) {
            is MethodCallExpression -> owner
            is TupleExpression -> astModel.getParent(owner) as? MethodCallExpression
            else -> null
        } ?: return null
        // `[returnStdout: true].each {}`: the map is the call's receiver, not its arguments.
        val args = call.arguments
        val isArgument = args === map || (args is TupleExpression && args.expressions.any { it === map })
        val callName = call.takeIf { isArgument }?.methodAsString ?: return null
        val dispatch = classifyScriptCall(call, astModel, uri, STEP_RECEIVERS)
        return OwnedArgumentCall(call, callName, dispatch).takeIf { dispatch != ScriptCallDispatch.OTHER }
    }

    /**
     * Parameters of [callName]: for an explicit `steps` receiver only executable step parameters apply;
     * for script `this` calls a directive entry wins inside its directive (`string` in `parameters {}` is
     * the string parameter), then a step, then a declarative option.
     */
    private fun parametersOf(
        callName: String,
        directive: String?,
        dispatch: ScriptCallDispatch,
        metadata: MergedJenkinsMetadata,
    ): Map<String, MergedParameter>? {
        if (dispatch == ScriptCallDispatch.DYNAMIC_RECEIVER) {
            return metadata.getStep(callName)?.namedParams
        }
        return directive?.let { metadata.directiveEntries[it]?.get(callName)?.parameters }
            ?: metadata.getStep(callName)?.namedParams
            ?: metadata.getDeclarativeOption(callName)?.parameters
    }

    /** Name of the call whose closure contains [call] (`parameters` for `parameters { string(...) }`). */
    private fun enclosingCallName(call: MethodCallExpression, astModel: GroovyAstModel): String? =
        generateSequence(astModel.getParent(call)) { astModel.getParent(it) }
            .dropWhile { it !is ClosureExpression }
            .firstOrNull { it is MethodCallExpression }
            ?.let { (it as MethodCallExpression).methodAsString }

    private fun globalVariableHover(node: VariableExpression, metadata: MergedJenkinsMetadata): HoverModel? {
        // A declared local or parameter shadows the global; only unresolved names are Jenkins globals.
        // Mid-typing, compilation can stop before scope analysis and leave accessedVariable unset; do not guess then.
        if (node.accessedVariable !is DynamicVariable) return null
        val global = metadata.getGlobalVariable(node.name) ?: return null
        return buildGlobalVariableModel(global, rangeOf(node))
    }

    /** Range of [node], or null for synthetic nodes (Groovy reports -1). Groovy's end column is exclusive. */
    private fun rangeOf(node: ASTNode): Range? {
        val positions = listOf(node.lineNumber, node.columnNumber, node.lastLineNumber, node.lastColumnNumber)
        if (positions.any { it < 1 }) return null
        return Range(
            Position(node.lineNumber - 1, node.columnNumber - 1),
            Position(node.lastLineNumber - 1, node.lastColumnNumber - 1),
        )
    }

    private companion object {
        val STEP_RECEIVERS = setOf("steps")
    }
}

private fun buildParameterModel(callName: String, parameter: MergedParameter, range: Range?): HoverModel {
    val defaultPart = parameter.defaultValue?.takeIf { it.isNotBlank() }?.let { " = $it" }.orEmpty()
    val tags = listOfNotNull(
        ProvenanceTag("Parameter"),
        ProvenanceTag("Required", BadgeTone.WARNING).takeIf { parameter.required == true },
    )
    return HoverModel(
        kind = HoverSymbolKind.JENKINS_PARAMETER,
        provenance = ProvenanceHeader(container = callName, tags = tags),
        signature = SignatureBlock(code = "${parameter.name}: ${parameter.type}$defaultPart"),
        semanticNotes = parameter.validValues
            ?.takeIf { it.isNotEmpty() }
            ?.let { values ->
                listOf(SemanticNote("Valid values", values.joinToString(", ") { CodeFence.inlineCode(it) }))
            }
            .orEmpty(),
        documentation = parameter.description
            ?.let(HtmlToMarkdownNormalizer::normalize)
            ?.takeIf { it.isNotBlank() }
            ?.let { StructuredDocumentation(summary = it) },
        range = range,
    )
}

private fun buildGlobalVariableModel(global: MergedGlobalVariable, range: Range?): HoverModel = HoverModel(
    kind = HoverSymbolKind.JENKINS_GLOBAL_VARIABLE,
    provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("Jenkins Global"))),
    signature = SignatureBlock(code = "${global.type} ${global.name}"),
    semanticNotes = if (global.properties.isNotEmpty()) {
        listOf(
            SemanticNote(
                "Properties",
                global.properties.keys.sorted().joinToString(", ") { CodeFence.inlineCode(it) },
            ),
        )
    } else {
        emptyList()
    },
    documentation = (global.enrichedDescription ?: global.extractedDocumentation)
        ?.let(HtmlToMarkdownNormalizer::normalize)
        ?.takeIf { it.isNotBlank() }
        ?.let { StructuredDocumentation(summary = it) },
    footer = global.documentationUrl?.takeIf { it.isNotBlank() }?.let { FooterMetadata(externalDocsUrl = it) },
    range = range,
)

private fun buildWorkspaceSymbolModel(hit: JenkinsWorkspaceSymbolHit, range: Range?): HoverModel = when (hit) {
    is JenkinsWorkspaceSymbolHit.Env -> buildWorkspaceEnvModel(hit.declaration, range)
    is JenkinsWorkspaceSymbolHit.Param -> buildWorkspaceParamModel(hit.declaration, range)
}

private fun buildWorkspaceEnvModel(decl: JenkinsWorkspaceEnvDeclaration, range: Range?): HoverModel {
    val notes = buildList {
        add(SemanticNote("Scope", CodeFence.inlineCode(decl.scope)))
        if (decl.isCredentials) {
            add(SemanticNote("Binding", "Jenkins credentials binding (value masked at runtime)"))
        }
    }
    return HoverModel(
        kind = HoverSymbolKind.JENKINS_GLOBAL_VARIABLE,
        provenance = ProvenanceHeader(
            container = "env",
            tags = listOf(ProvenanceTag("Jenkins Environment")),
        ),
        signature = SignatureBlock(code = "String ${decl.name} = ${decl.displayValue}"),
        semanticNotes = notes,
        range = range,
    )
}

private fun buildWorkspaceParamModel(decl: JenkinsWorkspaceParamDeclaration, range: Range?): HoverModel {
    val defaultPart = decl.defaultValue?.let { " = $it" }.orEmpty()
    val notes = buildList {
        add(SemanticNote("Kind", CodeFence.inlineCode(decl.paramKind)))
        if (decl.choices.isNotEmpty()) {
            add(SemanticNote("Choices", decl.choices.joinToString(", ") { CodeFence.inlineCode(it) }))
        }
        if (decl.isSecret) {
            val label = if (decl.paramKind == "credentials") {
                "Masked credentials parameter"
            } else {
                "Masked password parameter"
            }
            add(SemanticNote("Security", label))
        }
    }
    return HoverModel(
        kind = HoverSymbolKind.JENKINS_PARAMETER,
        provenance = ProvenanceHeader(
            container = "params",
            tags = listOf(ProvenanceTag("Jenkins Parameter")),
        ),
        signature = SignatureBlock(code = "${decl.displayType} ${decl.name}$defaultPart"),
        semanticNotes = notes,
        documentation = decl.description
            ?.let(HtmlToMarkdownNormalizer::normalize)
            ?.takeIf { it.isNotBlank() }
            ?.let { StructuredDocumentation(summary = it) },
        range = range,
    )
}
