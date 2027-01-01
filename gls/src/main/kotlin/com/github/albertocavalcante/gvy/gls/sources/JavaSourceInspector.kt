// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.javaparser.JavaParser
import com.github.javaparser.ParseStart
import com.github.javaparser.ParserConfiguration
import com.github.javaparser.Providers
import com.github.javaparser.ast.CompilationUnit
import com.github.javaparser.ast.body.MethodDeclaration
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path

/**
 * Service to inspect Java source files using JavaParser.
 *
 * Extracts class, method, constructor, field, enum constant, and annotation member definitions, line numbers,
 * and Javadoc documentation from .java files without executing or loading the inspected source.
 */
class JavaSourceInspector internal constructor(private val parserFactory: () -> JavaParser) {
    constructor() : this(::newJavaSourceParser)

    private val logger = KotlinLogging.logger {}

    /**
     * Result of inspecting a Java declaration in a source file.
     */
    data class InspectionResult(
        val lineNumber: Int,
        val documentation: Documentation,
        val definition: SourceDefinition? = null,
    )

    /**
     * Inspect a Java source file to find the definition of the given class.
     */
    @JvmOverloads
    fun inspectClass(sourcePath: Path, className: String, checkCancelled: () -> Unit = {}): InspectionResult? =
        inspectFromFile(sourcePath, "class $className", checkCancelled) { content ->
            val definition = inspectDefinitionFromContent(content, className, sourcePath.toString(), checkCancelled)
                ?: return@inspectFromFile null
            InspectionResult(definition.nameRange.startLine + 1, definition.documentation, definition)
        }

    /**
     * Inspect a Java source file to find the definition of a specific method within a class.
     *
     * When [parameterTypes] is supplied, matches by erased simple parameter types first and falls back to
     * unique [parameterCount] matching; when both are null, retains unique-name matching.
     */
    @JvmOverloads
    fun inspectMethod(
        sourcePath: Path,
        className: String,
        methodName: String,
        parameterCount: Int? = null,
        parameterTypes: List<String>? = null,
    ): InspectionResult? = inspectMethod(
        sourcePath,
        JavaCallableQuery(className, methodName, parameterCount, parameterTypes),
    )

    internal fun inspectMethod(
        sourcePath: Path,
        query: JavaCallableQuery,
        checkCancelled: () -> Unit = {},
    ): InspectionResult? = inspectFromFile(
        sourcePath,
        "method ${query.className}.${query.memberName}",
        checkCancelled,
    ) { content ->
        inspectParsedContent(
            content,
            sourcePath.toString(),
            "method ${query.memberName} in ${query.className}",
            checkCancelled,
        ) { unit ->
            inspectMethodInUnit(unit, query, checkCancelled)
        }
    }

    /**
     * Inspect a Java source file to find a constructor declaration within a class.
     */
    @JvmOverloads
    fun inspectConstructor(
        sourcePath: Path,
        className: String,
        parameterCount: Int? = null,
        parameterTypes: List<String>? = null,
        checkCancelled: () -> Unit = {},
    ): InspectionResult? = inspectFromFile(sourcePath, "constructor $className", checkCancelled) { content ->
        inspectParsedContent(content, sourcePath.toString(), "constructor in $className", checkCancelled) { unit ->
            inspectConstructorInUnit(unit, className, parameterCount, parameterTypes, checkCancelled)
        }
    }

    /**
     * Inspect a Java source file to find a field or enum constant declaration within a class or enum.
     */
    @JvmOverloads
    fun inspectField(
        sourcePath: Path,
        className: String,
        fieldName: String,
        checkCancelled: () -> Unit = {},
    ): InspectionResult? = inspectFromFile(sourcePath, "field $className.$fieldName", checkCancelled) { content ->
        inspectParsedContent(content, sourcePath.toString(), "field $fieldName in $className", checkCancelled) { unit ->
            inspectFieldInUnit(unit, className, fieldName, checkCancelled)
        }
    }

    /**
     * Inspect a Java source file to find an annotation member declaration within an `@interface`.
     */
    @JvmOverloads
    fun inspectAnnotationMember(
        sourcePath: Path,
        className: String,
        memberName: String,
        checkCancelled: () -> Unit = {},
    ): InspectionResult? = inspectFromFile(
        sourcePath,
        "annotation member $className.$memberName",
        checkCancelled,
    ) { content ->
        inspectParsedContent(
            content,
            sourcePath.toString(),
            "annotation member $memberName in $className",
            checkCancelled,
        ) { unit ->
            inspectAnnotationMemberInUnit(unit, className, memberName, checkCancelled)
        }
    }

