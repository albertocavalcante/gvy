// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.groovyparser.api.internal.ast.superClassChain
import com.github.albertocavalcante.groovyparser.ast.symbols.Symbol
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.InlayHintsConfiguration
import com.github.albertocavalcante.gvy.gls.providers.completion.CompletionProvider
import com.github.albertocavalcante.gvy.gls.providers.completion.memberAccess
import com.github.albertocavalcante.gvy.gls.providers.definition.resolution.MethodResolutionStrategy
import com.github.albertocavalcante.gvy.gls.providers.definition.resolution.ResolutionContext
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallMetadataResolver
import com.github.albertocavalcante.gvy.gls.providers.inlayhints.HintContext
import com.github.albertocavalcante.gvy.gls.providers.inlayhints.InlayHintsCandidates
import com.github.albertocavalcante.gvy.gls.providers.inlayhints.javaLangTypeAliases
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.semantics.QualifiedClassName
import com.github.albertocavalcante.gvy.semantics.Receiver
import com.github.albertocavalcante.gvy.semantics.db.SourceMethods
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.MethodCallExpression
import java.net.URI

/** Query the four providers before fallback. A missing receiver is an answer in its own right. */
internal class CallParity(private val service: GroovyCompilationService, uri: URI) {
    private val model = checkNotNull(service.getAstModel(uri))
    private val module = service.getAst(uri) as ModuleNode
    private val table = checkNotNull(service.getSymbolTable(uri))
    private val index = checkNotNull(service.getWorkspaceSymbolIndex())
    private val semantic = GroovySemantics(service.classpathService.getTypeLookup(), workspaceMemberLookup = index)
    private val signature = SignatureHelpProvider(service, DocumentProvider(), semantic)
    private val definition = MethodResolutionStrategy(service, null)
    private val hover = MethodCallMetadataResolver(service.classpathService, service.gdkProvider, semantic)
    private val hints = HintContext(
        model,
        module,
        table,
        service.getAllSymbolStorages().values.flatMap { it.symbols.values.flatten() },
        service,
        semantic,
        InlayHintsConfiguration(),
        KotlinLogging.logger {},
    )

    suspend fun describe(context: ResolutionContext, source: String, owner: String): String {
        val call = context.targetNode as MethodCallExpression
        val receivers = listOf(
            signature.receiverFor(call, model, module).probe(),
            InlayHintsCandidates.receiverFor(call, hints).probe(),
            hover.receiverFor(call, module, model).probe(),
            definition.receiverFor(call, context, module).probe(),
            checkNotNull(memberAccess(call, model, semantic, module)).receiver.probe(),
        )
        val completions = CompletionProvider.getContextualCompletions(
            context.documentUri.toString(),
            context.position.line,
            context.position.character,
            service,
            semantic,
            source,
        ).map { (it.filterText ?: it.label).substringBefore('(') }
        // Hold the fixture owner fixed so receiver errors cannot mask member lookup differences.
        val types = receivers.joinToString("/")
        return "$types ${members(owner, completions)}"
    }

    private fun Receiver.probe(): String = when (this) {
        is Receiver.Resolved -> type.value
        is Receiver.ImplicitThis -> owner.value
        Receiver.OwnerOrDelegate, is Receiver.Unknown -> "-"
    }

    private fun members(owner: String, completions: List<String>): String {
        val type = module.classes.single { it.name == owner }
        val classes = sequenceOf(type) + type.superClassChain().takeWhile { it.name != "java.lang.Object" }
        val ast = classes.flatMap { node ->
            node.methods.filter { it.lineNumber > 0 }.map { it.name } +
                node.fields.filter { it.lineNumber > 0 }.map { it.name }
        }.toSortedSet()
        val indexed = index.getAllMembers(owner.replace('.', '/'), includeInherited = true).map { it.name }
        val names = module.classes.flatMap { node ->
            node.methods.map { it.name } + node.fields.map { it.name }
        }.toSet()

        // Isolate the two inputs to the production lookup so one cannot hide a regression in the other.
        fun zeroArity(source: SourceMethods) = names.filter { name ->
            hints.findSourceMethodCandidates(
                name,
                0,
                QualifiedClassName(owner),
                false,
                source,
            ).isNotEmpty()
        }.sorted()
        val candidates = zeroArity(SourceMethods(model.getAllClassNodes(), emptyList(), javaLangTypeAliases))
        val workspaceClasses = hints.workspaceSymbols.filterIsInstance<Symbol.Class>().map { it.node }
        val workspace = zeroArity(SourceMethods(emptyList(), workspaceClasses, javaLangTypeAliases))
        val offered = completions.intersect(names).toSortedSet()
        return "$owner:$ast/${indexed.toSortedSet()}/$offered $candidates/$workspace"
    }
}
