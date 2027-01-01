// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.resolution.typeinference

import com.github.albertocavalcante.groovyparser.resolution.TypeSolver
import com.github.albertocavalcante.groovyparser.resolution.types.ResolvedNullType
import com.github.albertocavalcante.groovyparser.resolution.types.ResolvedPrimitiveType
import com.github.albertocavalcante.groovyparser.resolution.types.ResolvedReferenceType
import com.github.albertocavalcante.groovyparser.resolution.types.ResolvedType
import com.github.albertocavalcante.groovyparser.resolution.types.asPrimitive
import com.github.albertocavalcante.groovyparser.resolution.types.asReferenceType
import com.github.albertocavalcante.groovyparser.resolution.types.isNull
import com.github.albertocavalcante.groovyparser.resolution.types.isPrimitive
import com.github.albertocavalcante.groovyparser.resolution.types.isReferenceType

/**
 * Implements the Least Upper Bound (LUB) algorithm for type inference.
 *
 * The LUB of a set of types is the most specific type that is a supertype of all.
 * For example:
 * - LUB(Integer, Long) = Number
 * - LUB(ArrayList, LinkedList) = List
 * - LUB(String, null) = String
 *
 * This implementation includes Groovy-specific enhancements:
 * - GString + String = String
 * - BigInteger/BigDecimal in numeric hierarchy
 * - Improved common ancestor selection
 */
object LeastUpperBoundLogic {

    // Groovy type constants
    private const val JAVA_LANG_STRING = "java.lang.String"
    private const val GROOVY_LANG_GSTRING = "groovy.lang.GString"
    private const val JAVA_UTIL_LIST = "java.util.List"
    private const val JAVA_UTIL_MAP = "java.util.Map"
    private const val GROOVY_LANG_CLOSURE = "groovy.lang.Closure"

    private val GSTRING_AND_STRING_NAMES = setOf(JAVA_LANG_STRING, GROOVY_LANG_GSTRING)
    private val GENERIC_LUB_CANDIDATES = listOf(JAVA_UTIL_LIST, JAVA_UTIL_MAP, GROOVY_LANG_CLOSURE)

    /**
     * Computes the least upper bound of a list of types.
     *
     * @param types The types to find the LUB of
     * @param typeSolver The type solver for resolving common supertypes
     * @return The least upper bound type
     * @throws IllegalArgumentException if the list is empty
     */
    fun lub(types: List<ResolvedType>, typeSolver: TypeSolver): ResolvedType {
        require(types.isNotEmpty()) { "Cannot compute LUB of empty list" }

        val nonNullTypes = types.filter { !it.isNull() }

        // Early returns for single types or all same type
        if (nonNullTypes.size <= 1) {
            return nonNullTypes.firstOrNull() ?: ResolvedNullType
        }
        if (nonNullTypes.all { it == nonNullTypes.first() }) {
            return nonNullTypes.first()
        }

        return computeComplexLub(nonNullTypes, typeSolver)
    }

    /**
     * Convenience method for computing LUB of two types.
     */
    fun lub(type1: ResolvedType, type2: ResolvedType, typeSolver: TypeSolver): ResolvedType =
        lub(listOf(type1, type2), typeSolver)

    /**
     * Computes LUB allowing null types, which are filtered out.
     * Returns null if all types are null.
     */
    fun lubNullable(types: List<ResolvedType?>, typeSolver: TypeSolver): ResolvedType? {
        val nonNull = types.filterNotNull()
        return if (nonNull.isEmpty()) null else lub(nonNull, typeSolver)
    }

    private fun computeComplexLub(types: List<ResolvedType>, typeSolver: TypeSolver): ResolvedType =
        checkGStringLub(types, typeSolver)
            ?: NumericLubLogic.checkNumericLub(types, typeSolver)
            ?: checkGenericLub(types, typeSolver)
            ?: computeFallbackLub(types, typeSolver)

