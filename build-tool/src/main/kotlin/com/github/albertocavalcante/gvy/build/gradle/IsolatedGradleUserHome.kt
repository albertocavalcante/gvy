// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.gradle

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.Path
import java.nio.file.Paths

/**
 * A Gradle user home that passed [TrustedDirectory]. Gradle executes the `init.d` scripts under it, so only
 * [IsolatedGradleUserHome] can construct one: an unchecked directory cannot reach a Gradle connection. The internal
 * constructor is a Kotlin-level guarantee (JVM callers from Java or Groovy could still construct one), and the value is
 * a point-in-time check that is re-done on every retry.
 */
class TrustedGradleUserHome internal constructor(val path: Path)

/**
 * Locates the isolated Gradle user home used to retry past a broken user init script.
 *
 * It lives only under an absolute `user.home`; both `.groovy-lsp` and the home itself must pass [TrustedDirectory].
 * There is deliberately no shared temporary-directory fallback, because another local user could pre-create it. A
 * refused directory is never repaired.
 */
internal object IsolatedGradleUserHome {
    private val logger = KotlinLogging.logger {}

    /** The trusted isolated home under the `user.home` system property, or null. */
    fun fromSystemProperty(): TrustedGradleUserHome? = under(System.getProperty("user.home"))

    /** The trusted isolated home under [userHome], created owner-only if absent; null when none can be trusted. */
    fun under(userHome: String?): TrustedGradleUserHome? {
        val base = userHome?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Paths.get(it) }.getOrNull() }
            ?.takeIf { it.isAbsolute }
        if (base == null) {
            logger.warn { "Not using an isolated Gradle user home: user.home is blank or not an absolute path" }
            return null
        }
        val parent = base.resolve(".groovy-lsp")
        val directory = parent.resolve("gradle-user-home")
        return try {
            TrustedDirectory.ensure(parent, "Isolated Gradle user home parent")
            TrustedDirectory.ensure(directory, "Isolated Gradle user home")
            TrustedGradleUserHome(directory)
        } catch (e: IOException) {
            logger.warn { "Refusing isolated Gradle user home $directory: ${e.message}" }
            null
        }
    }
}
