// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.common.io

import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConfinedFilesTest {

    @Test
    fun `resolveConfined resolves valid relative and child paths inside root`(@TempDir tempDir: Path) {
        val root = Files.createDirectories(tempDir.resolve("workspace"))
        val nested = Files.createDirectories(root.resolve("a/b"))
        val file = Files.writeString(nested.resolve("hello.txt"), "hi")
        val canonicalFile = file.toRealPath()

        assertEquals(canonicalFile, ConfinedFiles.resolveConfined(root, Path.of("a/b/hello.txt")))
        assertEquals(canonicalFile, ConfinedFiles.resolveConfined(root, "a/b/hello.txt"))
        assertEquals(canonicalFile, ConfinedFiles.resolveConfined(root, file))
        assertEquals(canonicalFile, ConfinedFiles.resolveConfined(root, canonicalFile))
        assertEquals(canonicalFile, ConfinedFiles.resolveConfined(root, Path.of("a/sub/../b/hello.txt")))

        // Non-existent descendant under a valid existing directory still resolves.
        val future = ConfinedFiles.resolveConfined(root, Path.of("a/b/future.txt"))
        assertEquals(root.toRealPath().resolve("a/b/future.txt"), future)
    }

    @Test
    fun `resolveConfined rejects escaping, empty, root-equal, and Windows-stripped paths`(@TempDir tempDir: Path) {
        val root = Files.createDirectories(tempDir.resolve("workspace"))
        val outside = Files.writeString(tempDir.resolve("outside.txt"), "secret")

        assertNull(ConfinedFiles.resolveConfined(root, ""))
        assertNull(ConfinedFiles.resolveConfined(root, "."))
        assertNull(ConfinedFiles.resolveConfined(root, root))
        assertNull(ConfinedFiles.resolveConfined(root, Path.of("a/..")))
        assertNull(ConfinedFiles.resolveConfined(root, Path.of("../outside.txt")))
        assertNull(ConfinedFiles.resolveConfined(root, Path.of("a/../../outside.txt")))
        assertNull(ConfinedFiles.resolveConfined(root, Path.of("../workspace/inside.txt")))
        assertNull(ConfinedFiles.resolveConfined(root, outside))
        assertNull(ConfinedFiles.resolveConfined(root, "..."))
        assertNull(ConfinedFiles.resolveConfined(root, "a/name. "))
        assertNull(ConfinedFiles.resolveConfined(tempDir.resolve("missing-root"), Path.of("a.txt")))
    }

    @Test
    fun `resolveConfined rejects direct, dangling, and intermediate symbolic links`(@TempDir tempDir: Path) {
        val root = Files.createDirectories(tempDir.resolve("workspace"))
        val outsideDir = Files.createDirectories(tempDir.resolve("outside-dir"))
        val outsideFile = Files.writeString(outsideDir.resolve("secret.txt"), "secret")
        val insideFile = Files.writeString(root.resolve("inside.txt"), "ok")

        val externalLink = root.resolve("external-link.txt")
        assumeSymlink(externalLink, outsideFile)
        val internalLink = root.resolve("internal-link.txt")
        assumeSymlink(internalLink, insideFile)
        val danglingLink = root.resolve("dangling.txt")
        assumeSymlink(danglingLink, tempDir.resolve("does-not-exist.txt"))
        val dirLink = root.resolve("linked-dir")
        assumeSymlink(dirLink, outsideDir)

        assertNull(ConfinedFiles.resolveConfined(root, externalLink))
        assertNull(ConfinedFiles.resolveConfined(root, internalLink))
        assertNull(ConfinedFiles.resolveConfined(root, danglingLink))
        assertNull(ConfinedFiles.resolveConfined(root, Path.of("linked-dir/secret.txt")))
        assertNull(ConfinedFiles.resolveConfined(root, Path.of("linked-dir/../inside.txt")))
    }

    @Test
    fun `isConfinedRegularFile and isConfinedDirectory distinguish regular files, dirs, and symlinks`(
        @TempDir tempDir: Path,
    ) {
        val root = Files.createDirectories(tempDir.resolve("workspace"))
        val subDir = Files.createDirectories(root.resolve("sub"))
        val regularFile = Files.writeString(subDir.resolve("data.txt"), "ok")
        val outsideFile = Files.writeString(tempDir.resolve("outside.txt"), "secret")
        val symlinkFile = root.resolve("link.txt")
        assumeSymlink(symlinkFile, outsideFile)
        val symlinkDir = root.resolve("link-dir")
        assumeSymlink(symlinkDir, tempDir)

        assertTrue(ConfinedFiles.isConfinedRegularFile(root, regularFile))
        assertFalse(ConfinedFiles.isConfinedRegularFile(root, subDir))
        assertFalse(ConfinedFiles.isConfinedRegularFile(root, symlinkFile))
        assertFalse(ConfinedFiles.isConfinedRegularFile(root, outsideFile))
        assertFalse(ConfinedFiles.isConfinedRegularFile(root, root.resolve("missing.txt")))

        assertTrue(ConfinedFiles.isConfinedDirectory(root, subDir))
        assertFalse(ConfinedFiles.isConfinedDirectory(root, regularFile))
        assertFalse(ConfinedFiles.isConfinedDirectory(root, symlinkDir))
        assertFalse(ConfinedFiles.isConfinedDirectory(root, root.resolve("missing-dir")))
    }

    @Test
    fun `readBoundedBytes and readBoundedUtf8 handle exact limits, oversized files, and non-regular paths`(
        @TempDir tempDir: Path,
    ) {
        val exactFile = Files.write(tempDir.resolve("exact.txt"), "hello".toByteArray(Charsets.UTF_8))
        val emptyFile = Files.write(tempDir.resolve("empty.txt"), ByteArray(0))
        val symlink = tempDir.resolve("link.txt")
        assumeSymlink(symlink, exactFile)

        assertContentEquals("hello".toByteArray(Charsets.UTF_8), ConfinedFiles.readBoundedBytes(exactFile, 5L))
        assertEquals("hello", ConfinedFiles.readBoundedUtf8(exactFile, 5L))
        assertEquals("hello", ConfinedFiles.readBoundedUtf8(exactFile, 10L))
        assertNull(ConfinedFiles.readBoundedBytes(exactFile, 4L))
        assertNull(ConfinedFiles.readBoundedUtf8(exactFile, 4L))

        assertEquals("", ConfinedFiles.readBoundedUtf8(emptyFile, 0L))
        assertNull(ConfinedFiles.readBoundedBytes(exactFile, 0L))

        assertNull(ConfinedFiles.readBoundedUtf8(symlink, 100L))
        assertNull(ConfinedFiles.readBoundedUtf8(tempDir, 100L))
        assertNull(ConfinedFiles.readBoundedUtf8(tempDir.resolve("missing.txt"), 100L))

        assertThrows<IllegalArgumentException> { ConfinedFiles.readBoundedBytes(exactFile, -1L) }
    }

    @Test
    fun `readBoundedUtf8 propagates IOException for unreadable regular files`(@TempDir tempDir: Path) {
        assumeTrue(Files.getFileAttributeView(tempDir, PosixFileAttributeView::class.java) != null)
        val unreadable = Files.writeString(tempDir.resolve("locked.txt"), "secret")
        val readablePerms = PosixFilePermissions.fromString("rw-r--r--")

        try {
            Files.setPosixFilePermissions(unreadable, emptySet())
            assumeFalse(Files.isReadable(unreadable))

            assertThrows<IOException> { ConfinedFiles.readBoundedUtf8(unreadable, 1024L) }
        } finally {
            Files.setPosixFilePermissions(unreadable, readablePerms)
        }
    }

    private fun assumeSymlink(link: Path, target: Path) {
        val created = try {
            Files.createSymbolicLink(link, target)
            true
        } catch (_: IOException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        }
        assumeTrue(created, "symbolic links are not supported in this environment")
    }
}