    private fun computeFallbackLub(types: List<ResolvedType>, typeSolver: TypeSolver): ResolvedType {
        if (types.all { it.isPrimitive() }) {
            val primitives = types.map { it.asPrimitive() }
            val hasBoolean = primitives.any { it == ResolvedPrimitiveType.BOOLEAN }

            if (hasBoolean) {
                return if (primitives.all { it == ResolvedPrimitiveType.BOOLEAN }) {
                    ResolvedPrimitiveType.BOOLEAN
                } else {
                    CommonAncestorLogic.objectType(typeSolver)
                }
            }

            return NumericLubLogic.promoteNumericTypes(primitives)
        }

        val referenceTypes = types.filter { it.isReferenceType() }
        return if (referenceTypes.size == types.size) {
            CommonAncestorLogic.findCommonAncestor(referenceTypes.map { it.asReferenceType() }, typeSolver)
        } else {
            CommonAncestorLogic.objectType(typeSolver)
        }
    }

    /**
     * Checks for GString + String = String pattern.
     * In Groovy, when you concatenate a GString with a String, the result is String.
     */
    private fun checkGStringLub(types: List<ResolvedType>, typeSolver: TypeSolver): ResolvedType? {
        if (types.size != 2) return null

        val names = types.mapNotNull {
            if (it.isReferenceType()) it.asReferenceType().declaration.qualifiedName else null
        }.toSet()

        if (names == GSTRING_AND_STRING_NAMES) {
            return resolveType(JAVA_LANG_STRING, typeSolver)
        }

        return null
    }

    /**
     * Checks for generic types like List, Map, Closure and computes LUB of type arguments.
     */
    private fun checkGenericLub(types: List<ResolvedType>, typeSolver: TypeSolver): ResolvedType? {
        if (!types.all { it.isReferenceType() }) return null
        val refTypes = types.map { it.asReferenceType() }

        return GENERIC_LUB_CANDIDATES.firstNotNullOfOrNull { targetName ->
            resolveGenericLubForTarget(refTypes, targetName, typeSolver)
        }
    }

    private fun resolveGenericLubForTarget(
        refTypes: List<ResolvedReferenceType>,
        targetName: String,
        typeSolver: TypeSolver,
    ): ResolvedType? {
        // To properly resolve generics, we'd need full generic type hierarchy logic.
        // For now, we use a heuristic:
        // 1. If the type IS the target, use its args.
        // 2. If the type is a widely known implementation (ArrayList -> List), we assume args map 1:1.
        val validArgs = refTypes.mapNotNull { extractTypeArgsForTarget(it, targetName) }
        val hasUniformArgs = validArgs.size == refTypes.size &&
            validArgs.isNotEmpty() &&
            validArgs.all { it.size == validArgs.first().size }
        if (!hasUniformArgs) return null

        val targetDecl = typeSolver.tryToSolveType(targetName)
        if (!targetDecl.isSolved) return null

        val numArgs = validArgs.first().size
        val lubArgs = List(numArgs) { pos ->
            lub(validArgs.map { it[pos] }, typeSolver)
        }
        return ResolvedReferenceType(targetDecl.getDeclaration(), lubArgs)
    }

    private fun extractTypeArgsForTarget(type: ResolvedReferenceType, targetName: String): List<ResolvedType>? {
        if (type.declaration.qualifiedName == targetName) {
            return type.typeArguments
        }

        // BFS traversal to find the target ancestor
        val queue = ArrayDeque<ResolvedReferenceType>()
        queue.addAll(type.declaration.getAncestors())

        val visited = mutableSetOf<String>()
        visited.add(type.declaration.qualifiedName)

        while (queue.isNotEmpty()) {
            val ancestor = queue.removeFirst()
            val qName = ancestor.declaration.qualifiedName
            if (!visited.add(qName)) continue

            if (qName == targetName) {
                return ancestor.typeArguments
            }

            queue.addAll(ancestor.declaration.getAncestors())
        }

        return null
    }

    private fun resolveType(name: String, typeSolver: TypeSolver): ResolvedType? {
        val ref = typeSolver.tryToSolveType(name)
        return if (ref.isSolved) ResolvedReferenceType(ref.getDeclaration()) else null
    }
}
