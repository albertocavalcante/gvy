// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.build.ArtifactStamp
import com.github.albertocavalcante.gvy.build.DependencyProvenance
import com.github.albertocavalcante.gvy.build.DependencyRole
import com.github.albertocavalcante.gvy.build.DependencyTarget
import com.github.albertocavalcante.gvy.build.ResolvedArtifactCoordinates
import com.github.albertocavalcante.gvy.build.ResolvedDependencyArtifact
import com.github.albertocavalcante.gvy.build.TargetDependencyEvidence
import com.github.albertocavalcante.gvy.build.TargetDependencySnapshot
import com.github.albertocavalcante.gvy.build.TargetDependencyState
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The re-stamp core reads only what each trigger is allowed to read (#1364). */
class ClasspathRestampTest {
    private val root = Path.of("/workspace").toAbsolutePath()
    private val classes = root.resolve("build/classes")
    private val jarStamp = ArtifactStamp(3, 1_000)
    private val directoryStamp = ArtifactStamp(10, 1_000, 2)

    private fun evidence(artifacts: List<ResolvedDependencyArtifact>) = TargetDependencyEvidence.Scoped(
        listOf(
            TargetDependencySnapshot(
                target = DependencyTarget(URI.create("test:main"), root, "main"),
                role = DependencyRole.COMPILE,
                provenance = DependencyProvenance("test", 1),
                state = TargetDependencyState.COMPLETE,
                artifacts = artifacts,
                sourceRoots = listOf(root.resolve("src/main/groovy")),
            ),
        ),
    )

    private fun jars(count: Int) =
        (0 until count).map { ResolvedDependencyArtifact(root.resolve("lib/$it.jar"), stamp = jarStamp) }

    private val directory = ResolvedDependencyArtifact(classes, stamp = directoryStamp)

    @Test
    fun `a tick over 500 jars does 500 stats and no directory walk`() {
        var stats = 0
        val statted = mutableListOf<Path>()
        val evidence = evidence(jars(JARS) + directory)

        val refreshed = ClasspathRestamp.restampFiles(evidence) { path ->
            stats++
            statted.add(path)
            EntryStat.File(if (path.endsWith("7.jar")) ArtifactStamp(4, 2_000) else jarStamp)
        }

        assertEquals(JARS, stats, "one stat per jar, none for the directory")
        assertEquals(false, classes in statted, "a directory entry is never stat'ed or walked on the tick")
        val changed = assertNotNull(refreshed, "the replaced jar must be noticed").snapshots.single().artifacts
        assertEquals(ArtifactStamp(4, 2_000), changed.single { it.path.endsWith("7.jar") }.stamp)
        assertEquals(directoryStamp, changed.single { it.path == classes }.stamp, "the directory is left alone")
    }

    @Test
    fun `a jar seen in several targets is stat'ed once`() {
        val shared = jars(1)
        val evidence = TargetDependencyEvidence.Scoped(evidence(shared).snapshots + evidence(shared).snapshots)
        var stats = 0

        ClasspathRestamp.restampFiles(evidence) {
            stats++
            EntryStat.File(jarStamp)
        }

        assertEquals(1, stats)
    }

    @Test
    fun `a tick that finds nothing changed publishes nothing`() {
        assertNull(ClasspathRestamp.restampFiles(evidence(jars(2))) { EntryStat.File(jarStamp) })
    }

    @Test
    fun `a jar that disappeared loses its stamp`() {
        val refreshed = ClasspathRestamp.restampFiles(evidence(jars(1))) { EntryStat.Missing }

        assertNull(assertNotNull(refreshed).snapshots.single().artifacts.single().stamp)
    }

    @Test
    fun `an event under a class directory selects that directory alone, without I-O`() {
        val evidence = evidence(jars(1) + directory)

        val underClasses = listOf(classes.resolve("p/A.class"))
        assertEquals(setOf(classes), ClasspathRestamp.directoriesContaining(evidence, underClasses))
        assertEquals(emptySet(), ClasspathRestamp.directoriesContaining(evidence, listOf(root.resolve("src/A.groovy"))))
    }

    @Test
    fun `an event re-walks only the directories it selected`() {
        val other = ResolvedDependencyArtifact(root.resolve("other/classes"), stamp = directoryStamp)
        val walked = mutableListOf<Path>()

        val refreshed = ClasspathRestamp.restampDirectories(evidence(listOf(directory, other)), setOf(classes)) {
            walked.add(it)
            ArtifactStamp(12, 2_000, 3)
        }

        assertEquals(listOf(classes), walked)
        val artifacts = assertNotNull(refreshed).snapshots.single().artifacts
        assertEquals(ArtifactStamp(12, 2_000, 3), artifacts.single { it.path == classes }.stamp)
        assertEquals(directoryStamp, artifacts.single { it.path == other.path }.stamp)
    }

    @Test
    fun `failed directory walk invalidates the stamp and later watcher events retry it`() {
        val original = evidence(listOf(directory))
        val changedPaths = listOf(classes.resolve("p/A.class"))
        val failed = assertNotNull(ClasspathRestamp.restampDirectories(original, setOf(classes)) { null })

        assertNull(failed.snapshots.single().artifacts.single().stamp, "the missing stamp must invalidate old keys")
        assertEquals(setOf(classes), ClasspathRestamp.directoriesContaining(failed, changedPaths))
        assertNull(ClasspathRestamp.restampFiles(failed) { error("directory must not be stat'ed on a tick") })
        assertNull(ClasspathRestamp.restampDirectories(failed, setOf(classes)) { null })

        val recoveredStamp = ArtifactStamp(20, 2_000, 3)
        val recovered = assertNotNull(ClasspathRestamp.restampDirectories(failed, setOf(classes)) { recoveredStamp })

        assertEquals(recoveredStamp, recovered.snapshots.single().artifacts.single().stamp)
    }

    @Test
    fun `a failed walk is attempted once even when the directory belongs to several targets`() {
        val original = TargetDependencyEvidence.Scoped(
            evidence(listOf(directory)).snapshots + evidence(listOf(directory)).snapshots,
        )
        var walks = 0

        val failed = assertNotNull(
            ClasspathRestamp.restampDirectories(original, setOf(classes)) {
                walks++
                null
            },
        )

        assertEquals(1, walks)
        assertEquals(setOf(classes), ClasspathRestamp.directoriesContaining(failed, listOf(classes)))
        failed.snapshots.forEach { assertNull(it.artifacts.single().stamp) }
    }

    @Test
    fun `a recovered entry that is now a file moves to tick tracking`() {
        val original = evidence(listOf(directory))
        val failed = assertNotNull(ClasspathRestamp.restampDirectories(original, setOf(classes)) { null })
        val recovered = assertNotNull(ClasspathRestamp.restampDirectories(failed, setOf(classes)) { jarStamp })

        assertEquals(emptySet(), ClasspathRestamp.directoriesContaining(recovered, listOf(classes)))
        val statted = mutableListOf<Path>()
        assertNull(
            ClasspathRestamp.restampFiles(recovered) {
                statted.add(it)
                EntryStat.File(jarStamp)
            },
        )
        assertEquals(listOf(classes), statted)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `file and directory restamps preserve scoped flags and target source membership`(directoryEvent: Boolean) {
        val jar = jars(1).single().copy(coordinates = ResolvedArtifactCoordinates("example", "dependency", "1.0"))
        val memberships = listOf(listOf(root.resolve("src/main/groovy/Main.groovy")), emptyList(), null)
        val snapshots = memberships.mapIndexed { index, sourceFiles ->
            TargetDependencySnapshot(
                target = DependencyTarget(URI.create("test:set$index"), root, "set$index", "configuration$index"),
                role = if (index == 0) DependencyRole.COMPILE else DependencyRole.TEST_RUNTIME,
                provenance = DependencyProvenance("producer$index", index.toLong()),
                state = TargetDependencyState.COMPLETE,
                artifacts = listOf(jar, directory),
                sourceRoots = listOf(root.resolve("src/set$index/groovy")),
                sourceFiles = sourceFiles,
            )
        }
        val original = TargetDependencyEvidence.Scoped(
            snapshots,
            useTargetClasspaths = false,
            enumerationComplete = true,
        )
        val nextJarStamp = ArtifactStamp(4, 2_000)
        val nextDirectoryStamp = ArtifactStamp(12, 2_000, 3)

        val refreshed = assertNotNull(
            if (directoryEvent) {
                ClasspathRestamp.restampDirectories(original, setOf(classes)) { nextDirectoryStamp }
            } else {
                ClasspathRestamp.restampFiles(original) { EntryStat.File(nextJarStamp) }
            },
        )

        assertEquals(original.useTargetClasspaths, refreshed.useTargetClasspaths)
        assertEquals(original.enumerationComplete, refreshed.enumerationComplete)
        assertEquals(snapshots.size, refreshed.snapshots.size)
        val expectedArtifacts = if (directoryEvent) {
            listOf(jar, directory.copy(stamp = nextDirectoryStamp))
        } else {
            listOf(jar.copy(stamp = nextJarStamp), directory)
        }
        snapshots.zip(refreshed.snapshots).forEach { (before, after) ->
            assertEquals(before.target, after.target)
            assertEquals(before.role, after.role)
            assertEquals(before.provenance, after.provenance)
            assertEquals(before.state, after.state)
            assertEquals(before.sourceRoots, after.sourceRoots)
            assertEquals(before.sourceFiles, after.sourceFiles)
            assertEquals(expectedArtifacts, after.artifacts)
        }
    }

    private companion object {
        const val JARS = 500
    }
}
