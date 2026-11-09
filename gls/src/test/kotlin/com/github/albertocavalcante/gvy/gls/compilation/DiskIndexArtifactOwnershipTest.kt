package com.github.albertocavalcante.gvy.gls.compilation

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DiskIndexArtifactOwnershipTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `workspace disk refresh cannot remove semantic facts after a closed observation is overtaken`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        Files.delete(fixture.path)
        val documents = fixture.documents
        val newer = "class Example { String currentMember }"
        var armed = true
        var gaps = 0
        var newerPublication: Deferred<CompilationResult>? = null
        var expected: ArtifactOwnershipFixture.PublishedArtifacts? = null
        mockkObject(documents)
        try {
            every { documents.get(fixture.uri) } answers {
                val observed: String? = callOriginal()
                if (armed && observed == null) {
                    armed = false
                    gaps++
                    documents.put(fixture.uri, newer, 1)
                    newerPublication = async(start = CoroutineStart.UNDISPATCHED) {
                        fixture.service.compile(fixture.uri, newer)
                    }
                    assertTrue(assertNotNull(newerPublication).isCompleted)
                    expected = fixture.assertPublished(newer, "currentMember")
                }
                observed
            }

            fixture.service.refreshSemanticFromDisk(listOf(fixture.uri))

            assertEquals(1, gaps)
            assertNotNull(newerPublication).await()
            fixture.assertSamePublication(assertNotNull(expected))
            fixture.assertPublished(newer, "currentMember")
        } finally {
            unmockkObject(documents)
        }
    }

    @Test
    fun `a disk index cannot store after its closed-buffer check is overtaken by an open publication`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val documents = fixture.documents
        val newer = "class Example { String currentMember }"
        var armed = false
        var gaps = 0
        var newerPublication: Deferred<CompilationResult>? = null
        var expected: ArtifactOwnershipFixture.PublishedArtifacts? = null
        fixture.afterParse = { _, _ -> armed = true }
        mockkObject(documents)
        try {
            every { documents.get(fixture.uri) } answers {
                val observed: String? = callOriginal()
                if (armed && observed == null) {
                    armed = false
                    gaps++
                    documents.put(fixture.uri, newer, 1)
                    newerPublication = async(start = CoroutineStart.UNDISPATCHED) {
                        fixture.service.compile(fixture.uri, newer)
                    }
                    assertTrue(assertNotNull(newerPublication).isCompleted)
                    expected = fixture.assertPublished(newer, "currentMember")
                }
                observed
            }

            fixture.service.symbolIndexingService.indexFile(fixture.uri)

            assertEquals(1, fixture.parseHookHits)
            assertEquals(1, gaps)
            assertNotNull(newerPublication).await()
            fixture.assertSamePublication(assertNotNull(expected))
            fixture.assertPublished(newer, "currentMember")
        } finally {
            unmockkObject(documents)
        }
        documents.remove(fixture.uri)
        fixture.service.compile(fixture.uri, fixture.content)
        fixture.assertPublished(fixture.content)
    }

    @Test
    fun `a missing-file observation cannot remove an index published by a newly opened buffer`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        Files.delete(fixture.path)
        val documents = fixture.documents
        val newer = "class Example { String currentMember }"
        var armed = true
        var gaps = 0
        var newerPublication: Deferred<CompilationResult>? = null
        var expected: ArtifactOwnershipFixture.PublishedArtifacts? = null
        mockkObject(documents)
        try {
            every { documents.get(fixture.uri) } answers {
                val observed: String? = callOriginal()
                if (armed && observed == null) {
                    armed = false
                    gaps++
                    documents.put(fixture.uri, newer, 1)
                    newerPublication = async(start = CoroutineStart.UNDISPATCHED) {
                        fixture.service.compile(fixture.uri, newer)
                    }
                    assertTrue(assertNotNull(newerPublication).isCompleted)
                    expected = fixture.assertPublished(newer, "currentMember")
                }
                observed
            }

            fixture.service.symbolIndexingService.indexFile(fixture.uri)

            assertEquals(1, gaps)
            assertNotNull(newerPublication).await()
            fixture.assertSamePublication(assertNotNull(expected))
            fixture.assertPublished(newer, "currentMember")
        } finally {
            unmockkObject(documents)
        }
        Files.writeString(fixture.path, fixture.content)
        documents.remove(fixture.uri)
        fixture.service.compile(fixture.uri, fixture.content)
        fixture.assertPublished(fixture.content)
    }
}
