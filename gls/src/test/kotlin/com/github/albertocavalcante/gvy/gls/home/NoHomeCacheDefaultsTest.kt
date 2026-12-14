// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.home

import com.github.albertocavalcante.gvy.build.GroovyLspHome
import com.github.albertocavalcante.gvy.common.home.ProcessHome
import com.github.albertocavalcante.gvy.gls.sources.JdkSourceResolver
import com.github.albertocavalcante.gvy.gls.sources.SourceJarExtractor
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class NoHomeCacheDefaultsTest {
    private var saved: String? = null

    @BeforeTest
    fun noHome() {
        saved = System.getProperty("user.home")
        System.setProperty("user.home", "?")
        ProcessHome.install(homeEnvironment = null)
    }

    @AfterTest
    fun restore() {
        saved?.let { System.setProperty("user.home", it) } ?: System.clearProperty("user.home")
    }

    private fun defaults(): List<Path> = listOf(
        SourceJarExtractor.getDefaultExtractionDir(),
        JdkSourceResolver.getDefaultJdkSourceDir(),
        GroovyLspHome.cacheDirectory(ProcessHome.cacheBase()).resolve("sources"),
    )

    @Test
    fun `defaults are absolute and outside the working directory and shared temp paths`() {
        val cwd = Path.of("").toAbsolutePath()
        val tmp = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath()
        for (path in defaults()) {
            assertTrue(path.isAbsolute, "$path")
            assertFalse(path.startsWith(cwd), "$path is under the working directory")
            assertFalse(path.startsWith(tmp.resolve(".gls")), "$path")
            assertFalse(path.startsWith(tmp.resolve(".groovy-lsp")), "$path")
            assertNotEquals(tmp, path.parent)
        }
    }

    @Test
    fun `defaults share one private base that is stable across calls`() {
        val base = ProcessHome.cacheBase()
        assertEquals(base, ProcessHome.cacheBase())
        assertTrue(defaults().all { it.startsWith(base) })
        assertTrue(Files.isDirectory(base))
        if ("posix" in base.fileSystem.supportedFileAttributeViews()) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(base)))
        }
    }
}
