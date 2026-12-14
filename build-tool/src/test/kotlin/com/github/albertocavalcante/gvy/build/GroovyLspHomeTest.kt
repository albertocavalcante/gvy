// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import com.github.albertocavalcante.gvy.build.gradle.GradleScopedInitScript
import com.github.albertocavalcante.gvy.build.gradle.IsolatedGradleUserHome
import com.github.albertocavalcante.gvy.build.maven.AetherSessionFactory
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GroovyLspHomeTest {

    private fun requirePosix(path: Path) = assumeTrue(
        path.fileSystem.supportedFileAttributeViews().contains("posix"),
        "POSIX permissions required",
    )

    private fun permissions(path: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    /**
     * Under a restrictive umask a plain create is already owner-only, so an owner-only assertion would pass without
     * the helper and prove nothing: such a run is reported as skipped.
     */
    private fun requirePermissiveUmask(home: Path) = assumeTrue(
        permissions(Files.createDirectory(home.resolve("umask-probe"))) != "rwx------",
        "A permissive umask is required to observe owner-only creation",
    )

    private fun assertOwnerOnly(home: Path) = assertEquals("rwx------", permissions(GroovyLspHome.directory(home)))

    private fun symlinkOrSkip(link: Path, target: Path) {
        try {
            Files.createSymbolicLink(link, target)
        } catch (e: UnsupportedOperationException) {
            assumeTrue(false, "Symbolic links unsupported: $e")
        } catch (e: IOException) {
            assumeTrue(false, "Symbolic links unavailable: $e")
        }
    }

    @Test
    fun `createDirectories creates groovy-lsp owner-only before its children`(@TempDir home: Path) {
        requirePosix(home)
        requirePermissiveUmask(home)

        GroovyLspHome.createDirectories(GroovyLspHome.cacheDirectory(home).resolve("a"))

        assertOwnerOnly(home)
        assertTrue(Files.isDirectory(GroovyLspHome.cacheDirectory(home).resolve("a")))
    }

    @Test
    fun `createDirectories leaves paths outside groovy-lsp alone`(@TempDir home: Path) {
        val plain = GroovyLspHome.createDirectories(home.resolve("elsewhere/deep"))

        assertTrue(Files.isDirectory(plain))
        assertTrue(Files.notExists(GroovyLspHome.directory(home)))
    }

    @Test
    fun `absoluteHome accepts only an absolute home`() {
        assertEquals(null, GroovyLspHome.absoluteHome(null))
        assertEquals(null, GroovyLspHome.absoluteHome(" "))
        assertEquals(null, GroovyLspHome.absoluteHome("relative/home"))
        assertNotNull(GroovyLspHome.absoluteHome(Path.of("").toAbsolutePath().toString()))
    }

    @Test
    fun `an existing group-writable groovy-lsp is refused and left unchanged`(@TempDir home: Path) {
        requirePosix(home)
        val root = Files.createDirectory(GroovyLspHome.directory(home))
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxrwx---"))
        val planted = Files.writeString(root.resolve("planted.init.gradle"), "evil")

        assertFailsWith<IOException> { GroovyLspHome.ensureTrustedFor(GroovyLspHome.cacheDirectory(home)) }

        assertEquals("rwxrwx---", permissions(root), "the mode must not be tightened")
        assertTrue(Files.exists(planted), "refusing must not remove or alter existing content")
        assertTrue(Files.notExists(GroovyLspHome.cacheDirectory(home)))
    }

    @Test
    fun `cache paths keep using an existing group-writable groovy-lsp while executed directories are refused`(
        @TempDir home: Path,
    ) {
        requirePosix(home)
        val root = Files.createDirectory(GroovyLspHome.directory(home))
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxrwx---"))

        AetherSessionFactory.cacheDirectoryUnder(home, "sub")
        withSourceCacheLock(GroovyLspHome.cacheDirectory(home).resolve("sources")) { }

        assertEquals("rwxrwx---", permissions(root))
        assertFailsWith<IOException> { GradleScopedInitScript.install(root.resolve("init-scripts")) }
        assertEquals(null, IsolatedGradleUserHome.under(home.toString()))
    }

    @Test
    fun `the cache path does not probe an existing groovy-lsp`(@TempDir home: Path) {
        requirePosix(home)
        val cache = AetherSessionFactory.cacheDirectoryUnder(home)
        val root = GroovyLspHome.directory(home)
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("r-x------"))
        try {
            assumeTrue(!Files.isWritable(root), "Running with privileges that ignore directory modes")

            // A probe file could not be written here, so any verification would fail.
            GroovyLspHome.createDirectories(cache)
            AetherSessionFactory.cacheDirectoryUnder(home)
        } finally {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `the Maven cache directory creates groovy-lsp owner-only`(@TempDir home: Path) {
        requirePosix(home)
        requirePermissiveUmask(home)

        val cache = AetherSessionFactory.cacheDirectoryUnder(home, "sub")

        assertOwnerOnly(home)
        assertEquals(GroovyLspHome.cacheDirectory(home).resolve("sub"), cache)
        assertTrue(Files.isDirectory(GroovyLspHome.cacheDirectory(home)))
    }

    @Test
    fun `the source cache lock creates groovy-lsp owner-only`(@TempDir home: Path) {
        requirePosix(home)
        requirePermissiveUmask(home)

        withSourceCacheLock(GroovyLspHome.cacheDirectory(home).resolve("sources")) { }

        assertOwnerOnly(home)
    }

    @Test
    fun `the init script directory creates groovy-lsp owner-only`(@TempDir home: Path) {
        requirePosix(home)
        requirePermissiveUmask(home)

        GradleScopedInitScript.install(GroovyLspHome.directory(home).resolve("init-scripts"))

        assertOwnerOnly(home)
    }

    @Test
    fun `the isolated Gradle home creates groovy-lsp owner-only`(@TempDir home: Path) {
        requirePosix(home)
        requirePermissiveUmask(home)

        assertNotNull(IsolatedGradleUserHome.under(home.toString()))

        assertOwnerOnly(home)
    }

    @Test
    fun `the init script directory is refused when groovy-lsp is a symlink`(@TempDir home: Path) {
        val target = Files.createDirectory(home.resolve("elsewhere"))
        symlinkOrSkip(GroovyLspHome.directory(home), target)

        assertFailsWith<IOException> {
            GradleScopedInitScript.install(GroovyLspHome.directory(home).resolve("init-scripts"))
        }

        Files.list(target).use { assertEquals(0, it.count(), "nothing may be created in the link target") }
    }

    @Test
    fun `the init script directory is refused when groovy-lsp is group-writable`(@TempDir home: Path) {
        requirePosix(home)
        val root = Files.createDirectory(GroovyLspHome.directory(home))
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxrwx---"))

        assertFailsWith<IOException> {
            GradleScopedInitScript.install(root.resolve("init-scripts"))
        }

        assertEquals("rwxrwx---", permissions(root))
        assertTrue(Files.notExists(root.resolve("init-scripts")))
    }

    @Test
    fun `the init script directory is refused when groovy-lsp is other-writable`(@TempDir home: Path) {
        requirePosix(home)
        val root = Files.createDirectory(GroovyLspHome.directory(home))
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx----w-"))

        assertFailsWith<IOException> {
            GradleScopedInitScript.install(root.resolve("init-scripts"))
        }
    }
}
