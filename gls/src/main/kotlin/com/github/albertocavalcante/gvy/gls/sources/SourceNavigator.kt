// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import java.net.URI

/**
 * Interface for navigating to source code from binary class references.
 *
 * This abstraction allows for:
 * - Easy mocking in tests
 * - Different implementations (JDK sources, Maven sources, etc.)
 * - Dependency injection following SOLID principles
 *
 * Implementors: [SourceNavigationService]
 */
interface SourceNavigator {

    /**
     * Result of source navigation - either found source or binary fallback.
     */
    sealed class SourceResult {
        /**
         * Source code location found.
         *
         * @property uri URI pointing to the source file (file: scheme for extracted sources)
         * @property className Fully qualified class name
         * @property lineNumber Optional line number where the class declaration starts
         * @property documentation Optional documentation extracted from the source
         */
        data class SourceLocation(
            val uri: URI,
            val className: String,
            val lineNumber: Int? = null,
            val documentation: Documentation? = null,
        ) : SourceResult()

        /**
         * No source available - binary reference only.
         *
         * @property uri URI of the binary class location
         * @property className Fully qualified class name
         * @property reason Human-readable explanation of why source wasn't found
         */
        data class BinaryOnly(val uri: URI, val className: String, val reason: String) : SourceResult()
    }

    /**
     * Navigate to source code for a class found in the classpath.
     *
     * Handles various source locations:
     * - jrt: URIs (JDK classes) -> extracts from $JAVA_HOME/lib/src.zip
     * - jar: URIs (Maven dependencies) -> downloads source JAR from Maven
     *
     * @param classpathUri URI of the class (jrt: or jar:file:...)
     * @param className Fully qualified class name (e.g., "java.util.ArrayList")
     * @return SourceResult indicating the source location or why it wasn't found
     */
    suspend fun navigateToSource(classpathUri: URI, className: String): SourceResult

    /**
     * Navigate to source code for a specific method within a class.
     *
     * This method first navigates to the class source, then uses JavaSourceInspector
     * to find the specific method declaration within the class.
     *
     * TODO(#830): Add parameterTypes parameter for overload resolution
     *   Current signature: navigateToMethodSource(classpathUri, className, methodName)
     *   Proposed signature: navigateToMethodSource(classpathUri, className, methodName, parameterTypes: List<String>?)
     *
     *   When parameterTypes is null, match any overload (current behavior).
     *   When parameterTypes is provided, match exact signature for precise navigation.
     *   See: https://github.com/albertocavalcante/groovy-lsp/issues/830
     *
     * @param classpathUri URI of the class (jrt: or jar:file:...)
     * @param className Fully qualified class name (e.g., "java.util.ArrayList")
     * @param methodName Simple method name (e.g., "add")
     * @return SourceResult indicating the method location or why it wasn't found
     */
    suspend fun navigateToMethodSource(classpathUri: URI, className: String, methodName: String): SourceResult

    /**
     * Navigate to source code for a specific overloaded method within a class.
     */
    suspend fun navigateToMethodSource(
        classpathUri: URI,
        className: String,
        methodName: String,
        parameterCount: Int?,
        parameterTypes: List<String>? = null,
    ): SourceResult = navigateToMethodSource(classpathUri, className, methodName)

    /**
     * Navigate to source code for a constructor within a class.
     */
    suspend fun navigateToConstructorSource(
        classpathUri: URI,
        className: String,
        parameterCount: Int? = null,
        parameterTypes: List<String>? = null,
    ): SourceResult = SourceResult.BinaryOnly(
        uri = classpathUri,
        className = className,
        reason = "Constructor source navigation not supported by this navigator",
    )

    /**
     * Navigate to source code for a field or enum constant within a class or enum.
     */
    suspend fun navigateToFieldSource(classpathUri: URI, className: String, fieldName: String): SourceResult =
        SourceResult.BinaryOnly(
            uri = classpathUri,
            className = className,
            reason = "Field source navigation not supported by this navigator",
        )

    /**
     * Navigate to source code for an annotation member within an annotation type.
     */
    suspend fun navigateToAnnotationMemberSource(
        classpathUri: URI,
        className: String,
        memberName: String,
    ): SourceResult = SourceResult.BinaryOnly(
        uri = classpathUri,
        className = className,
        reason = "Annotation member source navigation not supported by this navigator",
    )
}
