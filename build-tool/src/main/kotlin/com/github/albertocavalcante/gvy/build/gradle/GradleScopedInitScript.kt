// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import com.github.albertocavalcante.gvy.build.GroovyLspHome
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Installs the packaged scoped-dependency init script at a stable, content-addressed path.
 *
 * Gradle caches compiled init scripts by path and content, so a stable path avoids a new script
 * cache entry per request. The script is executable build logic. On POSIX file systems the
 * directory must be a real directory owned by the process's user and not writable by group or
 * others; a `.groovy-lsp` parent is checked the same way (see [GroovyLspHome]). The file is rewritten
 * unless its bytes equal the packaged resource. Any failure to establish that is an [IOException]; callers treat it as
 * unavailable evidence.
 */
internal object GradleScopedInitScript {
    private const val RESOURCE = "/gvy/gradle/scoped-dependencies.init.gradle"

    val content: ByteArray by lazy {
        val stream = GradleScopedInitScript::class.java.getResourceAsStream(RESOURCE)
            ?: error("Missing packaged resource $RESOURCE")
        stream.use { it.readAllBytes() }
    }

    /**
     * The per-user directory, or null when no absolute user home is known. There is deliberately no
     * shared temporary-directory fallback: another local user could pre-create it.
     */
    fun defaultDirectory(): Path? {
        val base = GroovyLspHome.absoluteHome(System.getProperty("user.home")) ?: return null
        return GroovyLspHome.directory(base).resolve("init-scripts")
    }

    fun install(directory: Path): Path {
        val bytes = content
        val target = directory.resolve("scoped-dependencies-${sha256(bytes)}.init.gradle")
        GroovyLspHome.ensureTrustedFor(directory)
        TrustedDirectory.ensure(directory, "Init script directory")
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Files.readAllBytes(target).contentEquals(bytes)) {
            return target
        }
        val staging = Files.createTempFile(directory, "scoped-dependencies-", ".tmp")
        try {
            Files.write(staging, bytes)
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(staging)
        }
        return target
    }

    private fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
