// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.gvy.semantics.db.ClosureCallOverrides
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.control.ResolveVisitor

/**
 * What the classes of one source offer to the compiles of other sources, without holding their syntax tree.
 *
 * @property packageName the package of the source, empty for the default one
 * @property topLevelNames the simple names of its top-level classes
 * @property neededByAll whether sources that do not name its classes need them too, see [ClosureCallOverrides]
 */
data class DeclaredClasses(val packageName: String, val topLevelNames: Set<String>, val neededByAll: Boolean) {
    companion object {
        /** The packages Groovy imports into every source, so their classes need no import. */
        val DEFAULT_PACKAGES: Set<String> = ResolveVisitor.DEFAULT_IMPORTS.mapTo(HashSet()) { it.removeSuffix(".") }

        /** The facts of a source declaring [classes], or null when there are none. */
        fun of(classes: List<ClassNode>): DeclaredClasses? = classes.firstOrNull()?.let { first ->
            DeclaredClasses(
                packageName = first.packageName.orEmpty(),
                topLevelNames = classes.filter { it.outerClass == null }.mapTo(HashSet()) { it.nameWithoutPackage },
                neededByAll = classes.any(ClosureCallOverrides::mayOverride),
            )
        }
    }
}
