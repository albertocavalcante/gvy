// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrustedDirectoryTest {

    private fun requirePosix(path: Path) = assumeTrue(
        path.fileSystem.supportedFileAttributeViews().contains("posix"),
        "POSIX permissions required",
    )

    private fun permissions(path: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    @Test
    fun `creates a missing directory owner-only`(@TempDir root: Path) {
        requirePosix(root)
        val directory = root.resolve("a/b")

        TrustedDirectory.ensure(directory, "Test directory")

        assertEquals("rwx------", permissions(directory))
    }

    @Test
    fun `accepts an existing owner-only directory`(@TempDir root: Path) {
        requirePosix(root)
        val directory = Files.createDirectory(root.resolve("d"), PosixFilePermissions.asFileAttribute(ownerOnly))

        TrustedDirectory.ensure(directory, "Test directory")
    }

    @Test
    fun `refuses a group-writable directory without repairing it`(@TempDir root: Path) {
        requirePosix(root)
        val directory = Files.createDirectory(root.resolve("d"))
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxrwx---"))

        val failure = assertFailsWith<IOException> { TrustedDirectory.ensure(directory, "Test directory") }

        assertTrue(failure.message.orEmpty().startsWith("Test directory is writable by other users"), failure.message)
        assertEquals("rwxrwx---", permissions(directory))
    }

    @Test
    fun `the writable-by-others refusal is actionable and leaves no probe file`(@TempDir root: Path) {
        requirePosix(root)
        val directory = Files.createDirectory(root.resolve("d"))
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxrwxrwx"))

        val failure = assertFailsWith<IOException> { TrustedDirectory.ensure(directory, "Test directory") }

        assertTrue(failure.message.orEmpty().startsWith("Test directory is writable by other users"), failure.message)
        assertTrue(
            failure.message.orEmpty().contains("inspect or remove it, or restrict it with chmod 700"),
            failure.message,
        )
        Files.list(directory).use { assertEquals(0, it.count(), "no probe file may be written") }
    }

    @Test
    fun `permissions are checked before the owner probe is attempted`(@TempDir root: Path) {
        requirePosix(root)
        val directory = Files.createDirectory(root.resolve("d"))
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-xr-xrwx"))
        try {
            assumeTrue(!Files.isWritable(directory), "Running with privileges that ignore directory modes")
            val failure = assertFailsWith<IOException> { TrustedDirectory.ensure(directory, "Test directory") }

            assertTrue(
                failure.message.orEmpty().startsWith("Test directory is writable by other users"),
                failure.message,
            )
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `refuses a directory the current user cannot write with a clear message`(@TempDir root: Path) {
        requirePosix(root)
        val directory = Files.createDirectory(root.resolve("d"))
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"))
        try {
            assumeTrue(!Files.isWritable(directory), "Running with privileges that ignore directory modes")

            val failure = assertFailsWith<IOException> { TrustedDirectory.ensure(directory, "Test directory") }

            assertTrue(
                failure.message.orEmpty().startsWith("Test directory is not writable by the current user"),
                failure.message,
            )
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `isolated home provider refuses a symlinked groovy-lsp and creates nothing in its target`(
        @TempDir home: Path,
    ) {
        val target = Files.createDirectory(home.resolve("elsewhere"))
        try {
            Files.createSymbolicLink(home.resolve(".groovy-lsp"), target)
        } catch (e: UnsupportedOperationException) {
            assumeTrue(false, "Symbolic links unsupported: $e")
        } catch (e: IOException) {
            assumeTrue(false, "Symbolic links unavailable: $e")
        }

        assertNull(IsolatedGradleUserHome.under(home.toString()))
        Files.list(target).use { assertEquals(0, it.count(), "nothing may be created in the link target") }
    }

    @Test
    fun `isolated home provider refuses a world-writable groovy-lsp`(@TempDir home: Path) {
        requirePosix(home)
        val parent = Files.createDirectory(home.resolve(".groovy-lsp"))
        Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwxrwxrwx"))

        assertNull(IsolatedGradleUserHome.under(home.toString()))
        Files.list(parent).use { assertEquals(0, it.count()) }
    }

    @Test
    fun `refuses an other-writable directory`(@TempDir root: Path) {
        requirePosix(root)
        val directory = Files.createDirectory(root.resolve("d"))
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx---rwx"))

        assertFailsWith<IOException> { TrustedDirectory.ensure(directory, "Test directory") }
        assertEquals("rwx---rwx", permissions(directory))
    }

    @Test
    fun `refuses a symlink to a directory`(@TempDir root: Path) {
        val target = Files.createDirectory(root.resolve("target"))
        val link = root.resolve("link")
        try {
            Files.createSymbolicLink(link, target)
        } catch (e: UnsupportedOperationException) {
            assumeTrue(false, "Symbolic links unsupported: $e")
        } catch (e: IOException) {
            assumeTrue(false, "Symbolic links unavailable: $e")
        }

        val failure = assertFailsWith<IOException> { TrustedDirectory.ensure(link, "Test directory") }

        assertTrue(failure.message.orEmpty().startsWith("Test directory is not a real directory"), failure.message)
    }

    @Test
    fun `refuses a regular file`(@TempDir root: Path) {
        val file = Files.createFile(root.resolve("file"))

        assertFailsWith<IOException> { TrustedDirectory.ensure(file, "Test directory") }
    }

    @Test
    fun `isolated home provider returns null for a blank or relative user home`() {
        listOf(null, "", "   ", "relative/home").forEach { home ->
            assertNull(IsolatedGradleUserHome.under(home), "user.home=$home")
        }
        assertTrue(Files.notExists(Path.of("relative/home")), "a relative home must not be created")
    }

    @Test
    fun `isolated home provider creates the directory owner-only under an absolute home`(@TempDir home: Path) {
        requirePosix(home)

        val directory = IsolatedGradleUserHome.under(home.toString())

        assertEquals(home.resolve(".groovy-lsp/gradle-user-home"), directory?.path)
        assertEquals("rwx------", permissions(directory!!.path))
    }

    private val ownerOnly = PosixFilePermissions.fromString("rwx------")
}
