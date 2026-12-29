// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.maven

import com.github.albertocavalcante.gvy.build.AsmErrorAnalyzer
import com.github.albertocavalcante.gvy.build.ResolutionCodes
import com.github.albertocavalcante.gvy.build.ResolutionFailureCause
import com.github.albertocavalcante.gvy.build.ResolutionStatus
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Analyzes Maven build failures to classify exceptions and provide structured error information.
 *
 * This is similar to GradleFailureAnalyzer but specialized for Maven-specific error patterns.
 * It detects:
 * - ASM version errors (Groovy/JDK incompatibility)
 * - POM parsing errors
 * - Network connectivity issues
 * - Dependency resolution failures
 */
class MavenFailureAnalyzer {
    private val logger = KotlinLogging.logger {}
    private val asmErrorAnalyzer = AsmErrorAnalyzer()

    /**
     * Detects ASM version errors indicating Groovy/JDK incompatibility.
     *
     * These errors occur when Groovy's ASM version cannot handle class files
     * compiled with a newer JDK (e.g., Groovy 3.0.x with JDK 17+).
     *
     * Example error message:
     * "Unsupported class file major version 65"
     */
    fun isAsmVersionError(t: Throwable): Boolean = asmErrorAnalyzer.isAsmError(t)

    /**
     * Detects POM parsing errors.
     *
     * These errors occur when Maven cannot parse the pom.xml file due to:
     * - Invalid XML syntax
     * - Invalid POM structure
     * - Missing required elements
     *
     * Example error messages:
     * - "ModelBuildingException: Failed to parse POM"
     * - "Failed to parse POM at /path/to/pom.xml"
     * - "Non-parseable POM"
     */
    fun isPomParsingError(t: Throwable): Boolean = searchExceptionChain(t) { message ->
        message.contains("ModelBuildingException", ignoreCase = true) ||
            message.contains("Failed to parse POM", ignoreCase = true) ||
            message.contains("Non-parseable POM", ignoreCase = true)
    }

    /**
     * Detects network connectivity errors during dependency resolution.
     *
     * These errors occur when Maven cannot reach remote repositories due to:
     * - Network outages
     * - Firewall/proxy issues
     * - Repository downtime
     *
     * Example error messages:
     * - "Could not transfer artifact: Connection refused"
     * - "Could not GET https://repo.maven.apache.org/: Connection timed out"
     * - "Unable to access jarfile"
     */
    fun isConnectivityError(t: Throwable): Boolean = searchExceptionChain(t) { message ->
        message.contains("Could not transfer artifact", ignoreCase = true) ||
            message.contains("Connection refused", ignoreCase = true) ||
            message.contains("Connection timed out", ignoreCase = true) ||
            message.contains("Could not GET", ignoreCase = true) ||
            message.contains("UnknownHostException", ignoreCase = true)
    }

    /**
     * Detects dependency resolution errors.
     *
     * These errors occur when Maven cannot resolve project dependencies due to:
     * - Missing artifacts in repositories
     * - Version conflicts
     * - Invalid dependency coordinates
     *
     * Example error messages:
     * - "Could not resolve dependencies for project"
     * - "Could not find artifact org.example:missing:jar:1.0"
     * - "Failed to collect dependencies"
     */
    fun isDependencyResolutionError(t: Throwable): Boolean = searchExceptionChain(t) { message ->
        message.contains("Could not resolve dependencies", ignoreCase = true) ||
            message.contains("Could not find artifact", ignoreCase = true) ||
            message.contains("Failed to collect dependencies", ignoreCase = true) ||
            message.contains("Unresolvable build extension", ignoreCase = true)
    }

    /**
     * Classifies a Maven exception and returns structured failure information.
     *
     * Priority order:
     * 1. ASM version errors (highest priority - indicates Groovy/JDK incompatibility)
     * 2. POM parsing errors
     * 3. Connectivity errors
     * 4. Dependency resolution errors
     * 5. Generic failure (default)
     *
     * @param t The exception to classify.
     * @param groovyVersion Optional Groovy version for enhanced error messages.
     * @return Structured ResolutionStatus.Failed with appropriate error code and details.
     */
    fun classifyException(t: Throwable, groovyVersion: String?): ResolutionStatus.Failed {
        logger.debug { "Classifying Maven exception: ${t.javaClass.simpleName}: ${t.message}" }

        return when {
            isAsmVersionError(t) -> {
                val asmInfo = asmErrorAnalyzer.analyze(t)
                val message = buildString {
                    append("Groovy/JDK incompatibility detected. ")
                    if (groovyVersion != null) {
                        append("Groovy $groovyVersion ")
                    }
                    if (asmInfo != null) {
                        val jdkVersionStr = asmInfo.jdkVersion?.toString() ?: "version ${asmInfo.majorVersion}"
                        append("cannot handle class files from JDK $jdkVersionStr. ")
                        append(asmInfo.suggestions.firstOrNull() ?: "")
                    } else {
                        append("ASM version too old for current JDK.")
                    }
                }
                ResolutionStatus.Failed(
                    ResolutionCodes.GROOVY_JDK_INCOMPATIBLE,
                    message,
                    ResolutionFailureCause.of(t),
                    details = asmInfo?.toFailureDetail(),
                )
            }

            isPomParsingError(t) -> {
                ResolutionStatus.Failed(
                    ResolutionCodes.POM_PARSING_FAILED,
                    "Failed to parse POM file. Check for XML syntax errors. ${t.message ?: ""}",
                    ResolutionFailureCause.of(t),
                )
            }

            isConnectivityError(t) -> {
                ResolutionStatus.Failed(
                    ResolutionCodes.CONNECTIVITY_ERROR,
                    "Network connectivity error. Check internet connection and repository URLs. ${t.message ?: ""}",
                    ResolutionFailureCause.of(t),
                )
            }

            isDependencyResolutionError(t) -> {
                ResolutionStatus.Failed(
                    ResolutionCodes.DEPENDENCY_RESOLUTION_FAILED,
                    "Maven dependency resolution failed. ${t.message ?: ""}",
                    ResolutionFailureCause.of(t),
                )
            }

            else -> {
                ResolutionStatus.Failed(
                    ResolutionCodes.DEPENDENCY_RESOLUTION_FAILED,
                    t.message ?: "Unknown Maven build error",
                    ResolutionFailureCause.of(t),
                )
            }
        }
    }

    /**
     * Searches the exception chain for a message matching the given predicate.
     */
    private fun searchExceptionChain(t: Throwable, predicate: (String) -> Boolean): Boolean {
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = t
        while (current != null && visited.add(current)) {
            val message = current.message
            if (message != null && predicate(message)) {
                return true
            }
            current = current.cause
        }
        return false
    }
}
