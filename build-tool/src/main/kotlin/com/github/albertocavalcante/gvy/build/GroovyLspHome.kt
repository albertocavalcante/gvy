// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import com.github.albertocavalcante.gvy.build.gradle.TrustedDirectory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * The one definition of the per-user `~/.groovy-lsp` directory and of how it is created.
 *
 * It holds directories whose contents Gradle executes (init scripts, an isolated Gradle user home) next to caches, so
 * it is created owner-only (`rwx------`) on POSIX file systems, atomically at creation and independent of the umask;
 * elsewhere it is created plainly. Everything that creates it, or a path below it, goes through [ensureFor] or
 * [createDirectories].
 *
 * An existing directory that another user can write to is refused with an `IOException`, never repaired.
 * Tightening its mode would not remove anything already planted in it (a replaced init script, a pre-created
 * subdirectory or symlink), so silently "fixing" it would only make an unsafe directory look safe. The owner inspects
 * or removes it.
 */
object GroovyLspHome {
    private const val DIRECTORY_NAME = ".groovy-lsp"
    private const val CACHE_NAME = "cache"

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
     * Throws `IOException` when it is not a real directory, is not owned by this user or is group- or other-writable.
     */
    fun ensureFor(path: Path) {
        var current: Path? = path
        while (current != null) {
            if (current.fileName?.toString() == DIRECTORY_NAME) {
                TrustedDirectory.ensure(current, "Groovy LSP directory")
                return
            }
            current = current.parent
        }
    }

    /** Like [Files.createDirectories], but first creates and verifies any `.groovy-lsp` at or above [path]. */
    fun createDirectories(path: Path): Path {
        ensureFor(path)
        return Files.createDirectories(path)
    }
}
