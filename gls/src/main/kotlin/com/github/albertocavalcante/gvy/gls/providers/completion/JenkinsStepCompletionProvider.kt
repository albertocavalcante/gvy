// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.gvy.gls.dsl.completion.TemplateCompletionItem
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedGlobalVariable
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedJenkinsMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedParameter
import com.github.albertocavalcante.gvy.jenkins.metadata.MergedStepMetadata
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.InsertTextFormat
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind
import org.eclipse.lsp4j.jsonrpc.messages.Either

/**
 * Provides Jenkins step completions backed by merged metadata (bundled + enrichment).
 */
object JenkinsStepCompletionProvider {
    /**
     * Get metadata for a specific Jenkins step by name.
     * Used by hover provider to show step documentation.
     */
    fun getStepMetadata(stepName: String, metadata: MergedJenkinsMetadata): MergedStepMetadata? =
        metadata.getStep(stepName)

    /**
     * Get metadata for a specific Jenkins global variable by name.
     * Used by hover provider to show global variable documentation.
     */
    fun getGlobalVariableMetadata(variableName: String, metadata: MergedJenkinsMetadata): MergedGlobalVariable? =
        metadata.getGlobalVariable(variableName)

    fun getStepCompletions(metadata: MergedJenkinsMetadata): List<CompletionItem> = metadata.steps.values.map { step ->
        // Prefer enriched description, fall back to extracted documentation
        val documentationText = step.documentation ?: "Jenkins pipeline step"
        CompletionItem().apply {
            label = step.name
            kind = CompletionItemKind.Function
            detail = step.plugin?.let { "Jenkins step ($it)" } ?: "Jenkins step"
            documentation = Either.forRight(
                MarkupContent(MarkupKind.MARKDOWN, documentationText),
            )
        }
    }

    /** Credential binding names (`usernamePassword`, `string`, ...) offered inside `withCredentials([|])`. */
    fun getCredentialBindingCompletions(metadata: MergedJenkinsMetadata): List<CompletionItem> =
        metadata.nestedDescribables.values.map { binding ->
            CompletionItem().apply {
                label = binding.name
                kind = CompletionItemKind.Function
                detail = binding.plugin?.let { "Jenkins credential binding ($it)" } ?: "Jenkins credential binding"
                documentation = binding.documentation?.let {
                    Either.forRight(MarkupContent(MarkupKind.MARKDOWN, it))
                }
            }
        }

    fun getGlobalVariableCompletions(metadata: MergedJenkinsMetadata): List<CompletionItem> =
        metadata.globalVariables.values.map { globalVar ->
            // Prefer enriched description, fall back to extracted documentation
            val documentationText = globalVar.documentation ?: "Jenkins global variable"
            CompletionItem().apply {
                label = globalVar.name
                kind = CompletionItemKind.Variable
                detail = "Jenkins global (${globalVar.type.substringAfterLast('.')})"
                documentation = Either.forRight(
                    MarkupContent(MarkupKind.MARKDOWN, documentationText),
                )
            }
        }

    fun getDeclarativeOptionCompletions(metadata: MergedJenkinsMetadata): List<CompletionItem> =
        metadata.declarativeOptions.values.map { option ->
            val documentationText = option.documentation ?: "Jenkins declarative option"
            CompletionItem().apply {
                label = option.name
                kind = CompletionItemKind.Function
                detail = "Jenkins option (${option.plugin})"
                documentation = Either.forRight(
                    MarkupContent(MarkupKind.MARKDOWN, documentationText),
                )
            }
        }

    /**
     * Map-key completions for the call [stepName].
     *
     * @param directive the declarative directive enclosing the call (`parameters`, `triggers`, `tools`).
     *   Its entries win over a step of the same name: `string(...)` inside `parameters {}` is the string
     *   parameter, while elsewhere it is the credentials-binding step.
     */
    fun getParameterCompletions(
        stepName: String,
        existingKeys: Set<String>,
        metadata: MergedJenkinsMetadata,
        useCommandExpression: Boolean = false,
        directive: String? = null,
    ): List<CompletionItem> {
        val params = directive?.let { metadata.directiveEntries[it]?.get(stepName)?.parameters }
            ?: metadata.getStep(stepName)?.namedParams
            ?: metadata.getDeclarativeOption(stepName)?.parameters
            ?: return emptyList()
        return parameterCompletions(params, existingKeys, useCommandExpression)
    }

    internal fun getNestedBindingParameterCompletions(
        stepName: String,
        existingKeys: Set<String>,
        metadata: MergedJenkinsMetadata,
        useCommandExpression: Boolean,
    ): List<CompletionItem> {
        val params = metadata.nestedDescribables[stepName]?.namedParams ?: return emptyList()
        return parameterCompletions(params, existingKeys, useCommandExpression)
    }

    private fun parameterCompletions(
        params: Map<String, MergedParameter>,
        existingKeys: Set<String>,
        useCommandExpression: Boolean,
    ): List<CompletionItem> = params
        .filterKeys { key -> key !in existingKeys }
        .map { (key, param) ->
            val template = SnippetBuilder.buildParameterTemplate(key, param, if (useCommandExpression) ", " else "")
            TemplateCompletionItem(template).apply {
                label = "$key:"
                kind = CompletionItemKind.Property
                detail = param.type
                // Use SnippetBuilder for type-aware insertion
                insertText = template.snippet
                insertTextFormat = InsertTextFormat.Snippet
                // Unknown requiredness stays distinct from explicitly optional parameters.
                sortText = when (param.required) {
                    true -> "0_$key"
                    false -> "1_$key"
                    null -> "2_$key"
                }
                // Use enriched description if available
                documentation = param.description?.let {
                    Either.forRight(MarkupContent(MarkupKind.MARKDOWN, it))
                }
            }
        }
}
