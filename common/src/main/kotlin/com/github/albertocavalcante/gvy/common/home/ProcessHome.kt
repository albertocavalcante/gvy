// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.common.home

import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.io.path.deleteRecursively

/**
 * Resolves the process home directory once, so no library builds a relative path from `user.home`.
 *
 * The JVM sets `user.home` to `?` when it cannot determine the home directory, and containers or
 * `-Duser.home=` can yield `/` or a relative value. Paths built from those land in the working
 * directory (for an editor-launched server, the user's workspace).
 */
object ProcessHome {
    private const val USER_HOME_PROPERTY = "user.home"

    /** Pure rule: an absolute, non-root `user.home` wins, then an absolute, non-root `HOME`, else no home. */
    fun resolve(userHomeProperty: String?, homeEnvironment: String?): Path? =
        acceptable(userHomeProperty) ?: acceptable(homeEnvironment)

    /**
     * Applies [resolve] to the process: sets `user.home` to the result, or clears it when there is no
     * home. Call before anything else reads the property.
     *
     * @param homeEnvironment the `HOME` value; a seam so callers need not mutate the real environment
     */
    fun install(homeEnvironment: String? = System.getenv("HOME")): Path? {
        val home = resolve(System.getProperty(USER_HOME_PROPERTY), homeEnvironment)
        if (home != null) {
            System.setProperty(USER_HOME_PROPERTY, home.toString())
        } else {
            System.clearProperty(USER_HOME_PROPERTY)
        }
        return home
    }

    /**
     * Base directory for gvy-owned cache defaults: `user.home` when present, otherwise one private
     * per-process directory.
     *
     * The fallback is a freshly created `Files.createTempDirectory("gvy-no-home-")` (unpredictable
     * name, owner-only on POSIX) and not a fixed path such as `<java.io.tmpdir>/.gls`: a fixed path in a
     * shared temp directory can be pre-created by another local user. It is created lazily, once, and
     * removed best-effort on JVM exit, so caches are not reused across runs when there is no home.
     */
    fun cacheBase(): Path = System.getProperty(USER_HOME_PROPERTY)?.let { Path.of(it) } ?: privateFallback

    private val privateFallback: Path by lazy {
        Files.createTempDirectory("gvy-no-home-").also { dir ->
            Runtime.getRuntime().addShutdownHook(
                Thread {
                    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
                    runCatching { dir.deleteRecursively() }
                },
            )
        }
    }

    private fun acceptable(value: String?): Path? {
        if (value.isNullOrBlank()) return null
        val path = try {
            Path.of(value)
        } catch (_: InvalidPathException) {
            return null
        }
        val isRoot = path.root != null && path.nameCount == 0
        return path.takeIf { it.isAbsolute && !isRoot }
    }
}
