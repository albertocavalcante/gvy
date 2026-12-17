// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.converters.toGroovyPosition
import com.github.albertocavalcante.gvy.gls.converters.toLspRange
import com.github.albertocavalcante.gvy.gls.errors.PositionException
import com.github.albertocavalcante.gvy.gls.providers.definition.DefinitionProvider
import com.github.albertocavalcante.gvy.gls.providers.definition.DefinitionResolver
import com.github.albertocavalcante.gvy.gls.providers.definition.DefinitionResolver.DefinitionResult
import com.github.albertocavalcante.gvy.gls.providers.definition.resolution.LocalSymbolResolutionStrategy
import com.github.albertocavalcante.gvy.gls.providers.definition.resolution.ResolutionContext
import com.github.albertocavalcante.gvy.gls.providers.definition.resolution.ResolutionResult
import com.github.albertocavalcante.gvy.gls.providers.definition.resolution.SemanticDBResolutionStrategy
import com.github.albertocavalcante.gvy.gls.providers.rename.RenameProvider
import com.github.albertocavalcante.gvy.gls.providers.rename.RenameSourceSnapshots
import com.github.albertocavalcante.gvy.gls.services.DocumentSnapshot
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import groovyjarjarantlr4.v4.runtime.CharStreams
import kotlinx.coroutines.runBlocking
import org.apache.groovy.parser.antlr4.GroovyLangLexer
import org.apache.groovy.parser.antlr4.GroovyLexer
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestReporter
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path

class ResolverParityTest {
    @Test
    @Timeout(60)
    fun `definition and rename agree on every identifier`(@TempDir root: Path, reporter: TestReporter): Unit =
        runBlocking {
            val reports = resolverCorpus.flatMap { fixture ->
                val rows = collect(root, fixture)
                val report = rows.joinToString("\n")
                reporter.publishEntry(fixture.file, report)
                rows
            }
            val expected = resolverCorpus.flatMap { it.expected }
            assertEquals(expected.sorted().joinToString("\n"), reports.sorted().joinToString("\n"))
        }

    private suspend fun collect(root: Path, fixture: ResolverFixture): List<String> {
        val source = fixture.source
        val service = GroovyCompilationService()
        try {
            service.workspaceManager.initializeWorkspace(root)
            val uri = root.resolve(fixture.file).toUri()
            service.compile(uri, source)
            val probe = Probe(service, uri, fixture)
            val rows = GroovyLangLexer(CharStreams.fromString(source)).allTokens
                .filter { it.type == GroovyLexer.Identifier || it.type == GroovyLexer.CapitalizedIdentifier }
                .map { probe.row(it.text, Position(it.line - 1, it.charPositionInLine)) }
            return rows
        } finally {
            service.shutdown()
        }
    }
}

private fun Position.key() = "$line:$character"

private class Probe(service: GroovyCompilationService, private val uri: URI, private val fixture: ResolverFixture) {
    private val source = fixture.source
    private val text = TextIndex(source)
    private val model = checkNotNull(service.getAstModel(uri))
    private val table = checkNotNull(service.getSymbolTable(uri))
    private val index = checkNotNull(service.getWorkspaceSymbolIndex())
    private val local = LocalSymbolResolutionStrategy(model, table)
    private val indexed = SemanticDBResolutionStrategy(index)
    private val resolver = DefinitionResolver(model, table, service, workspaceSymbolIndex = index)
    private val definition = DefinitionProvider(service)
    private val rename = RenameProvider(service) { if (it == uri) source else null }
    private val calls = CallParity(service, uri)

    suspend fun row(name: String, cursor: Position): String {
        val context = context(cursor)
        val ast = context?.let { local.resolve(it).answer() }
        val db = context?.let { indexed.resolve(it).answer() }
        val target = definition.lookupDefinitions(uri.toString(), cursor).getOrThrow()
        check(target.size <= 1)
        val declarations = listOf(location(ast), location(db), target.singleOrNull()).joinToString("/") {
            it?.let { location -> anchor(location) } ?: "-"
        }
        val receivers = fixture.owners[cursor.key()]?.let { owner ->
            calls.describe(checkNotNull(context), source, owner)
        } ?: "-"
        val targets = "$declarations/${renameTarget(cursor)}"
        return "${fixture.file}:${cursor.key()} $name $targets ${edits(cursor, name)} $receivers"
    }

    private fun ResolutionResult.answer(): DefinitionResult? = fold(
        { error ->
            error.cause?.let { throw it }
            null
        },
        { it },
    )

    private fun context(cursor: Position): ResolutionContext? = try {
        val position = cursor.toGroovyPosition()
        ResolutionContext(resolver.validateAndFindNode(uri, position), uri, position, isMemberTypeUse = false)
    } catch (_: PositionException) {
        null
    }

    private fun location(result: DefinitionResult?): Location? = when (result) {
        is DefinitionResult.Source -> Location(result.uri.toString(), checkNotNull(result.node.toLspRange()))
        is DefinitionResult.Binary -> Location(result.uri.toString(), checkNotNull(result.range))
        null -> null
    }

    private fun anchor(location: Location): String {
        check(URI.create(location.uri) == uri)
        return "${location.range.start.key()}-${location.range.end.key()}"
    }

    private suspend fun renameTarget(cursor: Position): String = try {
        val sources = RenameSourceSnapshots { if (it == uri) DocumentSnapshot(source, null) else null }
        anchor(rename.captureTarget(uri.toString(), cursor, sources).definitionLocation)
    } catch (error: ResponseErrorException) {
        "refused(${error.responseError.code})"
    }

    private suspend fun edits(cursor: Position, name: String): String = try {
        val changes = rename.provideRename(uri.toString(), cursor, "parityProbe").documentChanges
        changes.filter { it.isLeft }.flatMap { change ->
            check(URI.create(change.left.textDocument.uri) == uri)
            change.left.edits.map { edit ->
                check(edit.newText == "parityProbe")
                check(text.text.substring(text.offsetOf(edit.range.start), text.offsetOf(edit.range.end)) == name)
                edit.range.start.key()
            }
        }.sorted().joinToString(",")
    } catch (error: ResponseErrorException) {
        "refused(${error.responseError.code}:${error.message})"
    }
}
