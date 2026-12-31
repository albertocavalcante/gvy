// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.common.home

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * Resolves the process home directory once, so every library sees an absolute `user.home`.
 *
 * The JVM sets `user.home` to `?` when it cannot determine the home directory, and containers or
 * `-Duser.home=` can yield `/` or a relative value. Paths built from those land in the working
 * directory (for an editor-launched server, the user's workspace). Clearing the property does not
 * help: `File(null, ".m2")` is a relative path and the Gradle Tooling API builds `null/.gradle`.
 *
 * With no usable home, [install] therefore points `user.home` at one private per-process directory.
 */
object ProcessHome {
    private const val USER_HOME_PROPERTY = "user.home"

    /** Pure rule: an absolute, non-root `user.home` wins, then an absolute, non-root `HOME`, else no home. */
    fun resolve(userHomeProperty: String?, homeEnvironment: String?): Path? =
        acceptable(userHomeProperty) ?: acceptable(homeEnvironment)

    /**
     * Applies [resolve] to the process and sets `user.home` to the effective home. Call before anything
     * else reads the property.
     *
     * When there is no usable home, [createPrivateHome] makes a fresh private directory used as the home.
     * It is private and per-process, not a fixed path such as `<java.io.tmpdir>/.gls`, because a fixed
     * path in a shared temp directory can be pre-created by another local user. Caches under it are
     * removed on JVM exit, so they are not reused across runs. Only if it cannot be created is
     * the property cleared.
     *
     * @param homeEnvironment the `HOME` value; a seam so callers need not mutate the real environment
     * @param createPrivateHome seam for creating the fallback directory
     * @return the effective home, or null when the property was cleared
     */
    fun install(
        homeEnvironment: String? = System.getenv("HOME"),
        createPrivateHome: () -> Path = ::createPrivateHomeDirectory,
    ): Path? {
        val home = resolve(System.getProperty(USER_HOME_PROPERTY), homeEnvironment)
            ?: try {
                createPrivateHome()
            } catch (_: IOException) {
                null
            }
        if (home != null) {
            System.setProperty(USER_HOME_PROPERTY, home.toString())
        } else {
            System.clearProperty(USER_HOME_PROPERTY)
        }
        return home
    }

    // Absolute even when `java.io.tmpdir` is relative, or the fallback itself would land in the working directory.
    @OptIn(ExperimentalPathApi::class)
    private fun createPrivateHomeDirectory(): Path =
        Files.createTempDirectory("gvy-no-home-").toAbsolutePath().also { dir ->
            Runtime.getRuntime().addShutdownHook(Thread { runCatching { dir.deleteRecursively() }.let {} })
        }

    private fun acceptable(value: String?): Path? {
        if (value.isNullOrBlank()) return null
        val path = try {
            Path.of(value)
        } catch (_: InvalidPathException) {
            return null
        }
        val normalized = path.normalize()
        val isRoot = normalized.root != null && normalized.nameCount == 0
        return path.takeIf { it.isAbsolute && !isRoot }
    }
}
