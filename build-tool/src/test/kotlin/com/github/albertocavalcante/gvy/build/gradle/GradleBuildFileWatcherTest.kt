// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import com.github.albertocavalcante.gvy.build.BuildInputFence
import com.github.albertocavalcante.gvy.build.KnownBuildInputs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

@Timeout(10)
class GradleBuildFileWatcherTest {
    @TempDir
    lateinit var tempDir: Path

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val events = CopyOnWriteArrayList<Path>()
    private val changed = CountDownLatch(1)
    private val watcher = GradleBuildFileWatcher(scope, {
        events.add(it)
        changed.countDown()
    }, debounceDelayMs = 0)

    @AfterEach
    fun cleanup() {
        watcher.stopWatching()
        scope.cancel()
    }

    @ParameterizedTest
    @ValueSource(strings = ["build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts"])
    fun `detects creation of supported Gradle files`(filename: String) {
        watcher.startWatching(tempDir)
        assertTrue(watcher.isWatching())

        tempDir.resolve(filename).writeText("// created")

        assertChange()
    }

    @Test
    fun `detects modification of an existing Kotlin build file`() {
        val file = tempDir.resolve("build.gradle.kts")
        file.writeText("// initial")
        watcher.startWatching(tempDir)

        file.writeText("// modified")

        assertChange()
    }

    @Test
    fun `detects successive writes without assuming native event cardinality`() {
        watcher.startWatching(tempDir)
        val file = tempDir.resolve("build.gradle")
        repeat(5) { file.writeText("// change $it") }

        assertChange()
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["gradle.properties", "gradle/libs.versions.toml", "gradle/wrapper/gradle-wrapper.properties"],
    )
    fun `client reports changes to known root Gradle inputs`(relativePath: String) {
        watcher.startWatching(tempDir)

        watcher.onFileChanged(tempDir.resolve(relativePath))

        assertChange()
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["gradle.properties", "gradle/libs.versions.toml", "gradle/wrapper/gradle-wrapper.properties"],
    )
    fun `native watcher reports changes to known root Gradle inputs`(relativePath: String) {
        val file = tempDir.resolve(relativePath)
        file.parent.createDirectories()
        watcher.startWatching(tempDir)

        file.writeText("# changed")

        assertChange()
    }

    @Test
    fun `native watcher reports deletion of Gradle properties`() {
        val file = tempDir.resolve("gradle.properties")
        file.writeText("example=true")
        watcher.startWatching(tempDir)

        file.deleteExisting()

        assertChange()
    }

    @Test
    fun `native watcher reports atomic replacement of Gradle properties`() {
        val file = tempDir.resolve("gradle.properties")
        val replacement = tempDir.resolve("gradle.properties.tmp")
        file.writeText("example=before")
        replacement.writeText("example=after")
        watcher.startWatching(tempDir)

        Files.move(replacement, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)

        assertChange()
    }

