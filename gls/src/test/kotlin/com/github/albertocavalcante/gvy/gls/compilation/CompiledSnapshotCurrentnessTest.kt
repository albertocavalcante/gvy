package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompiledSnapshotCurrentnessTest {
    private val uri = URI.create("file:///snapshot/Money.groovy")
    private val original = "class Money { String currency }"

    @Test
    fun `capture refuses a cached parse of the previous buffer text`(): Unit = runBlocking {
        val documents = DocumentProvider()
        val service = GroovyCompilationService(documentProvider = documents)
        documents.put(uri, original, 1)
        assertTrue(service.compile(uri, original).isSuccess)
        assertNotNull(service.getCompiledSnapshot(uri))

        documents.update(uri, "class Money { int currency }", 2)

        assertNull(service.getCompiledSnapshot(uri))
    }

    @Test
    fun `unmanaged source capture retains a matching compiled parse`(): Unit = runBlocking {
        val service = GroovyCompilationService()
        assertTrue(service.compile(uri, original).isSuccess)

        assertNotNull(service.getCompiledSnapshot(uri))
    }
}
