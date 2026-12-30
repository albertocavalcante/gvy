// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import com.github.albertocavalcante.groovyparser.api.AnalysisCompilerPolicy
import com.github.albertocavalcante.groovyparser.api.GroovySourceNesting
import com.github.albertocavalcante.groovyparser.api.internal.ast.isScriptSafe
import com.github.albertocavalcante.gvy.common.text.ShebangUtils
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.MultipleCompilationErrorsException
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.control.messages.SyntaxErrorMessage
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Represents a reference to a Jenkins shared library in a Jenkinsfile.
 */
data class LibraryReference(val name: String, val version: String? = null)

/**
 * Parses @Library annotations and library() calls from Jenkinsfile source.
 */
class LibraryParser {
    private val logger = KotlinLogging.logger {}

    companion object {
        private const val MAX_PARSING_ATTEMPTS = 5
        private const val MAX_NESTING = 100
        private const val LIBRARY_METHOD = "library"
        private const val IDENTIFIER_ARG = "identifier"
    }

    /**
     * Parses library references from Jenkinsfile source code.
     */
    fun parseLibraries(source: String): List<LibraryReference> {
        if (GroovySourceNesting.scan(source, MAX_NESTING).exceededAt != null) {
            logger.warn {
                "Skipping Jenkinsfile library parsing: nesting exceeds maximum supported depth ($MAX_NESTING)"
            }
            return emptyList()
        }
        var currentSource = source
        var result: List<LibraryReference> = emptyList()
        var finished = false

        repeat(MAX_PARSING_ATTEMPTS) { attemptIndex ->
            if (finished) return@repeat

            val attemptNumber = attemptIndex + 1
            val parseResult = runCatching { extractLibraries(parseToAst(currentSource)) }
            parseResult.getOrNull()?.let { libraries ->
                result = libraries
                finished = true
                return@repeat
            }

            val failure = parseResult.exceptionOrNull() ?: return@repeat
            if (failure is Error) throw failure

            when (failure) {
                is MultipleCompilationErrorsException -> {
                    val newSource = tryRecoverFromError(currentSource, failure)
                    if (newSource == null || newSource == currentSource) {
                        logger.warn { "Unrecoverable parsing error in Jenkinsfile: ${failure.message}" }
                        finished = true
                        return@repeat
                    }

                    currentSource = newSource
                    logger.info { "Retrying parsing after stripping invalid lines (Attempt $attemptNumber)" }
                }

                else -> {
                    logger.warn(failure) { "Failed to parse libraries from Jenkinsfile" }
                    finished = true
                }
            }
        }

        return result
    }

    private fun tryRecoverFromError(source: String, e: MultipleCompilationErrorsException): String? {
        val lines = source.lines().toMutableList()
        val errorCollector = e.errorCollector
        var changed = false

        errorCollector.errors?.filterIsInstance<SyntaxErrorMessage>()
            ?.forEach { message ->
                val cause = message.cause // Now safely accessible as SyntaxException
                val line = cause.line
                if (line > 0 && line <= lines.size) {
                    // Blank out the offending line to preserve line numbers for other nodes
                    lines[line - 1] = ""
                    changed = true
                }
            }

        return if (changed) lines.joinToString("\n") else null
    }

    private fun parseToAst(source: String): ModuleNode {
        val config = CompilerConfiguration().also(AnalysisCompilerPolicy::apply)
        val unit = CompilationUnit(config)
        val preprocessed = ShebangUtils.replaceShebangWithEmptyLine(source)
        val sourceUnit = SourceUnit("Jenkinsfile", preprocessed, config, null, unit.errorCollector)
        unit.addSource(sourceUnit)
        unit.compile(Phases.CONVERSION)
        return sourceUnit.ast
    }

