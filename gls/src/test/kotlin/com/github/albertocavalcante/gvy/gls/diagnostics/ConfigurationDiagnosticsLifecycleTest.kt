// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.diagnostics

import com.github.albertocavalcante.gvy.gls.compilation.CompilationResult
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.contentHash
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.services.DiagnosticsCollectionResult
import com.github.albertocavalcante.gvy.gls.services.DiagnosticsService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.source.DocumentVersion
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticRelatedInformation
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.services.LanguageClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConfigurationDiagnosticsLifecycleTest {
    @Test
    fun `shared configuration notices merge and clear on correction`(@TempDir root: Path): Unit = runTest {
        val config = root.resolve(".codenarc")
        val oldText = "ruleset { ruleset('rulesets/empty.xml') }"
        Files.writeString(config, oldText)
        val first = root.resolve("First.groovy").toUri()
        val second = root.resolve("Second.groovy").toUri()
        val documents = DocumentProvider().apply {
            put(first, "class First {}", DocumentVersion.of(1))
            put(second, "class Second {}", DocumentVersion.of(1))
        }
        val compilation = mockk<GroovyCompilationService>()
        val providers = mockk<DiagnosticsService>()
        val result = mockk<CompilationResult>()
        every { result.diagnostics } returns emptyList()
        every { result.parseCompleted } returns true
        every { result.outcome } returns null
        every { result.sourceMembershipKnown } returns null
        every { result.sourceVisibilityKnown } returns null
        coEvery { compilation.compileAsync(any(), any(), any()) } returns CompletableDeferred(result)
        var notices = listOf(configNotice(config.toUri(), contentHash(oldText)))
        coEvery { providers.collectDiagnostics(any(), any(), any()) } coAnswers {
            DiagnosticsCollectionResult(notices, listOf("codenarc"), emptyList())
        }
        val publications = mutableListOf<PublishDiagnosticsParams>()
        val client = mockk<LanguageClient>()
        every { client.publishDiagnostics(capture(publications)) } just Runs
        val scope = CoroutineScope(SupervisorJob())
        val orchestrator =
            DiagnosticsOrchestrator(scope, compilation, providers, documents, ServerConfiguration(), { client })

        orchestrator.trigger(first, "class First {}")
        orchestrator.awaitDiagnostics(first)
        orchestrator.trigger(second, "class Second {}")
        orchestrator.awaitDiagnostics(second)
        assertEquals(1, publications.last { it.uri == config.toUri().toString() }.diagnostics.size)
        orchestrator.close(first)
        assertEquals(1, publications.last { it.uri == config.toUri().toString() }.diagnostics.size)

        Files.writeString(config, "ruleset { ruleset('rulesets/basic.xml') }")
        notices = emptyList()
        orchestrator.invalidateWorkspaceConfiguration()
        assertTrue(publications.last { it.uri == config.toUri().toString() }.diagnostics.isEmpty())
        orchestrator.trigger(second, "class Second {}")
        orchestrator.awaitDiagnostics(second)
        assertTrue(publications.last { it.uri == config.toUri().toString() }.diagnostics.isEmpty())
        scope.cancel()
    }

    @Test
    fun `unsaved configuration edits never receive stale disk ranges`(@TempDir root: Path): Unit = runTest {
        val config = root.resolve(".codenarc")
        val text = "ruleset { ruleset('rulesets/empty.xml') }"
        Files.writeString(config, text)
        val source = root.resolve("Source.groovy").toUri()
        val documents = DocumentProvider().apply {
            put(source, "class Source {}", DocumentVersion.of(1))
            put(config.toUri(), text, DocumentVersion.of(1))
        }
        val compilation = mockk<GroovyCompilationService>()
        val providers = mockk<DiagnosticsService>()
        val result = mockk<CompilationResult>()
        every { result.diagnostics } returns emptyList()
        every { result.parseCompleted } returns true
        every { result.outcome } returns null
        every { result.sourceMembershipKnown } returns null
        every { result.sourceVisibilityKnown } returns null
        coEvery { compilation.compileAsync(any(), any(), any()) } returns CompletableDeferred(result)
        coEvery { providers.collectDiagnostics(any(), any(), any()) } returns
            DiagnosticsCollectionResult(
                listOf(configNotice(config.toUri(), contentHash(text))),
                listOf("codenarc"),
                emptyList(),
            )
        val publications = mutableListOf<PublishDiagnosticsParams>()
        val client = mockk<LanguageClient>()
        every { client.publishDiagnostics(capture(publications)) } just Runs
        val scope = CoroutineScope(SupervisorJob())
        val orchestrator =
            DiagnosticsOrchestrator(scope, compilation, providers, documents, ServerConfiguration(), { client })
        orchestrator.trigger(source, "class Source {}")
        orchestrator.awaitDiagnostics(source)
        documents.update(config.toUri(), "// unsaved edit\n$text", DocumentVersion.of(2))
        orchestrator.documentChanged(config.toUri())
        assertTrue(publications.last { it.uri == config.toUri().toString() }.diagnostics.isEmpty())
        orchestrator.trigger(source, "class Source {}")
        orchestrator.awaitDiagnostics(source)
        assertTrue(publications.last { it.uri == config.toUri().toString() }.diagnostics.isEmpty())
        scope.cancel()
    }

    @Test
    fun `changed closed configuration cannot publish an obsolete literal range`(@TempDir root: Path): Unit = runTest {
        val config = root.resolve(".codenarc")
        val text = "ruleset { ruleset('rulesets/empty.xml') }"
        Files.writeString(config, text)
        val source = root.resolve("Source.groovy").toUri()
        val documents = DocumentProvider().apply { put(source, "class Source {}", DocumentVersion.of(1)) }
        val compilation = mockk<GroovyCompilationService>()
        val providers = mockk<DiagnosticsService>()
        val result = mockk<CompilationResult>()
        every { result.diagnostics } returns emptyList()
        every { result.parseCompleted } returns true
        every { result.outcome } returns null
        every { result.sourceMembershipKnown } returns null
        every { result.sourceVisibilityKnown } returns null
        coEvery { compilation.compileAsync(any(), any(), any()) } returns CompletableDeferred(result)
        coEvery { providers.collectDiagnostics(any(), any(), any()) } returns
            DiagnosticsCollectionResult(
                listOf(configNotice(config.toUri(), contentHash(text))),
                listOf("codenarc"),
                emptyList(),
            )
        val publications = mutableListOf<PublishDiagnosticsParams>()
        val client = mockk<LanguageClient>()
        every { client.publishDiagnostics(capture(publications)) } just Runs
        val scope = CoroutineScope(SupervisorJob())
        var lookups = 0
        val orchestrator = DiagnosticsOrchestrator(
            scope,
            compilation,
            providers,
            documents,
            ServerConfiguration(),
            {
                if (++lookups == 2) Files.writeString(config, "// changed after initial check\n$text")
                client
            },
        )
        orchestrator.trigger(source, "class Source {}")
        orchestrator.awaitDiagnostics(source)
        assertTrue(publications.none { it.uri == config.toUri().toString() && it.diagnostics.isNotEmpty() })
        scope.cancel()
    }

    @Test
    fun `delayed obsolete run cannot republish configuration after invalidation`(@TempDir root: Path): Unit = runTest {
        val config = root.resolve(".codenarc")
        val text = "ruleset { ruleset('rulesets/empty.xml') }"
        Files.writeString(config, text)
        val source = root.resolve("Source.groovy").toUri()
        val documents = DocumentProvider().apply { put(source, "class Source {}", DocumentVersion.of(1)) }
        val compilation = mockk<GroovyCompilationService>()
        val providers = mockk<DiagnosticsService>()
        val result = mockk<CompilationResult>()
        every { result.diagnostics } returns emptyList()
        every { result.parseCompleted } returns true
        every { result.outcome } returns null
        every { result.sourceMembershipKnown } returns null
        every { result.sourceVisibilityKnown } returns null
        coEvery { compilation.compileAsync(any(), any(), any()) } returns CompletableDeferred(result)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        coEvery { providers.collectDiagnostics(any(), any(), any()) } coAnswers {
            started.complete(Unit)
            withContext(NonCancellable) { finish.await() }
            DiagnosticsCollectionResult(
                listOf(configNotice(config.toUri(), contentHash(text))),
                listOf("codenarc"),
                emptyList(),
            )
        }
        val publications = mutableListOf<PublishDiagnosticsParams>()
        val client = mockk<LanguageClient>()
        every { client.publishDiagnostics(capture(publications)) } just Runs
        val scope = CoroutineScope(SupervisorJob())
        val orchestrator =
            DiagnosticsOrchestrator(scope, compilation, providers, documents, ServerConfiguration(), { client })
        orchestrator.trigger(source, "class Source {}")
        started.await()
        val oldJob = orchestrator.getDiagnosticJob(source)!!
        orchestrator.invalidateWorkspaceConfiguration()
        finish.complete(Unit)
        oldJob.join()
        assertTrue(publications.none { it.uri == config.toUri().toString() && it.diagnostics.isNotEmpty() })
        scope.cancel()
    }

    @Test
    fun `closed configuration disk hashing does not hold the document lifecycle lock`(@TempDir root: Path): Unit =
        runTest {
            val config = root.resolve(".codenarc")
            val text = "ruleset { ruleset('rulesets/empty.xml') }"
            Files.writeString(config, text)
            val source = root.resolve("Source.groovy").toUri()
            val other = root.resolve("Other.groovy").toUri()
            val documents = DocumentProvider().apply { put(source, "class Source {}", DocumentVersion.of(1)) }
            val compilation = mockk<GroovyCompilationService>()
            val providers = mockk<DiagnosticsService>()
            val result = mockk<CompilationResult>()
            every { result.diagnostics } returns emptyList()
            every { result.parseCompleted } returns true
            every { result.outcome } returns null
            every { result.sourceMembershipKnown } returns null
            every { result.sourceVisibilityKnown } returns null
            coEvery { compilation.compileAsync(any(), any(), any()) } returns CompletableDeferred(result)
            coEvery { providers.collectDiagnostics(any(), any(), any()) } returns
                DiagnosticsCollectionResult(
                    listOf(configNotice(config.toUri(), contentHash(text))),
                    listOf("codenarc"),
                    emptyList(),
                )
            val publications = mutableListOf<PublishDiagnosticsParams>()
            val client = mockk<LanguageClient>()
            every { client.publishDiagnostics(capture(publications)) } just Runs
            val finalHashStarted = CountDownLatch(1)
            val releaseFinalHash = CountDownLatch(1)
            val hashLock = Any()
            var hashCalls = 0
            val scope = CoroutineScope(SupervisorJob())
            val orchestrator = DiagnosticsOrchestrator(
                scope,
                compilation,
                providers,
                documents,
                ServerConfiguration(),
                { client },
                configurationDiskHash = { uri ->
                    val call = synchronized(hashLock) { ++hashCalls }
                    if (call == 2) {
                        finalHashStarted.countDown()
                        assertTrue(releaseFinalHash.await(10, TimeUnit.SECONDS), "test should release disk hash")
                    }
                    diskConfigurationHash(uri)
                },
            )
            try {
                orchestrator.trigger(source, "class Source {}")
                assertTrue(finalHashStarted.await(10, TimeUnit.SECONDS), "final disk hash should start")
                // Mutating DocumentProvider acquires lifecycleLock; this would deadlock if disk hashing held it.
                documents.put(other, "class Other {}", DocumentVersion.of(1))
                assertEquals("class Other {}", documents.get(other))
                releaseFinalHash.countDown()
                orchestrator.awaitDiagnostics(source)
                assertEquals(1, publications.last { it.uri == config.toUri().toString() }.diagnostics.size)
            } finally {
                releaseFinalHash.countDown()
                scope.cancel()
            }
        }

    @Test
    fun `opening a closed configuration during off-lock disk hashing drops the stale notice`(
        @TempDir root: Path,
    ): Unit = runTest {
        val config = root.resolve(".codenarc")
        val text = "ruleset { ruleset('rulesets/empty.xml') }"
        Files.writeString(config, text)
        val source = root.resolve("Source.groovy").toUri()
        val documents = DocumentProvider().apply { put(source, "class Source {}", DocumentVersion.of(1)) }
        val compilation = mockk<GroovyCompilationService>()
        val providers = mockk<DiagnosticsService>()
        val result = mockk<CompilationResult>()
        every { result.diagnostics } returns emptyList()
        every { result.parseCompleted } returns true
        every { result.outcome } returns null
        every { result.sourceMembershipKnown } returns null
        every { result.sourceVisibilityKnown } returns null
        coEvery { compilation.compileAsync(any(), any(), any()) } returns CompletableDeferred(result)
        coEvery { providers.collectDiagnostics(any(), any(), any()) } returns
            DiagnosticsCollectionResult(
                listOf(configNotice(config.toUri(), contentHash(text))),
                listOf("codenarc"),
                emptyList(),
            )
        val publications = mutableListOf<PublishDiagnosticsParams>()
        val client = mockk<LanguageClient>()
        every { client.publishDiagnostics(capture(publications)) } just Runs
        val finalHashStarted = CountDownLatch(1)
        val releaseFinalHash = CountDownLatch(1)
        val hashLock = Any()
        var hashCalls = 0
        val scope = CoroutineScope(SupervisorJob())
        val orchestrator = DiagnosticsOrchestrator(
            scope,
            compilation,
            providers,
            documents,
            ServerConfiguration(),
            { client },
            configurationDiskHash = { uri ->
                val call = synchronized(hashLock) { ++hashCalls }
                if (call == 2) {
                    finalHashStarted.countDown()
                    assertTrue(releaseFinalHash.await(10, TimeUnit.SECONDS), "test should release disk hash")
                }
                diskConfigurationHash(uri)
            },
        )
        try {
            orchestrator.trigger(source, "class Source {}")
            assertTrue(finalHashStarted.await(10, TimeUnit.SECONDS), "final disk hash should start")
            documents.put(config.toUri(), "// unsaved edit\n$text", DocumentVersion.of(1))
            releaseFinalHash.countDown()
            orchestrator.awaitDiagnostics(source)
            assertTrue(publications.none { it.uri == config.toUri().toString() && it.diagnostics.isNotEmpty() })
        } finally {
            releaseFinalHash.countDown()
            scope.cancel()
        }
    }

    private fun configNotice(config: URI, hash: String): Diagnostic {
        val literal = Range(Position(0, 18), Position(0, 38))
        return Diagnostic(
            Range(Position(0, 0), Position(0, 0)),
            "Invalid ruleset",
            DiagnosticSeverity.Information,
            "gvy",
            "gvy.providerFailure",
        ).apply {
            data = mapOf("provider" to "codenarc", "configurationUri" to config.toString(), "configurationHash" to hash)
            relatedInformation =
                listOf(DiagnosticRelatedInformation(Location(config.toString(), literal), "Unknown ruleset"))
        }
    }
}
