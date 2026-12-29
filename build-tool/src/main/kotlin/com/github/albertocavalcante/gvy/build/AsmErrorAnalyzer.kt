// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build

import java.util.Collections
import java.util.IdentityHashMap

/**
 * Data class containing structured information about an ASM error.
 *
 * @property majorVersion The class file major version that caused the error (e.g., 69)
 * @property jdkVersion The JDK version corresponding to the major version (e.g., 25), or null if unknown
 * @property currentJdk The JDK version currently running the LSP
 * @property suggestions List of actionable suggestions to resolve the error
 */
data class AsmErrorInfo(
    val majorVersion: Int,
    val jdkVersion: Int?,
    val currentJdk: Int,
    val suggestions: List<String>,
) {
    fun toFailureDetail(): ResolutionFailureDetail.GroovyJdkIncompatible =
        ResolutionFailureDetail.GroovyJdkIncompatible(majorVersion, jdkVersion, currentJdk, suggestions.toList())
}

/**
 * Analyzes exceptions to detect and extract information from ASM "Unsupported class file major version" errors.
 * These errors indicate that code was compiled with a newer JDK than Groovy can handle.
 */
class AsmErrorAnalyzer {

    // Lazy initialization to avoid circular dependency issues
    private val compatibilityService: GroovyCompatibilityService by lazy {
        GroovyCompatibilityService()
    }

    /**
     * Checks if the exception chain contains an ASM "Unsupported class file major version" error.
     *
     * @param t The throwable to check
     * @return true if the exception chain contains an ASM error
     */
    fun isAsmError(t: Throwable): Boolean = findAsmErrorMessage(t) != null

    /**
     * Analyzes an exception and extracts structured information if it's an ASM error.
     *
     * @param t The throwable to analyze
     * @return AsmErrorInfo containing details about the error, or null if not an ASM error
     */
    fun analyze(t: Throwable): AsmErrorInfo? {
        val message = findAsmErrorMessage(t) ?: return null
        val majorVersion = JdkVersionMapper.parseMajorVersionFromError(message) ?: return null
        val jdkVersion = JdkVersionMapper.toJdkVersion(majorVersion)
        val currentJdk = Runtime.version().feature()

        return AsmErrorInfo(
            majorVersion = majorVersion,
            jdkVersion = jdkVersion,
            currentJdk = currentJdk,
            suggestions = buildSuggestions(jdkVersion, currentJdk),
        )
    }

    /**
     * Builds actionable suggestions based on the detected JDK version and current environment.
     */
    private fun buildSuggestions(targetJdkVersion: Int?, currentJdk: Int): List<String> {
        val suggestions = mutableListOf<String>()

        if (targetJdkVersion != null) {
            // Suggest upgrading Groovy to a version that supports the target JDK
            val recommendedGroovy = compatibilityService.suggestGroovyVersion(targetJdkVersion)
            if (recommendedGroovy != null) {
                suggestions.add("Upgrade to $recommendedGroovy which supports JDK $targetJdkVersion")
            }

            // Suggest downgrading the project's compiled classes
            if (targetJdkVersion > currentJdk) {
                suggestions.add("Recompile dependencies with JDK $currentJdk or earlier")
            }

            // Suggest running with a newer JDK
            suggestions.add("Run the LSP with JDK $targetJdkVersion or later")
        } else {
            // Generic suggestions when we don't know the target JDK
            suggestions.add("Upgrade to the latest Groovy version for broader JDK support")
            suggestions.add("Check if dependencies were compiled with a newer JDK than Groovy supports")
        }

        return suggestions
    }

    private fun findAsmErrorMessage(t: Throwable): String? {
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = t
        while (current != null && visited.add(current)) {
            val message = current.message
            if (message != null && message.contains(ASM_ERROR_PHRASE, ignoreCase = true)) {
                return message
            }
            current = current.cause
        }
        return null
    }

    private companion object {
        private const val ASM_ERROR_PHRASE = "Unsupported class file major version"
    }
}