    @Suppress("CyclomaticComplexMethod")
    private fun extractLibraries(ast: ModuleNode): List<LibraryReference> {
        val libraries = mutableListOf<LibraryReference>()

        // 1. Extract from @Library annotations on classes (including script class)
        // IMPORTANT: Jenkins only allows @Library before the pipeline definition.
        // If we find them on the script class, valid ones are usually 'top-level'.

        ast.classes?.forEach { classNode ->
            libraries.addAll(extractClassAnnotations(classNode))
            libraries.addAll(extractFieldAnnotations(classNode))

            // Method annotations (like on run()) are usually NOT valid @Library locations for defining shared libs
            // however, local variable declarations in run() (top level script) are valid locations.
            libraries.addAll(extractMethodDeclarationAnnotations(classNode))
        }

        // 2. Extract from @Library annotations on import statements (VALID)
        libraries.addAll(extractImportAnnotations(ast))

        // 3. Extract from library() method calls in script (VALID anywhere in script)
        libraries.addAll(extractLibraryMethodCalls(ast))

        return libraries
    }

    /**
     * Extracts @Library annotations from class-level annotations.
     */
    private fun extractClassAnnotations(classNode: ClassNode): List<LibraryReference> {
        val libraries = mutableListOf<LibraryReference>()
        classNode.annotations?.forEach { annotation ->
            if (isLibraryAnnotation(annotation)) {
                libraries.addAll(extractFromAnnotation(annotation))
            }
        }
        return libraries
    }

    /**
     * Extracts @Library annotations from field declarations (e.g., @Library('utils') _ syntax).
     */
    private fun extractFieldAnnotations(classNode: ClassNode): List<LibraryReference> {
        val libraries = mutableListOf<LibraryReference>()
        classNode.fields?.forEach { field ->
            field.annotations?.forEach { annotation ->
                if (isLibraryAnnotation(annotation)) {
                    libraries.addAll(extractFromAnnotation(annotation))
                }
            }
        }
        return libraries
    }

    /**
     * Extracts @Library annotations from variable declarations within methods.
     */
    private fun extractMethodDeclarationAnnotations(classNode: ClassNode): List<LibraryReference> {
        val libraries = mutableListOf<LibraryReference>()
        classNode.methods?.forEach { method ->
            method.code?.visit(object : CodeVisitorSupport() {
                override fun visitDeclarationExpression(expression: DeclarationExpression) {
                    expression.annotations?.forEach { annotation ->
                        if (isLibraryAnnotation(annotation)) {
                            libraries.addAll(extractFromAnnotation(annotation))
                        }
                    }
                    super.visitDeclarationExpression(expression)
                }
            })
        }
        return libraries
    }

    /**
     * Extracts @Library annotations from package and import statements (regular, star, static, and static star).
     */
    private fun extractImportAnnotations(ast: ModuleNode): List<LibraryReference> {
        val annotated = sequenceOf(
            ast.`package`?.annotations.orEmpty().asSequence(),
            ast.imports.orEmpty().asSequence().flatMap { it.annotations.orEmpty().asSequence() },
            ast.starImports.orEmpty().asSequence().flatMap { it.annotations.orEmpty().asSequence() },
            ast.staticImports?.values.orEmpty().asSequence().flatMap { it.annotations.orEmpty().asSequence() },
            ast.staticStarImports?.values.orEmpty().asSequence().flatMap { it.annotations.orEmpty().asSequence() },
        ).flatten()
        return annotated
            .filter(::isLibraryAnnotation)
            .flatMap { extractFromAnnotation(it).asSequence() }
            .toList()
    }

