// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.resolution.typesolvers

import com.github.albertocavalcante.groovyparser.resolution.TypeSolver
import com.github.albertocavalcante.groovyparser.resolution.declarations.ResolvedTypeDeclaration
import com.github.albertocavalcante.groovyparser.resolution.model.SymbolReference
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * A type solver that combines multiple child type solvers.
 *
 * When resolving a type, it tries each child solver in order until one succeeds.
 * Results are cached in a bounded LRU cache for performance.
 *
 * @param solvers The initial child solvers to add
 */
class CombinedTypeSolver private constructor(maxCacheSize: Int, initialSolvers: Array<out TypeSolver>) : TypeSolver {

    constructor(vararg solvers: TypeSolver) : this(DEFAULT_MAX_CACHE_SIZE, solvers)

    internal constructor(maxCacheSize: Int, solvers: List<TypeSolver>) : this(maxCacheSize, solvers.toTypedArray())

    private val logger = KotlinLogging.logger {}

    override var parent: TypeSolver? = null

    private val childSolvers = mutableListOf<TypeSolver>()
    private val cache = BoundedTypeCache<String, SymbolReference<ResolvedTypeDeclaration>>(maxCacheSize)

    internal val cacheSize: Int
        get() = cache.size

    init {
        initialSolvers.forEach { add(it) }
    }

    /**
     * Adds a child type solver.
     *
     * @param solver The solver to add
     * @param resetCache Whether to clear the cache after adding (default: true)
     */
    fun add(solver: TypeSolver, resetCache: Boolean = true) {
        childSolvers.add(solver)
        solver.parent = this
        if (resetCache) {
            cache.clear()
        }
    }

    // TODO(#587): Revisit error handling to avoid broad exception catch.
    //   See: https://github.com/albertocavalcante/gvy/issues/587
    @Suppress("TooGenericExceptionCaught") // Solvers can throw arbitrary runtime exceptions.
    override fun tryToSolveType(name: String): SymbolReference<ResolvedTypeDeclaration> {
        // Check cache first
        cache[name]?.let { return it }

        // Try each child solver
        for (solver in childSolvers) {
            try {
                val ref = solver.tryToSolveType(name)
                if (ref.isSolved) {
                    cache[name] = ref
                    return ref
                }
            } catch (e: UnsupportedOperationException) {
                logger.debug { "Solver $solver does not support type $name: ${e.message}" }
            } catch (e: IllegalArgumentException) {
                logger.debug { "Invalid argument for type $name in solver $solver: ${e.message}" }
            } catch (e: RuntimeException) {
                logger.warn { "Unexpected error resolving type $name in solver $solver: ${e.message}" }
            }
        }

        // Cache the unsolved result too
        val unsolved = SymbolReference.unsolved<ResolvedTypeDeclaration>()
        cache[name] = unsolved
        return unsolved
    }

    /**
     * Clears the type cache.
     */
    fun clearCache() {
        cache.clear()
    }

    /**
     * Returns the number of child solvers.
     */
    fun getSolverCount(): Int = childSolvers.size

    override fun toString(): String = "CombinedTypeSolver[${childSolvers.size} solvers]"

    companion object {
        internal const val DEFAULT_MAX_CACHE_SIZE = 8_192
    }
}
