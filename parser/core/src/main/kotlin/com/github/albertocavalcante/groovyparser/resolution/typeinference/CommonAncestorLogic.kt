// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.resolution.typeinference

import com.github.albertocavalcante.groovyparser.resolution.TypeSolver
import com.github.albertocavalcante.groovyparser.resolution.types.ResolvedPrimitiveType
import com.github.albertocavalcante.groovyparser.resolution.types.ResolvedReferenceType
import com.github.albertocavalcante.groovyparser.resolution.types.ResolvedType

internal object CommonAncestorLogic {

    private const val JAVA_LANG_OBJECT = "java.lang.Object"
    private const val JAVA_LANG_CHARSEQUENCE = "java.lang.CharSequence"
    private const val JAVA_LANG_COMPARABLE = "java.lang.Comparable"

    // Interface priority ranks (for common ancestor selection)
    private const val PRIORITY_COMMON_COLLECTIONS = 1
    private const val PRIORITY_COLLECTION = 2
    private const val PRIORITY_ITERABLE = 3
    private const val PRIORITY_CHARSEQUENCE = 4
    private const val PRIORITY_COMPARABLE = 5
    private const val PRIORITY_SERIALIZABLE = 10
    private const val PRIORITY_DEFAULT = 50
    private const val PRIORITY_OBJECT = 100

    // Preferred types when multiple common ancestors exist
    // Lower number = more preferred
    private val INTERFACE_PRIORITY = mapOf(
        "java.util.List" to PRIORITY_COMMON_COLLECTIONS,
        "java.util.Set" to PRIORITY_COMMON_COLLECTIONS,
        "java.util.Map" to PRIORITY_COMMON_COLLECTIONS,
        "java.lang.Number" to PRIORITY_COMMON_COLLECTIONS,
        "java.util.Collection" to PRIORITY_COLLECTION,
        "java.lang.Iterable" to PRIORITY_ITERABLE,
        JAVA_LANG_CHARSEQUENCE to PRIORITY_CHARSEQUENCE,
        JAVA_LANG_COMPARABLE to PRIORITY_COMPARABLE,
        "java.io.Serializable" to PRIORITY_SERIALIZABLE,
        JAVA_LANG_OBJECT to PRIORITY_OBJECT,
    )

    /**
     * Finds the common ancestor of reference types.
     *
     * [HEURISTIC NOTE]
     * Java/Groovy support multiple inheritance of interfaces, meaning there is often no single "Least Upper Bound".
     * A set of types {ArrayList, LinkedList} has common ancestors
     * {List, Collection, Iterable, Serializable, Cloneable, Object}.
     *
     * We must select ONE to represent the type in the IDE.
     *
     * Heuristic Strategy:
     * 1. Compute intersection of all ancestor sets.
     * 2. Filter out 'Object'.
     * 3. Select the "Best" based on `INTERFACE_PRIORITY`:
     *    - Prefer semantically rich types (List, Map) over structural ones (Serializable, Cloneable).
     *    - Priority map values: List=1, Collection=2, Iterable=3, Serializable=20.
     *
     * Trade-offs:
     * - We might hide capabilities (e.g. failing to show 'Cloneable' methods if 'List' is picked).
     * - This matches developer intuition (List + List = List, not Serializable).
     */
    fun findCommonAncestor(types: List<ResolvedReferenceType>, typeSolver: TypeSolver): ResolvedType {
        if (types.isEmpty()) return objectType(typeSolver)
        if (types.size == 1) return types.first()

        // Get all ancestors for each type (including the type itself)
        val ancestorSets = types.map { type ->
            val set = mutableSetOf(type.declaration.qualifiedName)
            set.addAll(getAllAncestorNames(type))
            set
        }

        // Find intersection of all ancestor sets
        val commonAncestors = ancestorSets.reduce { acc, set ->
            acc.intersect(set).toMutableSet()
        }

        if (commonAncestors.isEmpty()) {
            return objectType(typeSolver)
        }

        // Select best common ancestor using priority
        val bestAncestor = selectBestAncestor(commonAncestors)

        val ref = typeSolver.tryToSolveType(bestAncestor)
        return if (ref.isSolved) {
            ResolvedReferenceType(ref.getDeclaration())
        } else {
            objectType(typeSolver)
        }
    }

    fun objectType(typeSolver: TypeSolver): ResolvedType {
        val ref = typeSolver.tryToSolveType(JAVA_LANG_OBJECT)
        return if (ref.isSolved) ResolvedReferenceType(ref.getDeclaration()) else ResolvedPrimitiveType.INT
    }

    /**
     * Selects the best common ancestor from a set of candidates.
     * Prefers concrete classes > well-known interfaces > Object.
     */
    private fun selectBestAncestor(candidates: Set<String>): String {
        // Filter out Object as a last resort
        val nonObject = candidates - JAVA_LANG_OBJECT

        if (nonObject.isEmpty()) {
            return JAVA_LANG_OBJECT
        }

        // Sort by interface priority (lower is better)
        // Types not in priority map get moderate default priority
        return nonObject.minByOrNull { INTERFACE_PRIORITY[it] ?: PRIORITY_DEFAULT }
            ?: JAVA_LANG_OBJECT
    }

    private fun getAllAncestorNames(type: ResolvedReferenceType): Set<String> {
        val ancestors = mutableSetOf<String>()
        val toProcess = ArrayDeque<ResolvedReferenceType>()
        toProcess.addAll(type.declaration.getAncestors())

        while (toProcess.isNotEmpty()) {
            val current = toProcess.removeFirst()
            val name = current.declaration.qualifiedName
            if (ancestors.add(name)) {
                toProcess.addAll(current.declaration.getAncestors())
            }
        }

        return ancestors
    }
}