    /**
     * Extracts library references from implicit-`this` and explicit-`this` `library(...)` calls anywhere in the
     * script, skipping scripts that declare their own `library(...)` helper method.
     */
    private fun extractLibraryMethodCalls(ast: ModuleNode): List<LibraryReference> {
        val scriptClasses = ast.classes.orEmpty().filter { it.isScriptSafe() }
        if (scriptClasses.any { cls -> cls.methods.orEmpty().any { it.name == LIBRARY_METHOD } }) {
            return emptyList()
        }
        val libraries = mutableListOf<LibraryReference>()
        val seenCalls = Collections.newSetFromMap(IdentityHashMap<MethodCallExpression, Boolean>())
        val visitor = object : CodeVisitorSupport() {
            override fun visitMethodCallExpression(call: MethodCallExpression) {
                if (seenCalls.add(call) && isScriptLibraryCall(call)) {
                    extractFromMethodCall(call)?.let(libraries::add)
                }
                super.visitMethodCallExpression(call)
            }
        }
        ast.statementBlock?.visit(visitor)
        scriptClasses.forEach { scriptClass ->
            scriptClass.methods.orEmpty().forEach { method -> method.code?.visit(visitor) }
            scriptClass.fields.orEmpty().forEach { field -> field.initialExpression?.visit(visitor) }
        }
        return libraries
    }

    private fun isScriptLibraryCall(call: MethodCallExpression): Boolean {
        val isScriptThis = call.isImplicitThis ||
            (call.objectExpression !is ConstantExpression && call.objectExpression.text == "this")
        return isScriptThis && call.methodAsString == LIBRARY_METHOD && !call.isSafe && !call.isSpreadSafe
    }

    private fun isLibraryAnnotation(annotation: AnnotationNode): Boolean = annotation.classNode.name == "Library" ||
        annotation.classNode.name.endsWith(".Library")

    @Suppress("NestedBlockDepth")
    private fun extractFromAnnotation(annotation: AnnotationNode): List<LibraryReference> {
        val libraries = mutableListOf<LibraryReference>()

        // Check for value member (single string or list)
        when (val valueMember = annotation.getMember("value")) {
            is ConstantExpression -> {
                parseLibraryString(valueMember.text)?.let { libraries.add(it) }
            }

            is ListExpression -> {
                valueMember.expressions.forEach { expr ->
                    if (expr is ConstantExpression) {
                        parseLibraryString(expr.text)?.let { libraries.add(it) }
                    }
                }
            }
        }

        return libraries
    }

    private fun extractFromMethodCall(call: MethodCallExpression): LibraryReference? {
        val args = call.arguments
        val expressions = (args as? ArgumentListExpression)?.expressions
            ?: invokeNoArgMethod(args, "getExpressions") as? List<*>
        val firstArg = expressions?.firstOrNull() ?: args
        val raw = when (firstArg) {
            is ConstantExpression -> firstArg.value as? String
            else -> extractNamedIdentifier(firstArg)
        }
        return raw?.let(::parseLibraryString)
    }

    private fun extractNamedIdentifier(arg: Any): String? {
        val entries = invokeNoArgMethod(arg, "getMapEntryExpressions") as? List<*> ?: return null
        return entries.firstNotNullOfOrNull(::extractIdentifierEntryValue)
    }

    private fun extractIdentifierEntryValue(entry: Any?): String? {
        val key = entry?.let { invokeNoArgMethod(it, "getKeyExpression") } as? ConstantExpression
        if (key?.value != IDENTIFIER_ARG) return null
        val value = invokeNoArgMethod(entry, "getValueExpression") as? ConstantExpression
        return value?.value as? String
    }

    private fun invokeNoArgMethod(target: Any, methodName: String): Any? {
        val method = target.javaClass.methods.firstOrNull { it.name == methodName && it.parameterCount == 0 }
            ?: return null
        return try {
            method.invoke(target)
        } catch (_: ReflectiveOperationException) {
            null
        }
    }

    /**
     * Parses a library string like "name@version" into a LibraryReference.
     */
    private fun parseLibraryString(libraryString: String): LibraryReference? {
        if (libraryString.isBlank()) return null

        val parts = libraryString.split("@", limit = 2)
        return when (parts.size) {
            1 -> LibraryReference(parts[0].trim())
            2 -> LibraryReference(parts[0].trim(), parts[1].trim())
            else -> null
        }
    }
}