    @Test
    fun `client reports Gradle properties when native registration fails`() {
        val missingRoot = tempDir.resolve("missing")
        watcher.startWatching(missingRoot)

        watcher.onFileChanged(missingRoot.resolve("gradle.properties"))

        assertTrue(changed.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(missingRoot), events)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `duplicate client changes coalesce and source changes do not refresh`() {
        val scheduler = TestCoroutineScheduler()
        val actual = mutableListOf<Path>()
        val subject = GradleBuildFileWatcher(
            scope,
            onBuildFileChanged = { actual.add(it) },
            debounceDelayMs = 100,
            dispatcher = StandardTestDispatcher(scheduler),
        )
        try {
            subject.startWatching(tempDir)
            subject.onFileChanged(tempDir.resolve("gradle.properties"))
            subject.onFileChanged(tempDir.resolve("gradle/libs.versions.toml"))
            subject.onFileChanged(tempDir.resolve("src/Main.groovy"))

            scheduler.advanceUntilIdle()

            assertEquals(listOf(tempDir), actual)
        } finally {
            subject.stopWatching()
        }
    }

    @Test
    fun `known nested project inputs trigger refresh but unknown projects do not`() {
        val nested = tempDir.resolve("nested")
        nested.createDirectories()
        val fence = BuildInputFence()
        fence.advance(1)
        watcher.startWatching(tempDir)
        watcher.updateKnownInputs(KnownBuildInputs(listOf(nested), emptyList()), fence, 1)
        watcher.onFileChanged(tempDir.resolve("unknown/gradle.properties"))
        assertFalse(changed.await(150, TimeUnit.MILLISECONDS))
        watcher.onFileChanged(nested.resolve("gradle.properties"))
        assertChange()
    }

    @Test
    fun `older model cannot replace known inputs after generation advances`() {
        val old = tempDir.resolve("old")
        val current = tempDir.resolve("current")
        val fence = BuildInputFence()
        fence.advance(1)
        watcher.startWatching(tempDir)
        watcher.updateKnownInputs(KnownBuildInputs(listOf(current), emptyList()), fence, 1)
        fence.advance(2)
        watcher.updateKnownInputs(KnownBuildInputs(listOf(old), emptyList()), fence, 1)
        watcher.onFileChanged(old.resolve("gradle.properties"))
        assertFalse(changed.await(150, TimeUnit.MILLISECONDS))
        watcher.onFileChanged(current.resolve("gradle.properties"))
        assertChange()
    }

    @Test
    fun `native watcher detects a discovered custom build script`() {
        val nested = tempDir.resolve("nested").createDirectories()
        val script = nested.resolve("custom-build.gradle.kts")
        val fence = BuildInputFence()
        fence.advance(1)
        watcher.startWatching(tempDir)
        watcher.updateKnownInputs(KnownBuildInputs(listOf(nested), listOf(script)), fence, 1)
        script.writeText("// changed")
        assertChange()
    }

    @Test
    fun `client events for removed model inputs are ignored`() {
        val nested = tempDir.resolve("nested")
        val fence = BuildInputFence()
        fence.advance(1)
        watcher.startWatching(tempDir)
        watcher.updateKnownInputs(KnownBuildInputs(listOf(nested), emptyList()), fence, 1)
        fence.advance(2)
        watcher.updateKnownInputs(KnownBuildInputs.EMPTY, fence, 2)
        watcher.onFileChanged(nested.resolve("gradle.properties"))
        assertFalse(changed.await(150, TimeUnit.MILLISECONDS))
        watcher.onFileChanged(tempDir.resolve("gradle.properties"))
        assertChange()
    }

    @Test
    fun `newly created root input directories trigger recovery`() {
        watcher.startWatching(tempDir)
        val directory = tempDir.resolve("gradle/wrapper")
        directory.createDirectories()
        directory.resolve("gradle-wrapper.properties").writeText("distributionUrl=test")
        assertChange()
    }

    @Test
    fun `lexically known symlinked project remains watched even when its target is outside root`() {
        val root = tempDir.resolve("workspace").createDirectories()
        val external = tempDir.resolve("external").createDirectories()
        val linked = root.resolve("linked")
        try {
            Files.createSymbolicLink(linked, external)
        } catch (failure: java.io.IOException) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symbolic links unavailable: ${failure.message}")
            return
        } catch (failure: UnsupportedOperationException) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symbolic links unsupported: ${failure.message}")
            return
        } catch (failure: SecurityException) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symbolic links denied: ${failure.message}")
            return
        }
        assertEquals(external.toRealPath(), linked.toRealPath())
        val changedRoot = java.util.concurrent.CompletableFuture<Path>()
        val subject = GradleBuildFileWatcher(scope, { changedRoot.complete(it) }, debounceDelayMs = 0)
        val fence = BuildInputFence()
        try {
            fence.advance(1)
            subject.startWatching(root)
            subject.updateKnownInputs(KnownBuildInputs(listOf(linked), emptyList()), fence, 1)
            subject.onFileChanged(linked.resolve("gradle.properties"))
            assertEquals(root, changedRoot.get(5, TimeUnit.SECONDS))
        } finally {
            subject.stopWatching()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["settings.gradle", "custom.gradle.kts"])
    fun `native events fan out through a shared root and symlink watch key`(fileName: String) {
        val alias = tempDir.resolve("linked")
        try {
            Files.createSymbolicLink(alias, tempDir)
        } catch (failure: java.io.IOException) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symbolic links unavailable: ${failure.message}")
            return
        } catch (failure: UnsupportedOperationException) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symbolic links unsupported: ${failure.message}")
            return
        } catch (failure: SecurityException) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symbolic links denied: ${failure.message}")
            return
        }
        val fence = BuildInputFence()
        fence.advance(1)
        watcher.startWatching(tempDir)
        watcher.updateKnownInputs(
            KnownBuildInputs(listOf(alias), listOf(alias.resolve("custom.gradle.kts"))),
            fence,
            1,
        )
        tempDir.resolve(fileName).writeText("// changed")
        assertChange()
    }

    @Test
    fun `ignores unrelated files while retaining a live positive control`() {
        watcher.startWatching(tempDir)
        tempDir.resolve("README.md").writeText("# unrelated")

        assertFalse(changed.await(2, TimeUnit.SECONDS), "An unrelated file must not trigger a callback")
        tempDir.resolve("build.gradle").writeText("// positive control")
        assertChange()
    }

    private fun assertChange() {
        assertTrue(changed.await(5, TimeUnit.SECONDS), "Expected a real Gradle file callback")
        assertTrue(events.isNotEmpty())
        assertTrue(events.all { it == tempDir })
    }
}
