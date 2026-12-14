// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import com.github.albertocavalcante.gvy.build.gradle.TrustedDirectory
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions

/**
 * The one definition of the per-user `~/.groovy-lsp` directory and of how it is created.
 *
 * It holds directories whose contents Gradle executes (init scripts, an isolated Gradle user home) next to caches.
 * When absent it is created owner-only (`rwx------`) on POSIX file systems, atomically at creation, so a permissive
 * umask cannot widen it; elsewhere it is created plainly. Everything that creates it, or a path below it, goes through
 * [createDirectories] (caches) or [ensureTrustedFor] (executed directories).
 *
 * An existing `.groovy-lsp` that another user can write to is refused by [ensureTrustedFor] with an `IOException`,
 * never repaired: tightening its mode would not remove anything already planted in it (a replaced init script, a
 * pre-created subdirectory or symlink), so silently "fixing" it would only make an unsafe directory look safe. The
 * owner inspects or removes it. [createDirectories] uses an existing directory as it is, without verifying or probing
 * it: cached artifacts are not executed from there, and refusing would break dependency resolution for installs whose
 * directory was created with a permissive umask.
 */
object GroovyLspHome {
    private const val DIRECTORY_NAME = ".groovy-lsp"
    private const val CACHE_NAME = "cache"
    private val ownerOnly = PosixFilePermissions.fromString("rwx------")

    /** [userHome] as a path, or null when it is blank or not absolute. There is no shared temporary fallback. */
    fun absoluteHome(userHome: String?): Path? = userHome?.takeIf { it.isNotBlank() }
        ?.let { runCatching { Paths.get(it) }.getOrNull() }
        ?.takeIf { it.isAbsolute }

    /** `~/.groovy-lsp` for [userHome]. Pure: creates nothing. */
    fun directory(userHome: Path): Path = userHome.resolve(DIRECTORY_NAME)

    /** The cache directory, `~/.groovy-lsp/cache`, for [userHome]. Pure: creates nothing. */
    fun cacheDirectory(userHome: Path): Path = directory(userHome).resolve(CACHE_NAME)

    /**
     * Creates and verifies the `.groovy-lsp` directory at or above [path], if there is one; otherwise does nothing.
     * Use it for directories whose contents are executed. Throws `IOException` when it is not a real directory, is not
     * owned by this user or is group- or other-writable.
     */
    fun ensureTrustedFor(path: Path) {
        root(path)?.let { TrustedDirectory.ensure(it, "Groovy LSP directory") }
    }

    /**
     * Like [Files.createDirectories] for cache paths: a `.groovy-lsp` at or above [path] is first created owner-only
     * if it does not exist. An existing one is used as it is: it is neither verified nor probed.
     */
    fun createDirectories(path: Path): Path {
        root(path)?.let(::createOwnerOnlyIfAbsent)
        return Files.createDirectories(path)
    }

    private fun root(path: Path): Path? = generateSequence(path) { it.parent }
        .firstOrNull { it.fileName?.toString() == DIRECTORY_NAME }

    private fun createOwnerOnlyIfAbsent(root: Path) {
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
        try {
            if (root.fileSystem.supportedFileAttributeViews().contains("posix")) {
                Files.createDirectories(root, PosixFilePermissions.asFileAttribute(ownerOnly))
            } else {
                Files.createDirectories(root)
            }
        } catch (_: FileAlreadyExistsException) {
            // Created concurrently; used as it is.
        }
    }
}
