// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.common.home

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ProcessHomeTest {
    @TempDir
    lateinit var dir: Path

    private var saved: String? = null

    @BeforeEach
    fun save() {
        saved = System.getProperty("user.home")
    }

    @AfterEach
    fun restore() {
        val previous = saved
        if (previous != null) System.setProperty("user.home", previous) else System.clearProperty("user.home")
    }

    private val root: Path get() = Path.of("").toAbsolutePath().root

    @Test
    fun `unusable user home falls through to HOME`() {
        val home = dir.resolve("a")
        val unusable = listOf(
            "?",
            root.toString(),
            "$root.",
            "$root..",
            "home/x",
            ".",
            "",
            "   ",
            null,
            "bad\u0000path",
        )
        for (value in unusable) {
            assertEquals(home, ProcessHome.resolve(value, home.toString()), "user.home=$value")
        }
    }

    @Test
    fun `unusable HOME yields no home`() {
        val unusable = listOf("rel/home", "", "  ", root.toString(), "$root.", "$root..", null, "?", "bad\u0000path")
        for (value in unusable) {
            assertNull(ProcessHome.resolve("?", value), "HOME=$value")
        }
    }

    @Test
    fun `valid user home wins over HOME`() {
        assertEquals(dir.resolve("b"), ProcessHome.resolve(dir.resolve("b").toString(), dir.resolve("a").toString()))
    }

    @Test
    fun `install sets the property to the resolved home`() {
        System.setProperty("user.home", "?")
        val home = dir.resolve("a")
        assertEquals(home, ProcessHome.install(home.toString()) { error("no private home needed") })
        assertEquals(home.toString(), System.getProperty("user.home"))
    }

    @Test
    fun `install without a home uses one private absolute directory`() {
        System.setProperty("user.home", "?")
        val home = ProcessHome.install(null)
        assertTrue(home != null && home.isAbsolute)
        assertEquals(home.toString(), System.getProperty("user.home"))
        assertTrue(Files.isDirectory(home))
        assertTrue(home.fileName.toString().startsWith("gvy-no-home-"))
        assertNotEquals(Path.of(System.getProperty("java.io.tmpdir")).resolve(".gls"), home)
        if ("posix" in home.fileSystem.supportedFileAttributeViews()) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(home)))
        }
        Files.deleteIfExists(home)
    }

    @Test
    fun `install clears the property when no private home can be created`() {
        System.setProperty("user.home", "?")
        assertNull(ProcessHome.install(null) { throw IOException("read-only") })
        assertFalse(System.getProperties().containsKey("user.home"))
    }
}
