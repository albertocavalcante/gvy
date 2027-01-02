// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.documentation

import com.github.albertocavalcante.gvy.gls.providers.hover.displayArgument
import com.github.albertocavalcante.gvy.semantics.SimpleClassName
import com.github.albertocavalcante.gvy.semantics.displayName
import com.github.albertocavalcante.gvy.semantics.native.displayName
import com.github.albertocavalcante.gvy.semantics.native.displayNameWithArguments
import com.github.albertocavalcante.gvy.semantics.native.displayText
import com.github.albertocavalcante.gvy.semantics.native.displayType
import com.github.albertocavalcante.gvy.semantics.native.isGroovyTrait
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
        val omitDefaultPublic: Boolean = false,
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
            val mods = formatModifiers(displayModifiers, options.omitDefaultPublic)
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
    fun formatClass(classNode: ClassNode, options: Options = Options()): String = buildString {
        // Annotations (omit Groovy's synthetic @Trait marker when emitting `trait `)
        val displayAnnotations = if (classNode.isGroovyTrait()) {
            classNode.annotations.filterNot { ann ->
                val annClass = ann.classNode
                annClass.name == "groovy.transform.Trait" || (!annClass.isResolved && annClass.name == "Trait")
            }
        } else {
            classNode.annotations
        }
        appendAnnotations(displayAnnotations, options, "\n")

        // Modifiers
        if (options.showModifiers) {
            val mods = formatModifiers(classDisplayModifiers(classNode), options.omitDefaultPublic)
            if (mods.isNotBlank()) {
                append(mods)
                append(" ")
            }
        }

        // Class type
        append(classKindPrefix(classNode, options))

        // Class name
        append(classNode.declarationName())

        // Generic type parameters
        if (classNode.genericsTypes != null && classNode.genericsTypes.isNotEmpty()) {
            append(formatTypeParameters(classNode.genericsTypes.toList()))
        }

        // Extends clause
        classNode.superClass
            ?.takeIf { shouldShowSuperClass(classNode, it) }
            ?.let { superClass ->
                append(" extends ")
                append(formatType(superClass))
            }

        // Implements clause (or extends for non-trait interfaces)
        val interfaces = visibleInterfaces(classNode)
        if (interfaces.isNotEmpty()) {
            val isPlainInterface = classNode.isInterface && !classNode.isGroovyTrait()
            append(if (isPlainInterface) " extends " else " implements ")
            append(interfaces.joinToString(", ") { formatType(it) })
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
            val mods = formatModifiers(field.modifiers, options.omitDefaultPublic)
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
            append(formatInitialValue(field.initialExpression as? ConstantExpression, field.initialExpression.text))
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
            append(formatInitialValue(param.initialExpression as? ConstantExpression, param.initialExpression.text))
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
    private fun formatTypeParameters(typeParams: List<GenericsType>): String =
        if (typeParams.isEmpty()) "" else typeParams.joinToString(", ", "<", ">") { it.displayText() }

    /** A type as source writes it, with its type arguments: `Map<String, List<Integer>>`, `List<String>[]`. */
    fun formatType(type: ClassNode): String = type.displayNameWithArguments()

    /**
     * Format modifiers (public, private, static, final, etc.).
     */
    private fun formatModifiers(modifiers: Int, omitDefaultPublic: Boolean = false): String {
        val parts = mutableListOf<String>()
        if (Modifier.isPublic(modifiers) && !omitDefaultPublic) parts += "public"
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
                appendAnnotation(annotation)
                append(trailing)
            }
        }
    }
}

internal fun formatAnnotationValue(value: Any?): String? = (value as? AnnotationNode)?.let { nested ->
    buildString { appendAnnotation(nested) }
}

private fun StringBuilder.appendAnnotation(annotation: AnnotationNode) {
    append("@${annotation.classNode.displayName()}")
    if (annotation.members.isNotEmpty()) {
        append("(")
        append(
            annotation.members.entries.joinToString(", ") { (key, value) ->
                "$key = ${value.displayArgument()}"
            },
        )
        append(")")
    }
}

private fun classDisplayModifiers(classNode: ClassNode): Int {
    // Classfile ACC_SUPER (0x0020) shares its bit value with Modifier.SYNCHRONIZED.
    val withoutSuperBit = classNode.modifiers and Modifier.SYNCHRONIZED.inv()
    return when {
        classNode.isAnnotationDefinition || classNode.isInterface || classNode.isGroovyTrait() ->
            withoutSuperBit and Modifier.ABSTRACT.inv()
        classNode.isEnum ->
            withoutSuperBit and (Modifier.FINAL or Modifier.ABSTRACT).inv()
        else -> withoutSuperBit
    }
}

private fun classKindPrefix(classNode: ClassNode, options: SignatureFormatter.Options): String = when {
    classNode.isAnnotationDefinition -> "@interface "
    classNode.isGroovyTrait() -> "trait "
    classNode.isInterface -> "interface "
    classNode.isEnum -> "enum "
    classNode.isAbstract && !options.showModifiers -> "abstract class "
    else -> "class "
}

private fun shouldShowSuperClass(classNode: ClassNode, superClass: ClassNode): Boolean =
    superClass.name != "java.lang.Object" &&
        superClass.name != "groovy.lang.Script" &&
        !(classNode.isEnum && superClass.name == "java.lang.Enum")

private fun visibleInterfaces(classNode: ClassNode): List<ClassNode> = classNode.interfaces.filterNot { iface ->
    classNode.isAnnotationDefinition && iface.name == "java.lang.annotation.Annotation"
}

private fun formatInitialValue(constant: ConstantExpression?, fallbackText: String): String =
    if (constant != null && constant.value is String) {
        FormatHelper.inspect(constant.value)
    } else {
        fallbackText
    }

/** A decompiled node can report isResolved even though asking for its JVM class would load a dependency. */
private fun ClassNode.declarationName(): String {
    val node = redirect()
    if (node.module != null || node.outerClass != null) return node.sourceSimpleName()
    return SimpleClassName(node.nameWithoutPackage).displayName().substringAfterLast('.')
}
