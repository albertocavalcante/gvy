// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.documentation

import com.github.albertocavalcante.gvy.semantics.SimpleClassName
import com.github.albertocavalcante.gvy.semantics.displayName
import com.github.albertocavalcante.gvy.semantics.native.displayName
import com.github.albertocavalcante.gvy.semantics.native.displayType
import com.github.albertocavalcante.gvy.semantics.sourceSimpleName
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ConstructorNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.GenericsType
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.runtime.FormatHelper
import java.lang.reflect.Modifier

/**
 * Formats Groovy AST nodes into rich, readable signatures for hover display.
 *
 * Features:
 * - Access modifiers (public, private, protected, package-private)
 * - Static/final/abstract markers
 * - Generic type parameters with bounds
 * - Annotations on types and parameters
 * - Default parameter values
 * - Thrown exceptions
 * - Configurable line breaking for long signatures
 */
object SignatureFormatter {
    data class Options(
        val showModifiers: Boolean = true,
        val showAnnotations: Boolean = true,
        val showDefaultValues: Boolean = true,
        val showThrows: Boolean = true,
        val maxLineLength: Int = 80,
        // Break params to multiple lines if long
        val multilineParams: Boolean = true,
    )

    /**
     * Format a method signature with full details.
     *
     * @param method The method node to format
     * @param options Formatting options
     * @param displayModifiers Modifiers to display without mutating the compiler-owned method
     * @return Formatted method signature
     */
    fun formatMethod(
        method: MethodNode,
        options: Options = Options(),
        displayModifiers: Int = method.modifiers,
    ): String = buildString {
        // Annotations
        appendAnnotations(method.annotations, options, "\n")

        // Modifiers
        if (options.showModifiers) {
            val mods = formatModifiers(displayModifiers)
            if (mods.isNotBlank()) {
                append(mods)
                append(" ")
            }
        }

        // Generic type parameters
        if (method.genericsTypes != null && method.genericsTypes.isNotEmpty()) {
            append(formatTypeParameters(method.genericsTypes.toList()))
            append(" ")
        }

        // A constructor is written as its class is declared, and has no return type.
        if (method is ConstructorNode) {
            append(method.declaringClass?.declarationName() ?: method.name)
        } else {
            append(formatType(method.returnType))
            append(" ")
            append(method.name)
        }

        // Parameters
        val formattedParams = formatParameters(method.parameters, options)
        val paramsOneline = formattedParams.joinToString(", ")
        val signatureLength = length + paramsOneline.length + 2 // +2 for parentheses

        if (options.multilineParams && signatureLength > options.maxLineLength && method.parameters.size > 1) {
            append("(\n")
            formattedParams.forEachIndexed { index, param ->
                append("    ")
                append(param)
                if (index < formattedParams.size - 1) {
                    append(",")
                }
                append("\n")
            }
            append(")")
        } else {
            append("(")
            append(paramsOneline)
            append(")")
        }

        // Throws clause
        if (options.showThrows && method.exceptions != null && method.exceptions.isNotEmpty()) {
            append(" throws ")
            append(method.exceptions.joinToString(", ") { it.displayName() })
        }
    }

    /**
     * Format a class signature with full details.
     *
     * @param classNode The class node to format
     * @param options Formatting options
     * @return Formatted class signature
     */
    @Suppress("CyclomaticComplexMethod") // Complexity 15 - class signature formatting requires conditionals
    fun formatClass(classNode: ClassNode, options: Options = Options()): String = buildString {
        // Annotations
        appendAnnotations(classNode.annotations, options, "\n")

        // Modifiers
        if (options.showModifiers) {
            val mods = formatModifiers(classNode.modifiers)
            if (mods.isNotBlank()) {
                append(mods)
                append(" ")
            }
        }

        // Class type
        when {
            classNode.isInterface -> append("interface ")
            classNode.isEnum -> append("enum ")
            classNode.isAnnotationDefinition -> append("@interface ")
            classNode.isAbstract && !options.showModifiers -> append("abstract class ")
            else -> append("class ")
        }

        // Class name
        append(classNode.declarationName())

        // Generic type parameters
        if (classNode.genericsTypes != null && classNode.genericsTypes.isNotEmpty()) {
            append(formatTypeParameters(classNode.genericsTypes.toList()))
        }

        // Extends clause
        classNode.superClass?.let { superClass ->
            if (superClass.name != "java.lang.Object" && superClass.name != "groovy.lang.Script") {
                append(" extends ")
                append(formatType(superClass))
            }
        }

        // Implements clause
        if (classNode.interfaces.isNotEmpty()) {
            append(" implements ")
            append(classNode.interfaces.joinToString(", ") { formatType(it) })
        }
    }

    /**
     * Format a field signature with full details.
     *
     * @param field The field node to format
     * @param options Formatting options
     * @return Formatted field signature
     */
    fun formatField(field: FieldNode, options: Options = Options()): String = buildString {
        // Annotations
        appendAnnotations(field.annotations, options, " ")

        // Modifiers
        if (options.showModifiers) {
            val mods = formatModifiers(field.modifiers)
            if (mods.isNotBlank()) {
                append(mods)
                append(" ")
            }
        }

        // Type
        append(formatType(field.type))
        append(" ")

        // Field name
        append(field.name)

        // Initial value
        if (options.showDefaultValues && field.initialExpression != null) {
            append(" = ")
            append(field.initialExpression.text)
        }
    }

