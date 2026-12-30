// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.resolution.typesolvers

import com.github.albertocavalcante.groovyparser.resolution.TypeSolver
import com.github.albertocavalcante.groovyparser.resolution.declarations.ResolvedTypeDeclaration
import com.github.albertocavalcante.groovyparser.resolution.model.SymbolReference
import com.github.albertocavalcante.groovyparser.resolution.reflectionmodel.ReflectionClassDeclaration
import com.github.albertocavalcante.groovyparser.resolution.reflectionmodel.ReflectionEnumDeclaration
import com.github.albertocavalcante.groovyparser.resolution.reflectionmodel.ReflectionInterfaceDeclaration
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.Closeable
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.jar.JarFile

/**
 * Resolves types from JAR files.
 *
 * This solver loads classes from specified JAR files using a dedicated URLClassLoader.
 * It builds an index of available classes for fast lookups.
 *
 * Usage:
 * ```kotlin
 * val solver = JarTypeSolver(Path.of("/path/to/library.jar"))
 * val ref = solver.tryToSolveType("com.example.MyClass")
 * ```
 *
 * @param jarPath Path to the JAR file
 */
class JarTypeSolver internal constructor(private val jarPath: Path, maxCacheSize: Int) :
    TypeSolver,
    Closeable {

    constructor(jarPath: Path) : this(jarPath, DEFAULT_MAX_CACHE_SIZE)

    override var parent: TypeSolver? = null

    private val classLoader: URLClassLoader
    private val classIndex: Set<String>
    private val innerClassBinaryNames: Set<String>
    private val innerClassByDottedName: Map<String, String>
    private val cache = BoundedTypeCache<String, SymbolReference<ResolvedTypeDeclaration>>(maxCacheSize)

    internal val cacheSize: Int
        get() = cache.size

    init {
        require(jarPath.toFile().exists()) { "JAR file does not exist: $jarPath" }
        require(jarPath.toString().endsWith(".jar")) { "Not a JAR file: $jarPath" }

        // Create a class loader for this JAR
        classLoader = URLClassLoader(
            arrayOf(jarPath.toUri().toURL()),
            JarTypeSolver::class.java.classLoader,
        )

        // Index all classes in the JAR once for O(1) lookups
        val indexed = buildClassIndex()
        classIndex = indexed.topLevelClasses
        innerClassBinaryNames = indexed.innerBinaryNames
        innerClassByDottedName = indexed.innerByDottedName
    }

    private class IndexedClasses(
        val topLevelClasses: Set<String>,
        val innerBinaryNames: Set<String>,
        val innerByDottedName: Map<String, String>,
    )

    /**
     * Creates a JarTypeSolver from multiple JARs.
     */
    companion object {
        internal const val DEFAULT_MAX_CACHE_SIZE = 4_096

        /**
         * Creates a combined solver from multiple JAR files.
         */
        fun fromJars(vararg paths: Path): CombinedTypeSolver {
            val combined = CombinedTypeSolver()
            paths.forEach { path ->
                combined.add(JarTypeSolver(path))
            }
            return combined
        }

        /**
         * Creates a solver from all JARs in a directory.
         */
        fun fromDirectory(directory: Path): CombinedTypeSolver {
            val logger = KotlinLogging.logger {}
            val combined = CombinedTypeSolver()
            directory.toFile().listFiles { file -> file.extension == "jar" }
                ?.forEach { jarFile ->
                    try {
                        combined.add(JarTypeSolver(jarFile.toPath()))
                    } catch (e: IllegalArgumentException) {
                        logger.debug { "Skipping invalid JAR $jarFile: ${e.message}" }
                    } catch (e: java.io.IOException) {
                        logger.debug { "Skipping unreadable JAR $jarFile: ${e.message}" }
                    }
                }
            return combined
        }
    }

    private fun buildClassIndex(): IndexedClasses {
        val topLevel = mutableSetOf<String>()
        val innerBinary = mutableSetOf<String>()
        val innerDotted = mutableMapOf<String, String>()
        JarFile(jarPath.toFile()).use { jar ->
            jar.entries().asSequence()
                .filter { it.name.endsWith(".class") }
                .forEach { entry ->
                    val className = entry.name
                        .removeSuffix(".class")
                        .replace('/', '.')
                    if ('$' in className) {
                        innerBinary.add(className)
                        innerDotted[className.replace('$', '.')] = className
                    } else {
                        topLevel.add(className)
                    }
                }
        }
        return IndexedClasses(topLevel, innerBinary, innerDotted)
    }

    override fun tryToSolveType(name: String): SymbolReference<ResolvedTypeDeclaration> {
        val binaryName = when {
            classIndex.contains(name) || innerClassBinaryNames.contains(name) -> name
            else -> innerClassByDottedName[name] ?: return SymbolReference.unsolved()
        }

        return cache.getOrPut(binaryName) { resolveFromJar(binaryName) }
    }

    @Suppress("SwallowedException")
    private fun resolveFromJar(name: String): SymbolReference<ResolvedTypeDeclaration> = try {
        val clazz = classLoader.loadClass(name)
        val declaration = createDeclaration(clazz)
        SymbolReference.solved(declaration)
    } catch (e: ClassNotFoundException) {
        SymbolReference.unsolved()
    } catch (e: NoClassDefFoundError) {
        // Missing dependency
        SymbolReference.unsolved()
    } catch (e: LinkageError) {
        // Class loading issue
        SymbolReference.unsolved()
    }

    private fun createDeclaration(clazz: Class<*>): ResolvedTypeDeclaration = when {
        clazz.isEnum -> ReflectionEnumDeclaration(clazz, this)
        clazz.isInterface -> ReflectionInterfaceDeclaration(clazz, this)
        else -> ReflectionClassDeclaration(clazz, this)
    }

    /**
     * Returns all class names available in this JAR.
     */
    fun getKnownClasses(): Set<String> = classIndex.toSet()

    /**
     * Returns the number of classes in this JAR.
     */
    fun getClassCount(): Int = classIndex.size

    /**
     * Closes the underlying class loader.
     */
    override fun close() {
        cache.clear()
        classLoader.close()
    }

    override fun toString(): String = "JarTypeSolver($jarPath, ${classIndex.size} classes)"
}
