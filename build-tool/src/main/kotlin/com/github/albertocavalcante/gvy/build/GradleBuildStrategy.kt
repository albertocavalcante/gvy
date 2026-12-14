// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

/**
 * Strategy for how groovy-lsp resolves Gradle project dependencies.
 *
 * This allows users to control whether to use the native Gradle Tooling API
 * or the Build Server Protocol (BSP) when both are available.
 *
 * @see <a href="https://devblogs.microsoft.com/java/new-build-server-for-gradle/">Microsoft Build Server for Gradle</a>
 */
enum class GradleBuildStrategy {
    /**
     * Auto-detect: the first registered build tool that can handle the workspace. BSP takes part only when the
     * server was started with BSP enabled; otherwise the native Gradle Tooling API is used.
     */
    AUTO,

    /**
     * Prefer BSP for Gradle projects. If a BSP connection file exists (including gradle.json),
     * use it instead of the native Gradle Tooling API.
     *
     * This is a preference among the build tools the server was started with. It cannot enable BSP: without
     * the server's BSP flag there is no BSP tool to prefer, and detection proceeds as for [AUTO].
     *
     * Useful when:
     * - You have the Gradle Build Server installed and want consistent BSP behavior
     * - You need features specific to the BSP server (e.g., better annotation processing support)
     */
    BSP_PREFERRED,

    /**
     * Always use native Gradle Tooling API, even if a BSP connection is available.
     * Skips BSP detection entirely for Gradle projects.
     *
     * Useful when:
     * - You want faster cold starts (no external server dependency)
     * - The BSP server is unstable or not working correctly
     * - You prefer the direct Gradle integration
     */
    NATIVE_ONLY,
    ;

    companion object {
        /**
         * Parses a string value to [GradleBuildStrategy].
         * Accepts: "auto", "bsp", "bsp_preferred", "native", "native_only" (case-insensitive)
         *
         * @return The parsed strategy, or [AUTO] if the value is null or unrecognized
         */
        fun fromString(value: String?): GradleBuildStrategy = when (value?.lowercase()?.trim()) {
            "auto" -> AUTO
            "bsp", "bsp_preferred", "bsp-preferred" -> BSP_PREFERRED
            "native", "native_only", "native-only" -> NATIVE_ONLY
            null -> AUTO
            else -> AUTO
        }
    }
}