    /**
     * Format a parameter with full details.
     *
     * @param param The parameter to format
     * @param options Formatting options
     * @return Formatted parameter
     */
    fun formatParameter(param: Parameter, options: Options = Options()): String = buildString {
        // Annotations
        appendAnnotations(param.annotations, options, " ")

        // Type
        append(param.displayType(::formatType))
        append(" ")

        // Parameter name
        append(param.name)

        // Default value
        if (options.showDefaultValues && param.hasInitialExpression()) {
            append(" = ")
            val initial = param.initialExpression
            append(
                if (initial is ConstantExpression &&
                    initial.value is String
                ) {
                    FormatHelper.inspect(initial.value)
                } else {
                    initial.text
                },
            )
        }
    }

    /**
     * Format method parameters as a list of strings.
     */
    private fun formatParameters(params: Array<Parameter>, options: Options): List<String> =
        params.map { formatParameter(it, options) }

    /**
     * Format generic type parameters.
     * Examples:
     * - <T>
     * - <T extends Comparable<T>>
     * - <K, V>
     * - <T extends Serializable & Comparable<T>>
     */
    private fun formatTypeParameters(typeParams: List<GenericsType>): String {
        if (typeParams.isEmpty()) return ""

        return buildString {
            append("<")
            append(typeParams.joinToString(", ") { formatGenericType(it) })
            append(">")
        }
    }

    /**
     * Format a single generic type with bounds.
     */
    private fun formatGenericType(genericsType: GenericsType): String = buildString {
        // A concrete argument is a type of its own and may carry arguments: `Map<String, List<Integer>>`.
        val concrete = genericsType.type?.takeUnless { genericsType.isPlaceholder || genericsType.isWildcard }
        if (concrete != null) return formatType(concrete)
        append(genericsType.name)

        // Upper bounds (extends)
        if (genericsType.upperBounds != null && genericsType.upperBounds.isNotEmpty()) {
            val bounds = genericsType.upperBounds.filter { it.name != "java.lang.Object" }
            if (bounds.isNotEmpty()) {
                append(" extends ")
                append(bounds.joinToString(" & ") { formatType(it) })
            }
        }

        // Lower bounds (super)
        if (genericsType.lowerBound != null) {
            append(" super ")
            append(formatType(genericsType.lowerBound))
        }

        // Wildcard
        if (genericsType.isWildcard && genericsType.upperBounds == null && genericsType.lowerBound == null) {
            return "?"
        }
    }

    /**
     * A type as source writes it, with its type arguments.
     * Examples:
     * - String
     * - List<String>
     * - Map<String, List<Integer>>
     * - List<String>[]
     */
    fun formatType(type: ClassNode): String {
        if (type.isArray) return formatType(type.componentType) + "[]"
        val arguments = type.genericsTypes?.takeIf { it.isNotEmpty() } ?: return type.displayName()
        return type.displayName() + arguments.joinToString(", ", "<", ">") { formatGenericType(it) }
    }

    /**
     * Format modifiers (public, private, static, final, etc.).
     */
    private fun formatModifiers(modifiers: Int): String {
        val parts = mutableListOf<String>()
        if (Modifier.isPublic(modifiers)) parts += "public"
        if (Modifier.isPrivate(modifiers)) parts += "private"
        if (Modifier.isProtected(modifiers)) parts += "protected"
        if (Modifier.isStatic(modifiers)) parts += "static"
        if (Modifier.isFinal(modifiers)) parts += "final"
        if (Modifier.isAbstract(modifiers)) parts += "abstract"
        if (Modifier.isSynchronized(modifiers)) parts += "synchronized"
        if (Modifier.isVolatile(modifiers)) parts += "volatile"
        if (Modifier.isTransient(modifiers)) parts += "transient"
        return parts.joinToString(" ")
    }

    /**
     * Helper function to append formatted annotations to a StringBuilder.
     */
    private fun StringBuilder.appendAnnotations(
        annotations: List<AnnotationNode>,
        options: Options,
        trailing: String,
    ) {
        if (options.showAnnotations && annotations.isNotEmpty()) {
            annotations.forEach { annotation ->
                append("@${annotation.classNode.displayName()}")
                if (annotation.members.isNotEmpty()) {
                    append("(")
                    append(
                        annotation.members.entries.joinToString(", ") { (key, value) ->
                            "$key = ${value.text}"
                        },
                    )
                    append(")")
                }
                append(trailing)
            }
        }
    }
}

/** A decompiled node can report isResolved even though asking for its JVM class would load a dependency. */
private fun ClassNode.declarationName(): String {
    val node = redirect()
    if (node.module != null || node.outerClass != null) return node.sourceSimpleName()
    return SimpleClassName(node.nameWithoutPackage).displayName().substringAfterLast('.')
}
