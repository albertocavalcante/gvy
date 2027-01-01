// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.version.GroovyVersion
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionInfo
import com.github.albertocavalcante.gvy.gls.version.GroovyVersionSource
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** #3195: a shared compile must not answer a newer Groovy version selection with the previous target's findings. */
class SharedCompilationVersionIdentityTest {
    @TempDir
    lateinit var root: Path

    private fun version(raw: String) =
        GroovyVersionInfo(requireNotNull(GroovyVersion.parse(raw)), GroovyVersionSource.OVERRIDE)

    @Test
    fun `request after Groovy version change does not join a pending compile targeting the previous version`(): Unit =
        runBlocking {
            val documents = DocumentProvider()
            val service = GroovyCompilationService(documentProvider = documents)
            val firstEntered = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            try {
                service.workspaceManager.initializeWorkspace(root)
                service.updateGroovySelection(version("2.4.21"), null)
                val uri = root.resolve("Lambda.groovy").toUri()
                documents.put(uri, LAMBDA_SOURCE)

                service.targetObserver = { target, _ ->
                    if (target?.version == GroovyVersion.parse("2.4.21")) {
                        firstEntered.countDown()
                        check(releaseFirst.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                            "Timed out waiting to release first compile"
                        }
                    }
                }

                val first = async(Dispatchers.Default) { service.ensureCompiled(uri) }
                assertTrue(
                    firstEntered.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "First compile should reach targetObserver",
                )

                service.updateGroovySelection(version("4.0.33"), null)

                val second = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    service.ensureCompiled(uri)
                }
                val secondResult = assertNotNull(withTimeout(AWAIT_TIMEOUT_MS) { second.await() })
                releaseFirst.countDown()
                val firstResult = assertNotNull(withTimeout(AWAIT_TIMEOUT_MS) { first.await() })

                val firstFinding = firstResult.diagnostics.single()
                assertEquals("groovy-version", firstFinding.code?.left)
                assertTrue(firstFinding.message.contains("2.4.21"), firstFinding.message)
                assertTrue(
                    secondResult.diagnostics.isEmpty(),
                    "Expected no findings for Groovy 4.0.33, got: ${secondResult.diagnostics}",
                )
            } finally {
                releaseFirst.countDown()
                service.shutdown()
            }
        }

    @Test
    fun `request after selecting the same Groovy version still shares the pending compile`(): Unit = runBlocking {
        val documents = DocumentProvider()
        val service = GroovyCompilationService(documentProvider = documents)
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val observerCalls = AtomicInteger(0)
        try {
            service.workspaceManager.initializeWorkspace(root)
            service.updateGroovySelection(version("2.4.21"), null)
            val uri = root.resolve("Lambda.groovy").toUri()
            documents.put(uri, LAMBDA_SOURCE)

            service.targetObserver = { _, _ ->
                if (observerCalls.incrementAndGet() == 1) {
                    firstEntered.countDown()
                    check(releaseFirst.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        "Timed out waiting to release shared compile"
                    }
                }
            }

            val first = async(Dispatchers.Default) { service.ensureCompiled(uri) }
            assertTrue(
                firstEntered.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "First compile should reach targetObserver",
            )

            service.updateGroovySelection(version("2.4.21"), null)

            val second = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                service.ensureCompiled(uri)
            }
            assertFalse(second.isCompleted, "Second request for the same version should share the pending compile")

            releaseFirst.countDown()
            val firstResult = assertNotNull(withTimeout(AWAIT_TIMEOUT_MS) { first.await() })
            val secondResult = assertNotNull(withTimeout(AWAIT_TIMEOUT_MS) { second.await() })

            assertSame(firstResult, secondResult, "Both callers should receive the single shared compile result")
            assertEquals(1, observerCalls.get(), "Same Groovy version must not trigger a duplicate compile")
            assertEquals(listOf("groovy-version"), secondResult.diagnostics.mapNotNull { it.code?.left })
        } finally {
            releaseFirst.countDown()
            service.shutdown()
        }
    }

    companion object {
        private const val LAMBDA_SOURCE = "[1].each(x -> x)\n"
        private const val LATCH_TIMEOUT_SECONDS = 10L
        private const val AWAIT_TIMEOUT_MS = 10_000L
    }
}