    /**
     * Inspect Java source content directly (useful for testing).
     */
    fun inspectClassFromContent(
        content: String,
        className: String,
        sourceName: String = "<unknown>",
    ): InspectionResult? {
        val definition = inspectDefinitionFromContent(content, className, sourceName) ?: return null
        return InspectionResult(definition.nameRange.startLine + 1, definition.documentation, definition)
    }

    /** Exact syntactic declaration, including annotation, enum and record declarations. */
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    fun inspectDefinitionFromContent(
        content: String,
        className: String,
        sourceName: String = "<unknown>",
        checkCancelled: () -> Unit = {},
    ): SourceDefinition? {
        checkCancelled()
        if (content.length > MAX_JAVA_PARSE_CHARACTERS) return null
        return try {
            val unit = parseJavaUnit(parserFactory, logger, content, sourceName, checkCancelled) ?: return null
            val declaration = findJavaTypeDeclaration(unit, className, checkCancelled) ?: return null
            val declarationRange = declaration.range.orElse(null)?.toJavaSourceSpan() ?: return null
            val nameRange = declaration.name.range.orElse(null)?.toJavaSourceSpan() ?: return null
            SourceDefinition(declarationRange, nameRange, extractTypeJavadoc(declaration))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            logger.warn(e) { "Failed to inspect Java declaration for $className" }
            null
        }
    }

    /**
     * Inspect Java source content to find a specific method by unique name within a class.
     */
    fun inspectMethodFromContent(
        content: String,
        className: String,
        methodName: String,
        sourceName: String = "<unknown>",
        checkCancelled: () -> Unit = {},
    ): InspectionResult? = inspectParsedContent(
        content,
        sourceName,
        "method $methodName in $className",
        checkCancelled,
    ) { unit ->
        inspectMethodInUnit(unit, JavaCallableQuery(className, methodName), checkCancelled)
    }

    /**
     * Inspect Java source content to find a specific method overload by parameter count and/or simple erased types.
     */
    fun inspectMethodFromContent(
        content: String,
        className: String,
        methodName: String,
        parameterCount: Int?,
        parameterTypes: List<String>? = null,
    ): InspectionResult? = inspectParsedContent(
        content,
        "<unknown>",
        "method $methodName in $className",
        {},
    ) { unit ->
        inspectMethodInUnit(unit, JavaCallableQuery(className, methodName, parameterCount, parameterTypes)) {}
    }

    /**
     * Inspect Java source content to find a constructor by parameter count and/or simple erased types.
     */
    fun inspectConstructorFromContent(
        content: String,
        className: String,
        parameterCount: Int? = null,
        parameterTypes: List<String>? = null,
        sourceName: String = "<unknown>",
    ): InspectionResult? = inspectParsedContent(content, sourceName, "constructor in $className", {}) {
        inspectConstructorInUnit(it, className, parameterCount, parameterTypes) {}
    }

    /**
     * Inspect Java source content to find a field or enum constant within a class or enum.
     */
    fun inspectFieldFromContent(
        content: String,
        className: String,
        fieldName: String,
        sourceName: String = "<unknown>",
    ): InspectionResult? = inspectParsedContent(content, sourceName, "field $fieldName in $className", {}) {
        inspectFieldInUnit(it, className, fieldName) {}
    }

    /**
     * Inspect Java source content to find an annotation member within an `@interface`.
     */
    fun inspectAnnotationMemberFromContent(
        content: String,
        className: String,
        memberName: String,
        sourceName: String = "<unknown>",
    ): InspectionResult? = inspectParsedContent(
        content,
        sourceName,
        "annotation member $memberName in $className",
        {},
    ) { unit ->
        inspectAnnotationMemberInUnit(unit, className, memberName) {}
    }

