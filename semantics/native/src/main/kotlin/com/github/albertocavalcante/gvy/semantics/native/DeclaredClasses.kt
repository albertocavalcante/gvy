// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.gvy.semantics.db.ClosureCallOverrides
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.ResolveVisitor

/**
 * What the classes of one source offer to the compiles of other sources, without holding their syntax tree.
 *
 * @property packageName the package of the source, empty for the default one
 * @property topLevelNames the simple names of its top-level classes
 * @property classNames the simple names of all its classes, nested ones too
 * @property supertypes for each class with supertypes, by simple name (an anonymous one by its full name), the names
 *   those may have. They are not resolved: a name that a star import may complete is listed once for each way
 * @property redirecting classes declaring a possible redirect, even when only a subclass has a relevant supertype. See
 *   [ClosureCallOverrides]
 */
data class DeclaredClasses(
    val packageName: String,
    val topLevelNames: Set<String>,
    val classNames: Set<String> = topLevelNames,
    val supertypes: Map<String, Set<String>> = emptyMap(),
    val redirecting: Set<String> = emptySet(),
) {
    companion object {
        /** The packages Groovy imports into every source, so their classes need no import. */
        val DEFAULT_PACKAGES: Set<String> = ResolveVisitor.DEFAULT_IMPORTS.mapTo(HashSet()) { it.removeSuffix(".") }

        /** The facts of a source declaring [classes], or null when there are none. */
        fun of(classes: List<ClassNode>): DeclaredClasses? = classes.firstOrNull()?.let { first ->
            val derived = classes.filter { supertypesOf(it).isNotEmpty() }
            DeclaredClasses(
                packageName = first.packageName.orEmpty(),
                topLevelNames = classes.filter { it.outerClass == null }.mapTo(HashSet()) { it.nameWithoutPackage },
                classNames = classes.mapTo(HashSet()) { simpleName(it.name) },
                supertypes = derived.groupBy(::keyOf, ::supertypesOf).mapValues { (_, names) ->
                    names.flatMapTo(HashSet()) { it }
                },
                redirecting = classes.filter(ClosureCallOverrides::mayOverride).mapTo(HashSet(), ::keyOf),
            )
        }

        /** What Groovy makes a class extend and implement when its source says nothing. */
        private val GIVEN_BY_GROOVY = setOf("java.lang.Object", "groovy.lang.GroovyObject")

        /** The last part of a qualified or nested class name: `C` for `a.B.C` and for `a.B$C`. */
        fun simpleName(name: String): String = name.substringAfterLast('.').substringAfterLast('$')

        /** The simple name of [type], or the full one of an anonymous class, which has none (`a.B$1`). */
        private fun keyOf(type: ClassNode): String =
            simpleName(type.name).let { if (it.first().isDigit()) type.name else it }

        private fun supertypesOf(type: ClassNode): Set<String> =
            (listOfNotNull(type.unresolvedSuperClass) + type.unresolvedInterfaces).map { it.name }
                .filterNot { it in GIVEN_BY_GROOVY }
                .flatMapTo(HashSet()) { possibleNames(it, type.module) }

        /** What [name] can stand for in [module]: the class imported under that name, or one of a star import. */
        private fun possibleNames(name: String, module: ModuleNode?): Set<String> {
            val imported = module?.getImportType(name)?.name
            return when {
                imported != null -> setOf(imported)
                '.' in name -> setOf(name)
                else -> module?.starImports.orEmpty().mapTo(hashSetOf(name)) { it.packageName + name }
            }
        }
    }
}
