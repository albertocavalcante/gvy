// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics

import java.lang.constant.ClassDesc

/**
 * A binary name with dotted packages. These types tag the spelling at compiler and index boundaries.
 * A dollar sign alone cannot tell us whether a class is nested. Use [sourceSimpleName] for declarations.
 */
@JvmInline
value class QualifiedClassName(val value: String) {
    fun toInternal(): InternalClassName = InternalClassName(value.replace('.', '/'))

    /** Remove only the package, preserving array dimensions and any binary nesting. */
    val simpleName: SimpleClassName
        get() = SimpleClassName(value.mapComponent { it.substringAfterLast('.') })

    /** Use only when the caller knows the enclosing class. */
    fun nested(member: SimpleClassName): QualifiedClassName = QualifiedClassName("$value\$${member.value}")
}

/** A name without its package. Groovy's ModuleNode can supply a package with a trailing dot. */
@JvmInline
value class SimpleClassName(val value: String) {
    fun inPackage(packageName: String?): QualifiedClassName {
        val prefix = packageName.orEmpty().removeSuffix(".")
        if (prefix.isEmpty() || value.substringBefore('[') in PRIMITIVE_NAMES) return QualifiedClassName(value)
        return QualifiedClassName(value.mapComponent { "$prefix.$it" })
    }
}

/** With no nesting metadata, show binary nesting as dots up to the first generated segment. */
fun SimpleClassName.displayName(): String {
    val name = if (value.startsWith('[')) arrayDisplayName(value) else value
    if (name.startsWith('$') || '$' !in name) return name
    val segments = name.split('$')
    val generated = segments.withIndex().drop(1).firstOrNull { (_, segment) ->
        segment.firstOrNull()?.let { it.isDigit() || it == '_' || it == '[' } ?: true
    }?.index ?: segments.size
    val named = segments.take(generated).joinToString(".")
    return if (generated < segments.size) named + "$" + segments.drop(generated).joinToString("$") else named
}

// Read the descriptor without loading the class. Keep incomplete editor input intact.
private fun arrayDisplayName(descriptor: String): String {
    // JDK 17 scans past the end when the element is entirely missing.
    val component = descriptor.dropWhile { it == '[' }
    if (component.isEmpty() || component == "L;") return descriptor
    return try {
        ClassDesc.ofDescriptor(descriptor).displayName()
    } catch (_: IllegalArgumentException) {
        descriptor
    }
}

/** Slash-separated name used by the workspace index. No symbol suffix such as `#`. */
@JvmInline
value class InternalClassName(val value: String) {
    fun toQualified(): QualifiedClassName = QualifiedClassName(value.replace('/', '.'))
}

// Groovy also supplies JVM array names. Transform the element of [[Lp.C; and leave [[I alone.
private inline fun String.mapComponent(transform: (String) -> String): String {
    if (!startsWith('[')) return transform(this)
    val element = indexOfFirst { it != '[' }
    if (element < 0 || this[element] != 'L' || !endsWith(';')) return this
    return take(element + 1) + transform(substring(element + 1, lastIndex)) + ";"
}