    /**
     * Extract all method parameters from a Java source file for a specific class.
     */
    fun extractAllMethodParameters(sourcePath: Path, className: String): Map<String, List<String>> {
        if (!Files.exists(sourcePath)) {
            logger.debug { "Source file does not exist: $sourcePath" }
            return emptyMap()
        }

        return try {
            val content = readBoundedJavaSource(sourcePath) ?: return emptyMap()
            extractAllMethodParametersFromContent(content, className, sourcePath.toString())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: IOException) {
            logger.warn(e) { "Failed to extract method parameters from Java source: $sourcePath" }
            emptyMap()
        } catch (e: SecurityException) {
            logger.warn(e) { "Failed to extract method parameters from Java source: $sourcePath" }
            emptyMap()
        }
    }

    /**
     * Extract all method parameters from Java source content directly (useful for testing).
     */
    @Suppress("ReturnCount")
    fun extractAllMethodParametersFromContent(
        content: String,
        className: String,
        sourceName: String = "<unknown>",
        checkCancelled: () -> Unit = {},
    ): Map<String, List<String>> {
        checkCancelled()
        if (content.length > MAX_JAVA_PARSE_CHARACTERS) return emptyMap()
        return try {
            val compilationUnit = parseJavaUnit(parserFactory, logger, content, sourceName, checkCancelled)
                ?: return emptyMap()
            val classDecl = findJavaTypeDeclaration(compilationUnit, className, checkCancelled) ?: return emptyMap()

            val result = mutableMapOf<String, List<String>>()
            classDecl.members.filterIsInstance<MethodDeclaration>().forEach { method ->
                checkCancelled()
                val paramTypes = method.parameters.map(::normalizeParameterType)
                val paramNames = method.parameters.map { it.nameAsString }
                if (paramNames.isNotEmpty()) {
                    result["${method.nameAsString}(${paramTypes.joinToString(",")})"] = paramNames
                }
            }

            logger.debug { "Extracted ${result.size} methods from class $className in $sourceName" }
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // JavaParser boundary: third-party sources may trigger unexpected parser runtime errors
            logger.warn(e) { "Failed to extract method parameters from $className" }
            emptyMap()
        }
    }

    private fun inspectFromFile(
        sourcePath: Path,
        targetLabel: String,
        checkCancelled: () -> Unit = {},
        inspect: (String) -> InspectionResult?,
    ): InspectionResult? {
        checkCancelled()
        if (!Files.exists(sourcePath)) {
            logger.debug { "Source file does not exist: $sourcePath" }
            return null
        }
        return try {
            val content = readBoundedJavaSource(sourcePath) ?: return null
            checkCancelled()
            inspect(content)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: IOException) {
            logger.warn(e) { "Failed to inspect $targetLabel in Java source: $sourcePath" }
            null
        } catch (e: SecurityException) {
            logger.warn(e) { "Failed to inspect $targetLabel in Java source: $sourcePath" }
            null
        }
    }

    private fun inspectParsedContent(
        content: String,
        sourceName: String,
        targetLabel: String,
        checkCancelled: () -> Unit,
        inspect: (CompilationUnit) -> InspectionResult?,
    ): InspectionResult? {
        checkCancelled()
        if (content.length > MAX_JAVA_PARSE_CHARACTERS) return null
        return try {
            parseJavaUnit(parserFactory, logger, content, sourceName, checkCancelled)?.let(inspect)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // JavaParser boundary: third-party sources may trigger unexpected parser runtime errors
            logger.warn(e) { "Failed to inspect $targetLabel" }
            null
        }
    }
}

private const val PROBLEM_PREVIEW_LIMIT = 3

private fun parseJavaUnit(
    parserFactory: () -> JavaParser,
    logger: io.github.oshai.kotlinlogging.KLogger,
    content: String,
    sourceName: String,
    checkCancelled: () -> Unit,
): CompilationUnit? {
    val parsed = CancellableSourceReader(StringReader(content), checkCancelled).use { reader ->
        val result = parserFactory().parse(ParseStart.COMPILATION_UNIT, Providers.provider(reader))
        reader.cancellation?.let { throw it }
        result
    }
    checkCancelled()
    if (!parsed.isSuccessful) {
        logger.debug {
            "Failed to parse Java source $sourceName: " +
                parsed.problems.take(PROBLEM_PREVIEW_LIMIT).joinToString("; ") { it.message }
        }
        return null
    }
    return parsed.result.orElse(null)
}

private fun newJavaSourceParser(): JavaParser = JavaParser(
    ParserConfiguration().apply {
        setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
        setAttributeComments(true)
        setTabSize(1)
    },
)
