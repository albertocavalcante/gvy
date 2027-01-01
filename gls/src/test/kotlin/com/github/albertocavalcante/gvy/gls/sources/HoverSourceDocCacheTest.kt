// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverContentGenerator
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverProvider
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallMetadataResolver
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HoverSourceDocCacheTest {

    @Test
    fun `default LRU capacity is 2048 entries and default timeout is 150ms`() {
        assertEquals(2048, HoverSourceDocCache.DEFAULT_MAX_ENTRIES)
        assertEquals(150L, HoverSourceDocCache.DEFAULT_TIMEOUT_MS)
    }

    @Test
    fun `slow source lookup returns loading notice quickly and caches full Javadoc for second hover`(): Unit =
        runBlocking {
            val fetchCalls = AtomicInteger(0)
            val fetchStarted = CompletableDeferred<Unit>()
            val releaseFetch = CompletableDeferred<Unit>()
            val mockNavigator = createSlowArrayListNavigator(fetchCalls, fetchStarted, releaseFetch)
            val (compilationService, documentProvider, contentGenerator) = createHoverContext()

            try {
                HoverSourceDocCache(
                    maxEntries = HoverSourceDocCache.DEFAULT_MAX_ENTRIES,
                    timeoutMs = HoverSourceDocCache.DEFAULT_TIMEOUT_MS,
                    ioDispatcher = Dispatchers.IO,
                ).use { cache ->
                    val provider = HoverProvider(
                        compilationService = compilationService,
                        documentProvider = documentProvider,
                        contentGenerator = contentGenerator,
                        sourceNavigator = mockNavigator,
                        sourceDocCache = cache,
                    )

                    val code = "import java.util.ArrayList\n\nclass Sample {\n    ArrayList items = new ArrayList()\n}"
                    val uri = URI.create("file:///slow-source-hover.groovy")
                    documentProvider.put(uri, code)
                    compilationService.compile(uri, code)

                    var firstHoverContent = ""
                    val elapsedMs = measureTimeMillis {
                        val firstHover = assertNotNull(provider.provideHover(uri.toString(), Position(0, 20)))
                        firstHoverContent = firstHover.contents.right.value
                    }

                    assertTrue(elapsedMs < 400L, "First hover should complete promptly, took ${elapsedMs}ms")
                    assertTrue(firstHoverContent.contains("import java.util.ArrayList"), firstHoverContent)
                    assertTrue(firstHoverContent.contains(HoverSourceDocCache.LOADING_NOTICE), firstHoverContent)

                    fetchStarted.await()
                    releaseFetch.complete(Unit)
                    waitUntilCached(cache, 1)

                    val secondHover = assertNotNull(provider.provideHover(uri.toString(), Position(0, 20)))
                    val secondContent = secondHover.contents.right.value
                    assertTrue(secondContent.contains("Resizable-array implementation"), secondContent)
                    assertFalse(secondContent.contains(HoverSourceDocCache.LOADING_NOTICE), secondContent)
                    assertEquals(1, fetchCalls.get(), "Background warm should be reused without refetching")
                }
            } finally {
                compilationService.shutdown()
            }
        }

    private suspend fun waitUntilCached(cache: HoverSourceDocCache, expectedSize: Int) {
        repeat(40) {
            if (cache.size() >= expectedSize) return
            delay(25)
        }
    }

    private fun createHoverContext(): Triple<GroovyCompilationService, DocumentProvider, HoverContentGenerator> {
        val compilationService = GroovyCompilationService()
        val documentProvider = DocumentProvider()
        val semantics = GroovySemantics(compilationService.classpathService.getTypeLookup())
        val resolver = MethodCallMetadataResolver(
            compilationService.classpathService,
            compilationService.gdkProvider,
            semantics,
        )
        return Triple(compilationService, documentProvider, HoverContentGenerator(semantics, resolver))
    }

    private fun createSlowArrayListNavigator(
        fetchCalls: AtomicInteger,
        fetchStarted: CompletableDeferred<Unit>,
        releaseFetch: CompletableDeferred<Unit>,
    ): SourceNavigator {
        val mockNavigator = mockk<SourceNavigator>()
        coEvery {
            mockNavigator.navigateToSource(any(), eq("java.util.ArrayList"))
        } coAnswers {
            fetchCalls.incrementAndGet()
            fetchStarted.complete(Unit)
            releaseFetch.await()
            SourceNavigator.SourceResult.SourceLocation(
                uri = URI.create("file:///extracted/java/util/ArrayList.java"),
                className = "java.util.ArrayList",
                lineNumber = 100,
                documentation = Documentation(
                    summary = "Resizable-array implementation of the List interface.",
                    description = "Resizable-array implementation of the List interface.",
                ),
            )
        }
        return mockNavigator
    }

    @Test
    fun `concurrent hovers for the same slow key coalesce to a single fetch`(): Unit = runBlocking {
        HoverSourceDocCache(maxEntries = 16, timeoutMs = 150L, ioDispatcher = Dispatchers.IO).use { cache ->
            val calls = AtomicInteger(0)
            val key = SourceDocCacheKey(
                generation = cache.generation(),
                className = "java.lang.String",
                kind = SourceDocMemberKind.METHOD,
                memberName = "substring",
                arity = 1,
                paramSignature = "int",
            )

            val firstBatch = (1..6).map {
                async(Dispatchers.Default) {
                    cache.lookup(key) {
                        calls.incrementAndGet()
                        delay(300)
                        Documentation(summary = "Returns a substring.")
                    }
                }
            }.awaitAll()

            assertTrue(
                firstBatch.all { it is DocLookupOutcome.Loading },
                "All concurrent slow hovers should get Loading",
            )
            delay(380)

            val hit = cache.lookup(key) {
                calls.incrementAndGet()
                Documentation(summary = "Should not run")
            }
            assertTrue(hit is DocLookupOutcome.Hit)
            assertEquals("Returns a substring.", hit.doc?.summary)
            assertEquals(1, calls.get(), "Concurrent misses for identical key must coalesce to exactly one fetch")
        }
    }

    @Test
    fun `LRU eviction bounds cache size and promotes recently accessed entries`(): Unit = runBlocking {
        HoverSourceDocCache(maxEntries = 2, timeoutMs = 500L, ioDispatcher = Dispatchers.IO).use { cache ->
            val gen = cache.generation()
            val keyA = SourceDocCacheKey(gen, "com.example.A", SourceDocMemberKind.TYPE)
            val keyB = SourceDocCacheKey(gen, "com.example.B", SourceDocMemberKind.TYPE)
            val keyC = SourceDocCacheKey(gen, "com.example.C", SourceDocMemberKind.TYPE)

            cache.lookup(keyA) { Documentation(summary = "Doc A") }
            cache.lookup(keyB) { Documentation(summary = "Doc B") }
            assertEquals(2, cache.size())

            // Touch A so B becomes least recently used
            val touchA = cache.lookup(keyA) { error("A should be cached") }
            assertEquals("Doc A", (touchA as DocLookupOutcome.Hit).doc?.summary)

            // Insert C -> evicts B, retains A and C
            cache.lookup(keyC) { Documentation(summary = "Doc C") }
            assertEquals(2, cache.size())

            val callsForB = AtomicInteger(0)
            val refetchedB = cache.lookup(keyB) {
                callsForB.incrementAndGet()
                Documentation(summary = "Doc B reloaded")
            }
            assertEquals(1, callsForB.get(), "Evicted key B must re-fetch")
            assertEquals("Doc B reloaded", (refetchedB as DocLookupOutcome.Hit).doc?.summary)
        }
    }

    @Test
    fun `generation invalidation drops stale entries and negative-caches empty lookups`(): Unit = runBlocking {
        HoverSourceDocCache(maxEntries = 16, timeoutMs = 500L, ioDispatcher = Dispatchers.IO).use { cache ->
            val emptyFetchCount = AtomicInteger(0)
            val gen0 = cache.generation()
            val emptyKey = SourceDocCacheKey(gen0, "com.example.NoDoc", SourceDocMemberKind.FIELD, memberName = "X")

            val firstEmpty = cache.lookup(emptyKey) {
                emptyFetchCount.incrementAndGet()
                null
            }
            val secondEmpty = cache.lookup(emptyKey) {
                emptyFetchCount.incrementAndGet()
                Documentation(summary = "Should not re-fetch")
            }

            assertNull((firstEmpty as DocLookupOutcome.Hit).doc)
            assertNull((secondEmpty as DocLookupOutcome.Hit).doc)
            assertEquals(1, emptyFetchCount.get(), "Completed null lookup must be negative-cached")

            val docKey0 = SourceDocCacheKey(gen0, "com.example.Api", SourceDocMemberKind.TYPE)
            cache.lookup(docKey0) { Documentation(summary = "Version 1") }
            assertEquals(2, cache.size())

            cache.invalidateAll()
            assertEquals(0, cache.size())
            val gen1 = cache.generation()
            assertTrue(gen1 > gen0)

            val docKey1 = docKey0.copy(generation = gen1)
            val fresh = cache.lookup(docKey1) { Documentation(summary = "Version 2") }
            assertEquals("Version 2", (fresh as DocLookupOutcome.Hit).doc?.summary)
        }
    }

    @Test
    fun `hover fetches member, constructor, and field Javadoc through SourceNavigator`(): Unit = runBlocking {
        val compilationService = GroovyCompilationService()
        val documentProvider = DocumentProvider()
        val semantics = GroovySemantics(compilationService.classpathService.getTypeLookup())
        val resolver = MethodCallMetadataResolver(
            compilationService.classpathService,
            compilationService.gdkProvider,
            semantics,
        )
        val contentGenerator = HoverContentGenerator(semantics, resolver)
        val fakeNavigator = object : SourceNavigator {
            override suspend fun navigateToSource(classpathUri: URI, className: String): SourceNavigator.SourceResult =
                SourceNavigator.SourceResult.BinaryOnly(classpathUri, className, "unused")

            override suspend fun navigateToMethodSource(
                classpathUri: URI,
                className: String,
                methodName: String,
            ): SourceNavigator.SourceResult = SourceNavigator.SourceResult.BinaryOnly(classpathUri, className, "unused")

            override suspend fun navigateToMethodSource(
                classpathUri: URI,
                className: String,
                methodName: String,
                parameterCount: Int?,
                parameterTypes: List<String>?,
            ): SourceNavigator.SourceResult =
                if (className == "java.lang.String" && methodName == "substring" && parameterCount == 1) {
                    SourceNavigator.SourceResult.SourceLocation(
                        uri = URI.create("file:///extracted/java/lang/String.java"),
                        className = className,
                        lineNumber = 2000,
                        documentation = Documentation(
                            summary = "Returns a string that is a substring of this string.",
                            params = mapOf("beginIndex" to "the beginning index, inclusive."),
                            returnDoc = "the specified substring.",
                        ),
                    )
                } else {
                    SourceNavigator.SourceResult.BinaryOnly(classpathUri, className, "not found")
                }

            override suspend fun navigateToConstructorSource(
                classpathUri: URI,
                className: String,
                parameterCount: Int?,
                parameterTypes: List<String>?,
            ): SourceNavigator.SourceResult = if (className == "java.util.ArrayList" && parameterCount == 1) {
                SourceNavigator.SourceResult.SourceLocation(
                    uri = URI.create("file:///extracted/java/util/ArrayList.java"),
                    className = className,
                    lineNumber = 150,
                    documentation = Documentation(
                        summary = "Constructs an empty list with the specified initial capacity.",
                    ),
                )
            } else {
                SourceNavigator.SourceResult.BinaryOnly(classpathUri, className, "not found")
            }

            override suspend fun navigateToFieldSource(
                classpathUri: URI,
                className: String,
                fieldName: String,
            ): SourceNavigator.SourceResult = if (className == "java.lang.Integer" && fieldName == "MAX_VALUE") {
                SourceNavigator.SourceResult.SourceLocation(
                    uri = URI.create("file:///extracted/java/lang/Integer.java"),
                    className = className,
                    lineNumber = 65,
                    documentation = Documentation(
                        summary = "A constant holding the maximum value an int can have.",
                    ),
                )
            } else {
                SourceNavigator.SourceResult.BinaryOnly(classpathUri, className, "not found")
            }
        }

        val provider = HoverProvider(compilationService, documentProvider, contentGenerator, fakeNavigator)
        val code = """
            import java.util.ArrayList

            class Demo {
                void run(String text) {
                    def part = text.substring(1)
                    def list = new ArrayList(16)
                    def max = Integer.MAX_VALUE
                }
            }
        """.trimIndent()
        val uri = URI.create("file:///member-source-jar-hover.groovy")
        documentProvider.put(uri, code)
        compilationService.compile(uri, code)

        val methodHover = assertNotNull(provider.provideHover(uri.toString(), Position(4, 26)))
        val methodText = methodHover.contents.right.value
        assertTrue(methodText.contains("substring of this string"), methodText)
        assertTrue(methodText.contains("beginIndex"), methodText)

        val ctorHover = assertNotNull(provider.provideHover(uri.toString(), Position(5, 25)))
        val ctorText = ctorHover.contents.right.value
        assertTrue(ctorText.contains("specified initial capacity"), ctorText)

        val fieldHover = assertNotNull(provider.provideHover(uri.toString(), Position(6, 28)))
        val fieldText = fieldHover.contents.right.value
        assertTrue(fieldText.contains("maximum value an int can have"), fieldText)
        compilationService.shutdown()
    }

    @Test
    fun `invalidateAll and close gracefully resolve active lookups as Hit(null) without aborting caller`(): Unit =
        runBlocking {
            HoverSourceDocCache(maxEntries = 16, timeoutMs = 2_000L, ioDispatcher = Dispatchers.IO).use { cache ->
                val started = CompletableDeferred<Unit>()
                val gate = CompletableDeferred<Unit>()
                val key = SourceDocCacheKey(cache.generation(), "com.example.Invalidated", SourceDocMemberKind.TYPE)

                val active = async(Dispatchers.Default) {
                    cache.lookup(key) {
                        started.complete(Unit)
                        gate.await()
                        Documentation(summary = "Stale")
                    }
                }
                started.await()
                cache.invalidateAll()

                assertEquals(DocLookupOutcome.Hit(null), active.await())
                assertEquals(0, cache.size())
            }

            val closableCache = HoverSourceDocCache(maxEntries = 16, timeoutMs = 2_000L, ioDispatcher = Dispatchers.IO)
            val closeStarted = CompletableDeferred<Unit>()
            val closeGate = CompletableDeferred<Unit>()
            val closeKey = SourceDocCacheKey(closableCache.generation(), "com.example.Closed", SourceDocMemberKind.TYPE)

            val closeActive = async(Dispatchers.Default) {
                closableCache.lookup(closeKey) {
                    closeStarted.complete(Unit)
                    closeGate.await()
                    Documentation(summary = "Closed")
                }
            }
            closeStarted.await()
            closableCache.close()

            assertEquals(DocLookupOutcome.Hit(null), closeActive.await())
            assertEquals(DocLookupOutcome.Hit(null), closableCache.lookup(closeKey) { Documentation(summary = "No") })
        }

    @Test
    fun `caller cancellation propagates while leaving background warm intact and saturation caps in-flight`(): Unit =
        runBlocking {
            HoverSourceDocCache(maxEntries = 128, timeoutMs = 2_000L, ioDispatcher = Dispatchers.IO).use { cache ->
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val key = SourceDocCacheKey(cache.generation(), "com.example.CancelKeep", SourceDocMemberKind.TYPE)
                var callerSawCancel = false

                val callerJob = launch(Dispatchers.Default) {
                    try {
                        cache.lookup(key) {
                            started.complete(Unit)
                            release.await()
                            Documentation(summary = "Warmed despite caller cancel")
                        }
                    } catch (e: CancellationException) {
                        callerSawCancel = true
                        throw e
                    }
                }
                started.await()
                callerJob.cancelAndJoin()
                assertTrue(callerSawCancel, "Genuine caller cancellation must propagate")

                release.complete(Unit)
                waitUntilCached(cache, 1)
                val next = cache.lookup(key) { error("Background warm should have populated cache") }
                assertEquals("Warmed despite caller cancel", (next as DocLookupOutcome.Hit).doc?.summary)
            }
        }

    @Test
    fun `saturation caps active background workers at 64 and admits next lookup after release`(): Unit = runBlocking {
        HoverSourceDocCache(maxEntries = 128, timeoutMs = 2_000L, ioDispatcher = Dispatchers.IO).use { cache ->
            val allAdmitted = CompletableDeferred<Unit>()
            val admitted = AtomicInteger(0)
            val slotRelease = CompletableDeferred<Unit>()
            val gen = cache.generation()
            val burst = (1..64).map { idx ->
                async(Dispatchers.Default) {
                    cache.lookup(SourceDocCacheKey(gen, "com.example.Sat$idx", SourceDocMemberKind.TYPE)) {
                        if (admitted.incrementAndGet() == 64) allAdmitted.complete(Unit)
                        slotRelease.await()
                        Documentation(summary = "Doc $idx")
                    }
                }
            }
            withTimeout(5_000) { allAdmitted.await() }
            assertEquals(64, admitted.get(), "Exactly 64 workers must be admitted")

            val overflow = cache.lookup(SourceDocCacheKey(gen, "com.example.Overflow", SourceDocMemberKind.TYPE)) {
                error("65th worker must not launch while 64 slots are occupied")
            }
            assertEquals(DocLookupOutcome.Loading, overflow)

            slotRelease.complete(Unit)
            withTimeout(5_000) { burst.awaitAll() }

            val afterRelease = cache.lookup(
                SourceDocCacheKey(gen, "com.example.AfterRelease", SourceDocMemberKind.TYPE),
            ) { Documentation(summary = "Admitted after release") }
            assertEquals("Admitted after release", (afterRelease as DocLookupOutcome.Hit).doc?.summary)
        }
    }

    @Test
    fun `artifactUri isolates cache keys and competing constructors resolve by parameter type`(): Unit = runBlocking {
        HoverSourceDocCache(maxEntries = 16, timeoutMs = 200L, ioDispatcher = Dispatchers.IO).use { cache ->
            val gen0 = cache.generation()
            val keyV1 = SourceDocCacheKey(gen0, "com.example.Api", SourceDocMemberKind.TYPE, artifactUri = "jar:v1")
            val keyV2 = SourceDocCacheKey(gen0, "com.example.Api", SourceDocMemberKind.TYPE, artifactUri = "jar:v2")

            cache.lookup(keyV1) { Documentation(summary = "V1 doc") }
            val resV2 = cache.lookup(keyV2) { Documentation(summary = "V2 doc") }
            assertEquals("V2 doc", (resV2 as DocLookupOutcome.Hit).doc?.summary)

            // Competing 1-arg constructors in real Java source select the matching overload by type
            val ctorSource = """
                    package com.example;
                    public class Box {
                        /** Builds a text box. */
                        public Box(String label) {}
                        /** Builds a sized box. */
                        public Box(int size) {}
                    }
            """.trimIndent()
            val inspector = JavaSourceInspector()
            val stringCtor = assertNotNull(
                inspector.inspectConstructorFromContent(
                    ctorSource,
                    "com.example.Box",
                    1,
                    listOf("java.lang.String"),
                ),
            )
            assertTrue(stringCtor.documentation.summary.contains("text box"))
            val intCtor = assertNotNull(
                inspector.inspectConstructorFromContent(ctorSource, "com.example.Box", 1, listOf("int")),
            )
            assertTrue(intCtor.documentation.summary.contains("sized box"))
        }
    }

    @Test
    fun `transient BinaryOnly failures are not negative-cached and recover on subsequent hover`(): Unit = runBlocking {
        HoverSourceDocCache(maxEntries = 16, timeoutMs = 500L, ioDispatcher = Dispatchers.IO).use { cache ->
            val attempts = AtomicInteger(0)
            val navigator = object : SourceNavigator {
                override suspend fun navigateToSource(
                    classpathUri: URI,
                    className: String,
                ): SourceNavigator.SourceResult = if (attempts.incrementAndGet() == 1) {
                    SourceNavigator.SourceResult.BinaryOnly(classpathUri, className, "offline")
                } else {
                    SourceNavigator.SourceResult.SourceLocation(
                        uri = URI.create("file:///recovered/Api.java"),
                        className = className,
                        lineNumber = 1,
                        documentation = Documentation(summary = "Recovered after transient failure"),
                    )
                }

                override suspend fun navigateToMethodSource(
                    classpathUri: URI,
                    className: String,
                    methodName: String,
                ): SourceNavigator.SourceResult = SourceNavigator.SourceResult.BinaryOnly(classpathUri, className, "x")
            }

            val uri = URI.create("jar:file:///demo.jar!/com/example/Api.class")
            val key = SourceDocCacheKey(cache.generation(), "com.example.Api", SourceDocMemberKind.TYPE)

            val first = cache.lookupResult(key) { HoverSourceDocCache.fetchResultFromNavigator(navigator, uri, key) }
            assertEquals(DocLookupOutcome.Hit(null), first)
            assertEquals(0, cache.size(), "Transient BinaryOnly must NOT populate negative cache")

            val second = cache.lookupResult(key) { HoverSourceDocCache.fetchResultFromNavigator(navigator, uri, key) }
            assertEquals("Recovered after transient failure", (second as DocLookupOutcome.Hit).doc?.summary)
            assertEquals(1, cache.size(), "Successful SourceLocation should now be cached")
            assertEquals(2, attempts.get())
        }
    }
}
