// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Locates the isolated Gradle user home used to retry past a broken user init script.
 *
 * Gradle executes `init.d` scripts under it, so the directory is trusted build logic. It lives only under an absolute
 * `user.home` and must pass [TrustedDirectory]; there is deliberately no shared temporary-directory fallback, because
 * another local user could pre-create it. A refused directory is never repaired.
 */
internal object IsolatedGradleUserHome {
    private val logger = KotlinLogging.logger {}

    /** The trusted isolated home under the `user.home` system property, or null. */
    fun fromSystemProperty(): Path? = under(System.getProperty("user.home"))

    /** The trusted isolated home under [userHome], created owner-only if absent; null when none can be trusted. */
    fun under(userHome: String?): Path? {
        val base = userHome?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Paths.get(it) }.getOrNull() }
            ?.takeIf { it.isAbsolute }
        if (base == null) {
            logger.warn { "Not using an isolated Gradle user home: user.home is blank or not an absolute path" }
            return null
        }
        val directory = base.resolve(".groovy-lsp").resolve("gradle-user-home")
        return try {
            TrustedDirectory.ensure(directory, "Isolated Gradle user home")
            directory
        } catch (e: IOException) {
            logger.warn { "Refusing isolated Gradle user home $directory: ${e.message}" }
            null
        }
    }
}
