// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Changes files on disk behind the server's back, for the `writeFile` and `deleteFile` steps.
 *
 * Agent clients change files through shell commands, formatters and git and never send
 * `workspace/didChangeWatchedFiles`. These operations do the same: they touch the disk and nothing else.
 *
 * Every path is checked by [InlineFiles.normalizeRelativePath] (relative, no `..`, names a file) and must not
 * pass through a symbolic link, so a write or delete can only reach a regular file under the given root.
 */
object DiskFiles {
    /** Resolves [path] under [root] after validating it; the file need not exist. */
    fun resolve(root: Path, path: String): Path {
        val relative = InlineFiles.normalizeRelativePath(root, path, "Disk file path")
        val normalizedRoot = root.toAbsolutePath().normalize()
        var current = normalizedRoot
        relative.split('/').forEach { segment ->
            current = current.resolve(segment)
            require(!Files.isSymbolicLink(current)) {
                "Disk file path '$path' must not pass through a symbolic link ('$segment')"
            }
        }
        require(current.normalize().startsWith(normalizedRoot)) { "Disk file path '$path' escapes its root" }
        return current
    }

    /** Creates or overwrites the file at [path] under [root] with [text] as UTF-8. */
    fun write(root: Path, path: String, text: String): Path {
        val target = resolve(root, path)
        target.parent?.let(Files::createDirectories)
        Files.writeString(
            target,
            text,
            Charsets.UTF_8,
            LinkOption.NOFOLLOW_LINKS,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
        return target
    }

    /** Deletes the regular file at [path] under [root]; a missing file is an error, so typos do not pass silently. */
    fun delete(root: Path, path: String): Path {
        val target = resolve(root, path)
        require(Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            "Disk file path '$path' does not name an existing file"
        }
        Files.delete(target)
        return target
    }
}
