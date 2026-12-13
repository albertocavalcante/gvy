// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics

/** Keep Groovy snippets, editor descriptions and classpath names separate. */
object SemanticTypeFormatter {
    /** Source-style spelling also used by legacy inference callers. */
    fun format(type: SemanticType, options: FormatOptions = FormatOptions.DEFAULT): String =
        render(type, options, TypeNames.DEF)

    fun formatForCompletion(type: SemanticType): String = describe(type)

    fun formatForHover(type: SemanticType): String = describe(type)

    private fun describe(type: SemanticType): String = render(type, FormatOptions.DEFAULT, TypeNames.UNRESOLVED)

    /** Never interpolate a diagnostic label, union or dynamic hint into a declaration. */
    fun formatForDeclaration(type: SemanticType): String = if (canDeclare(type)) format(type) else TypeNames.DEF

    private fun canDeclare(type: SemanticType): Boolean = when (type) {
        is SemanticType.Known -> type.typeArgs.all { it !is SemanticType.Primitive && canDeclare(it) }
        is SemanticType.Primitive -> type.kind != PrimitiveKind.VOID
        is SemanticType.Array -> canDeclare(type.componentType)
        is SemanticType.Dynamic, is SemanticType.Unknown, is SemanticType.Null, is SemanticType.Union -> false
    }

    /** A union has no single class. A dynamic hint or failed inference cannot establish one either. */
    fun formatToFqn(type: SemanticType): String? = when (type) {
        is SemanticType.Known -> type.fqn
        is SemanticType.Primitive -> type.kind.name.lowercase()
        is SemanticType.Array -> formatToFqn(type.componentType)?.let { "$it[]" }
        is SemanticType.Dynamic, is SemanticType.Unknown, is SemanticType.Null, is SemanticType.Union -> null
    }

    private fun render(type: SemanticType, options: FormatOptions, unknown: String): String = when (type) {
        is SemanticType.Known -> {
            val name = if (options.includePackage) type.fqn else QualifiedClassName(type.fqn).simpleName.displayName()
            if (options.includeGenerics && type.typeArgs.isNotEmpty()) {
                type.typeArgs.joinToString(", ", "$name<", ">") { render(it, options, unknown) }
            } else {
                name
            }
        }

        is SemanticType.Primitive -> type.kind.name.lowercase()
        is SemanticType.Dynamic -> type.hint ?: TypeNames.DEF
        is SemanticType.Unknown -> unknown
        is SemanticType.Null -> TypeNames.NULL
        is SemanticType.Union -> type.types.map { render(it, options, unknown) }.sorted().joinToString(" | ")
        is SemanticType.Array -> "${render(type.componentType, options, unknown)}[]"
    }
}

/**
 * Formatting options for SemanticType display.
 *
 * @property includePackage If true, use fully qualified names; if false, use simple names
 * @property includeGenerics If true, include generic type parameters; if false, omit them
 */
data class FormatOptions(val includePackage: Boolean = false, val includeGenerics: Boolean = true) {
    companion object {
        /**
         * Default formatting options: simple names with generics.
         */
        val DEFAULT = FormatOptions(includePackage = false, includeGenerics = true)

        /**
         * Fully qualified formatting: FQNs with generics.
         */
        val FULLY_QUALIFIED = FormatOptions(includePackage = true, includeGenerics = true)

        /**
         * Simple formatting: simple names without generics.
         */
        val SIMPLE = FormatOptions(includePackage = false, includeGenerics = false)
    }
}
