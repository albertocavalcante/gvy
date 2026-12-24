// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.version

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TargetVersionResolverTest {
    @TempDir
    lateinit var root: Path

    private val pipeline = URI.create("file:///w/Jenkinsfile")
    private val other = URI.create("file:///w/src/A.groovy")
    private val outside = URI.create("file:///elsewhere/B.groovy")

    private fun info(raw: String, source: GroovyVersionSource) =
        GroovyVersionInfo(requireNotNull(GroovyVersion.parse(raw)), source)

    private fun resolver(selection: GroovyVersionInfo?) = TargetVersionResolver(
        { selection },
        isJenkinsFile = { it == pipeline },
        inWorkspace = { it != outside },
    )

    @Test
    fun `an override wins, even for a Jenkins file`() {
        val resolver = resolver(info("5.0.0", GroovyVersionSource.OVERRIDE))

        assertEquals(TargetOrigin.OVERRIDE, resolver.forFile(pipeline)?.origin)
        assertTrue(resolver.forFile(pipeline)?.jenkinsFile == true)
        assertEquals("5.0.0", resolver.forFile(other)?.display)
    }

    @Test
    fun `a Jenkins file targets 2_4_21 over the workspace dependency`() {
        val target = resolver(info("4.0.33", GroovyVersionSource.DEPENDENCY)).forFile(pipeline)

        assertEquals("2.4.21", target?.display)
        assertEquals(TargetOrigin.JENKINS, target?.origin)
    }

    @Test
    fun `a Jenkins file has a target even when nothing else is known`() {
        assertEquals(TargetOrigin.JENKINS, resolver(null).forFile(pipeline)?.origin)
        assertEquals(
            TargetOrigin.JENKINS,
            resolver(info("4.0.33", GroovyVersionSource.RUNTIME)).forFile(pipeline)?.origin,
        )
    }

    @Test
    fun `other files take the dependency version`() {
        val target = resolver(info("3.0.25", GroovyVersionSource.DEPENDENCY)).forFile(other)

        assertEquals("3.0.25", target?.display)
        assertEquals(TargetOrigin.DEPENDENCY, target?.origin)
    }

    @Test
    fun `the runtime fallback is not a target`() {
        assertNull(resolver(info("4.0.33", GroovyVersionSource.RUNTIME)).forFile(other))
        assertNull(resolver(null).forFile(other))
    }

    @Test
    fun `Gradle scripts have no target, not even with an override`() {
        val dependency = resolver(info("3.0.25", GroovyVersionSource.DEPENDENCY))
        val override = resolver(info("2.5.0", GroovyVersionSource.OVERRIDE))

        listOf(
            "build.gradle",
            "settings.gradle",
            "init.gradle",
            "build.gradle.kts",
            "init.d/x.gradle",
        ).forEach { name ->
            val uri = URI.create("file:///w/$name")
            assertNull(dependency.forFile(uri), name)
            assertNull(override.forFile(uri), name)
        }
    }

    @Test
    fun `a file outside the workspace has no target unless an override applies`() {
        assertNull(resolver(info("3.0.25", GroovyVersionSource.DEPENDENCY)).forFile(outside))
        assertEquals("2.5.0", resolver(info("2.5.0", GroovyVersionSource.OVERRIDE)).forFile(outside)?.display)
    }

    private fun library(vararg files: String) = files.forEach {
        Files.createDirectories(root.resolve(it).parent)
        Files.writeString(root.resolve(it), "")
    }

    private fun isLibrary(file: String) = isSharedLibrarySource(root.resolve(file).toUri(), listOf(root))

    @Test
    fun `src of a library with vars groovy files is a library source`() {
        library("vars/build.groovy", "src/org/acme/Util.groovy")

        assertTrue(isLibrary("src/org/acme/Util.groovy"))
    }

    @Test
    fun `a vars directory without groovy files does not make a library`() {
        library("vars/main.yml", "src/main/groovy/App.groovy")

        assertFalse(isLibrary("src/main/groovy/App.groovy"))
    }

    @Test
    fun `build tool source sets are not library sources when a build file sits beside src`() {
        library("vars/build.groovy", "build.gradle", "src/main/groovy/App.groovy", "src/test/groovy/AppTest.groovy")

        assertFalse(isLibrary("src/main/groovy/App.groovy"))
        assertFalse(isLibrary("src/test/groovy/AppTest.groovy"))
        library("src/org/acme/Util.groovy")
        assertTrue(isLibrary("src/org/acme/Util.groovy"))
    }

    @Test
    fun `the search stops at the workspace root`() {
        val workspace = root.resolve("ws")
        library("vars/build.groovy", "ws/src/org/Util.groovy")

        assertFalse(isSharedLibrarySource(workspace.resolve("src/org/Util.groovy").toUri(), listOf(workspace)))
    }
}
