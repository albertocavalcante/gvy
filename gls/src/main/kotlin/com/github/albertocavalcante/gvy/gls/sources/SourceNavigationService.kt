// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import com.github.albertocavalcante.gvy.build.MavenSourceArtifactResolver
import com.github.albertocavalcante.gvy.build.SourceArtifactResolver
import com.github.albertocavalcante.gvy.gls.utils.rethrowIfCancellationOrError
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.FileSystemNotFoundException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension

/**
 * Service for navigating to source code from binary class references.
 *
 * Coordinates between:
 * - Source artifact resolution (downloading source JARs from Maven)
 * - Source JAR extraction (extracting .java / .groovy files)
 * - Line number mapping and Javadoc/Groovydoc extraction for classes and members
 *
 * Implements [SourceNavigator] interface for testability and dependency injection.
 */
class SourceNavigationService(
    private val sourceResolver: SourceArtifactResolver = MavenSourceArtifactResolver(),
    private val sourceExtractor: SourceJarExtractor = SourceJarExtractor(),
    private val jdkSourceResolver: JdkSourceResolver = JdkSourceResolver(),
    private val javaSourceInspector: JavaSourceInspector = JavaSourceInspector(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SourceNavigator {

    private companion object {
        private const val SCHEME_JRT = "jrt"
    }

    private val logger = KotlinLogging.logger {}

    /**
     * Navigate to source code for a class found in the classpath.
     */
    @Suppress("ReturnCount") // Multiple resolution strategies require early returns
    override suspend fun navigateToSource(classpathUri: URI, className: String): SourceNavigator.SourceResult {
        logger.debug { "Navigating to source for: $className from $classpathUri" }

        if (classpathUri.scheme == SCHEME_JRT) {
            return jdkSourceResolver.resolveJdkSource(classpathUri, className)
        }

        sourceExtractor.findSourceForClass(className)?.let { existingSource ->
            val cached = withContext(ioDispatcher) {
                if (Files.exists(existingSource)) inspectClassDefinition(existingSource, className) to true else null
            }
            if (cached != null) {
                logger.debug { "Found cached source for: $className" }
                val (inspection, _) = cached
                return SourceNavigator.SourceResult.SourceLocation(
                    uri = existingSource.toUri(),
                    className = className,
                    lineNumber = inspection?.lineNumber,
                    documentation = inspection?.documentation,
                )
            }
        }

        val jarPath = extractJarPathFromUri(classpathUri) ?: return SourceNavigator.SourceResult.BinaryOnly(
            uri = classpathUri,
            className = className,
            reason = "Could not extract JAR path from URI",
        )

        val sourceJarPath = resolveSourceJar(jarPath) ?: return SourceNavigator.SourceResult.BinaryOnly(
            uri = classpathUri,
            className = className,
            reason = "Source JAR not available for ${jarPath.fileName}",
        )

        val resolved = withContext(ioDispatcher) {
            sourceExtractor.extractClass(sourceJarPath, className)?.let { sourcePath ->
                sourcePath to inspectClassDefinition(sourcePath, className)
            }
        }
        return if (resolved != null) {
            val (sourcePath, inspection) = resolved
            SourceNavigator.SourceResult.SourceLocation(
                uri = sourcePath.toUri(),
                className = className,
                lineNumber = inspection?.lineNumber,
                documentation = inspection?.documentation,
            )
        } else {
            SourceNavigator.SourceResult.BinaryOnly(
                uri = classpathUri,
                className = className,
                reason = "Class $className not found in extracted sources",
            )
        }
    }

    override suspend fun navigateToMethodSource(
        classpathUri: URI,
        className: String,
        methodName: String,
    ): SourceNavigator.SourceResult = navigateToMethodSource(classpathUri, className, methodName, null, null)

    override suspend fun navigateToMethodSource(
        classpathUri: URI,
        className: String,
        methodName: String,
        parameterCount: Int?,
        parameterTypes: List<String>?,
    ): SourceNavigator.SourceResult = navigateToMemberSource(classpathUri, className, "method $methodName") { path ->
        when {
            path.extension.equals("java", ignoreCase = true) ->
                javaSourceInspector.inspectMethod(path, className, methodName, parameterCount, parameterTypes)
            path.extension.equals("groovy", ignoreCase = true) ->
                findGroovyMethodLineNumber(path, methodName)?.let { buildGroovyInspectionResult(path, it) }
            else -> null
        }
    }

    override suspend fun navigateToConstructorSource(
        classpathUri: URI,
        className: String,
        parameterCount: Int?,
        parameterTypes: List<String>?,
    ): SourceNavigator.SourceResult = navigateToMemberSource(classpathUri, className, "constructor") { path ->
        if (path.extension.equals("java", ignoreCase = true)) {
            javaSourceInspector.inspectConstructor(path, className, parameterCount, parameterTypes)
        } else {
            null
        }
    }

    override suspend fun navigateToFieldSource(
        classpathUri: URI,
        className: String,
        fieldName: String,
    ): SourceNavigator.SourceResult = navigateToMemberSource(classpathUri, className, "field $fieldName") { path ->
        when {
            path.extension.equals("java", ignoreCase = true) ->
                javaSourceInspector.inspectField(path, className, fieldName)
            path.extension.equals("groovy", ignoreCase = true) -> {
                val escapedFieldName = Regex.escape(fieldName)
                val pattern = Regex(
                    """\b(?:def|public|protected|private|static|final|\w+)\s+$escapedFieldName\b(?![\s(]*\()""",
                )
                findPatternInGroovyFile(path, pattern)?.let { buildGroovyInspectionResult(path, it) }
            }
            else -> null
        }
    }

    override suspend fun navigateToAnnotationMemberSource(
        classpathUri: URI,
        className: String,
        memberName: String,
    ): SourceNavigator.SourceResult =
        navigateToMemberSource(classpathUri, className, "annotation member $memberName") { path ->
            if (path.extension.equals("java", ignoreCase = true)) {
                javaSourceInspector.inspectAnnotationMember(path, className, memberName)
            } else {
                null
            }
        }

    /**
     * Derive Maven coordinates from a JAR file path.
     */
    internal fun deriveCoordinates(jarPath: Path): MavenCoordinates? = deriveMavenCoordinates(jarPath)

    /**
     * Maven coordinates holder.
     */
    data class MavenCoordinates(val groupId: String, val artifactId: String, val version: String)

    /**
     * Get service statistics.
     */
    fun getStatistics(): Map<String, Any> = mapOf(
        "extractorStats" to sourceExtractor.getStatistics(),
    )

    @Suppress("ReturnCount")
    private suspend fun navigateToMemberSource(
        classpathUri: URI,
        className: String,
        memberLabel: String,
        inspect: (Path) -> JavaSourceInspector.InspectionResult?,
    ): SourceNavigator.SourceResult {
        logger.debug { "Navigating to $memberLabel source for: $className from $classpathUri" }

        val resolvedFile = resolveClassSourceFile(classpathUri, className)
        if (resolvedFile is ResolvedClassSource.Binary) return resolvedFile.result
        val location = (resolvedFile as ResolvedClassSource.Located)

        val memberInspection = withContext(ioDispatcher) { inspect(location.path) }
        return if (memberInspection != null) {
            SourceNavigator.SourceResult.SourceLocation(
                uri = location.uri,
                className = className,
                lineNumber = memberInspection.lineNumber,
                documentation = memberInspection.documentation,
            )
        } else {
            logger.debug { "$memberLabel not found in class $className, falling back to class-level navigation" }
            SourceNavigator.SourceResult.SourceLocation(
                uri = location.uri,
                className = className,
                lineNumber = location.fallbackLineNumber,
                documentation = null,
            )
        }
    }

    @Suppress("ReturnCount")
    private suspend fun resolveClassSourceFile(classpathUri: URI, className: String): ResolvedClassSource {
        if (classpathUri.scheme == SCHEME_JRT) {
            return when (val jdkResult = jdkSourceResolver.resolveJdkSource(classpathUri, className)) {
                is SourceNavigator.SourceResult.BinaryOnly -> ResolvedClassSource.Binary(jdkResult)
                is SourceNavigator.SourceResult.SourceLocation -> toLocatedSource(jdkResult)
            }
        }

        // Reuse or extract the source file directly without running class-level JavaParser inspection first.
        sourceExtractor.findSourceForClass(className)?.let { existingSource ->
            val exists = withContext(ioDispatcher) { Files.exists(existingSource) }
            if (exists) {
                return ResolvedClassSource.Located(existingSource.toUri(), existingSource, fallbackLineNumber = null)
            }
        }

        val jarPath = extractJarPathFromUri(classpathUri) ?: return ResolvedClassSource.Binary(
            SourceNavigator.SourceResult.BinaryOnly(classpathUri, className, "Could not extract JAR path from URI"),
        )
        val sourceJarPath = resolveSourceJar(jarPath) ?: return ResolvedClassSource.Binary(
            SourceNavigator.SourceResult.BinaryOnly(
                classpathUri,
                className,
                "Source JAR not available for ${jarPath.fileName}",
            ),
        )
        val extracted = withContext(ioDispatcher) { sourceExtractor.extractClass(sourceJarPath, className) }
        return if (extracted != null) {
            ResolvedClassSource.Located(extracted.toUri(), extracted, fallbackLineNumber = null)
        } else {
            ResolvedClassSource.Binary(
                SourceNavigator.SourceResult.BinaryOnly(
                    classpathUri,
                    className,
                    "Class $className not found in extracted sources",
                ),
            )
        }
    }

    private fun toLocatedSource(location: SourceNavigator.SourceResult.SourceLocation): ResolvedClassSource = try {
        ResolvedClassSource.Located(location.uri, Path.of(location.uri), location.lineNumber)
    } catch (_: IllegalArgumentException) {
        ResolvedClassSource.Binary(
            SourceNavigator.SourceResult.BinaryOnly(location.uri, location.className, "Invalid source URI"),
        )
    } catch (_: FileSystemNotFoundException) {
        ResolvedClassSource.Binary(
            SourceNavigator.SourceResult.BinaryOnly(location.uri, location.className, "Unsupported source filesystem"),
        )
    }

    private sealed interface ResolvedClassSource {
        data class Located(val uri: URI, val path: Path, val fallbackLineNumber: Int?) : ResolvedClassSource
        data class Binary(val result: SourceNavigator.SourceResult.BinaryOnly) : ResolvedClassSource
    }

    private suspend fun resolveSourceJar(binaryJarPath: Path): Path? {
        val coords = deriveCoordinates(binaryJarPath)
        if (coords != null) {
            try {
                val sourceJar = sourceResolver.resolveSourceJar(coords.groupId, coords.artifactId, coords.version)
                if (sourceJar != null) {
                    logger.debug { "Resolved source JAR via Maven: $sourceJar" }
                    return sourceJar
                }
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // External SourceArtifactResolver boundary; fall back to adjacent source JAR on resolver errors.
                rethrowIfCancellationOrError(e)
                logger.debug(e) { "Failed to resolve source JAR from Maven: ${e.message}" }
            }
        } else {
            logger.debug { "Could not derive Maven coordinates from $binaryJarPath; skipping remote source lookup" }
        }

        val adjacentSource = withContext(ioDispatcher) { findAdjacentSourceJarPath(binaryJarPath) }
        if (adjacentSource != null) {
            logger.debug { "Found adjacent source JAR: $adjacentSource" }
            return adjacentSource
        }

        logger.debug { "No source JAR found for: $binaryJarPath" }
        return null
    }

    private fun inspectClassDefinition(sourcePath: Path, className: String): JavaSourceInspector.InspectionResult? =
        when {
            sourcePath.extension.equals("java", ignoreCase = true) ->
                javaSourceInspector.inspectClass(sourcePath, className)
            sourcePath.extension.equals("groovy", ignoreCase = true) ->
                findGroovyClassLineNumber(sourcePath, className)?.let { lineNumber ->
                    logger.info { "Resolved Groovy class $className at $sourcePath:$lineNumber" }
                    buildGroovyInspectionResult(sourcePath, lineNumber)
                }
            else -> {
                logger.debug { "Skipping Java inspection for non-Java source: $sourcePath" }
                null
            }
        }

    // TODO(#867): Replace regex-based Groovy parsing with AST-based approach for accuracy
    private fun findGroovyClassLineNumber(sourcePath: Path, className: String): Int? {
        val simpleName = className.substringAfterLast('.').substringAfterLast('$')
        val escapedName = Regex.escape(simpleName)
        val pattern = Regex("""\b(class|@?interface|trait|enum)\s+$escapedName\b""")
        return findPatternInGroovyFile(sourcePath, pattern)
    }

    private fun findGroovyMethodLineNumber(sourcePath: Path, methodName: String): Int? {
        val escapedMethodName = Regex.escape(methodName)
        val pattern = Regex(
            """\b(?:def|public|protected|private|static|final|synchronized|abstract|native|strictfp|void|\w+)\s+""" +
                """$escapedMethodName\s*\(""",
        )
        return findPatternInGroovyFile(sourcePath, pattern)
    }
}
