// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal

/**
 * The single trust check for directories whose contents Gradle may execute (init scripts, a Gradle user home whose
 * `init.d` runs on every build).
 *
 * On POSIX file systems the directory must be a real directory (no symlink) owned by the process's user and not
 * writable by group or others; it is created `rwx------` when absent. An existing directory that fails is refused,
 * never repaired. Parent directories are not checked. Any failure is an [IOException].
 */
internal object TrustedDirectory {
    private val ownerOnly = PosixFilePermissions.fromString("rwx------")
    private val sharedWrite = setOf(PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE)

    /** Creates [directory] if absent, then verifies it. [description] prefixes the failure message. */
    fun ensure(directory: Path, description: String) {
        val posix = directory.fileSystem.supportedFileAttributeViews().contains("posix")
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            try {
                if (posix) {
                    Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(ownerOnly))
                } else {
                    Files.createDirectories(directory)
                }
            } catch (_: FileAlreadyExistsException) {
                // Created concurrently; verified below.
            }
        }
        trust(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS), description) {
            "is not a real directory: $directory"
        }
        if (!posix) return
        val attributes = Files
            .getFileAttributeView(directory, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
            .readAttributes()
        trust(attributes.owner() == processOwner(directory), description) {
            "is not owned by the current user: $directory"
        }
        trust(attributes.permissions().none { it in sharedWrite }, description) {
            "is writable by other users: $directory"
        }
    }

    /**
     * The owner of a file this process just created. Unlike a `user.name` lookup this also works for
     * arbitrary container UIDs without a passwd entry; a directory we cannot write to fails here.
     */
    private fun processOwner(directory: Path): UserPrincipal {
        val probe = Files.createTempFile(directory, "owner-", ".probe")
        return try {
            Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS)
        } finally {
            Files.deleteIfExists(probe)
        }
    }

    private inline fun trust(condition: Boolean, description: String, problem: () -> String) {
        if (!condition) throw IOException("$description ${problem()}")
    }
}
