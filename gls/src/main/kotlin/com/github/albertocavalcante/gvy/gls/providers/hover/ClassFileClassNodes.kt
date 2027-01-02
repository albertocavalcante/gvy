// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import groovy.lang.GroovyClassLoader
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.decompiled.AsmDecompiler
import org.codehaus.groovy.ast.decompiled.AsmReferenceResolver
import org.codehaus.groovy.ast.decompiled.DecompiledClassNode
import org.codehaus.groovy.control.ClassNodeResolver
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import java.io.IOException

/**
 * Class nodes for classes of the project class path, built from their class files.
 *
 * `ClassHelper.make(Class)` gives a node that Groovy fills lazily by reflecting over the loaded class, including the
 * annotations of the class and of each member and parameter. A reflective annotation read makes the JDK build every
 * annotation, which initialises the enums its members name and so runs project code. A node read from the class
 * file is filled from that file alone: its supertypes, generics, members and annotations never reflect.
 */
internal object ClassFileClassNodes {
    /**
     * The unit the nodes belong to. It exists to satisfy Groovy's class-file reader and compiles nothing. Both of its
     * loaders see the JDK only: a compilation unit looks for global AST transforms on its transform loader when it is
     * constructed, and instantiates what it finds, so that loader must see neither the project nor Groovy's own
     * service files. Class files are read through the resolver's loader instead.
     */
    private val unit: CompilationUnit by lazy {
        val jdkOnly = GroovyClassLoader(ClassLoader.getPlatformClassLoader())
        CompilationUnit(CompilerConfiguration(), null, jdkOnly, jdkOnly)
    }

    private class CachedClassNode(val node: ClassNode?)

    /**
     * Per-`Class` cache backed by [ClassValue]: entries live only as long as the owning class and its class loader,
     * so closed workspace class loaders remain collectible while repeated hovers avoid re-reading JARs with ASM.
     */
    private val cache = object : ClassValue<CachedClassNode>() {
        override fun computeValue(type: Class<*>): CachedClassNode = CachedClassNode(resolve(type))
    }

    /**
     * Per-`Class` cache for raw ASM-decompiled nodes (never short-circuiting to `ClassHelper.make`),
     * preserving bytecode `ConstantValue` attributes and generic signatures while keeping classloaders collectible.
     */
    private val decompiledCache = object : ClassValue<CachedClassNode>() {
        override fun computeValue(type: Class<*>): CachedClassNode = CachedClassNode(
            readDecompiledUncached(type.name, type.classLoader ?: ClassLoader.getSystemClassLoader()),
        )
    }

    private const val MAX_JDK_DECOMPILED_CACHE = 256
    private val jdkDecompiledCache = java.util.concurrent.ConcurrentHashMap<String, CachedClassNode>()

    /**
     * The node of [type], with supertypes read the same way, or null when the class file of [type] or of one of its
     * supertypes cannot be read.
     */
    fun of(type: Class<*>): ClassNode? = cache.get(type).node

    /**
     * Resolves [fqn] directly from [loader]'s class-file resources without loading or initializing the class.
     */
    fun resolve(fqn: String, loader: ClassLoader): ClassNode? {
        val found = ClassFileResolver(loader).resolveName(fqn, unit)
        return found?.takeIf { it.isClassNode }?.classNode?.takeIf { it.hierarchyResolves(HashSet()) }
    }

    /**
     * Reads [type] directly from its `.class` bytecode via ASM (cached per [Class] via [ClassValue]),
     * preserving bytecode `ConstantValue` attributes and generic signatures even for compiler-cached types.
     */
    fun readDecompiled(type: Class<*>): ClassNode? = decompiledCache.get(type).node

    /**
     * Reads [fqn] directly from its `.class` bytecode via ASM even for compiler-cached JDK types
     * (`Byte`, `Integer`, `String`), preserving bytecode `ConstantValue` attributes and generic signatures.
     */
    fun readDecompiled(fqn: String, loader: ClassLoader = ClassFileClassNodes::class.java.classLoader): ClassNode? {
        val isDefaultLoader = loader === ClassFileClassNodes::class.java.classLoader
        if (isDefaultLoader) {
            jdkDecompiledCache[fqn]?.let { return it.node }
        }
        val parsed = readDecompiledUncached(fqn, loader)
        if (isDefaultLoader && jdkDecompiledCache.size < MAX_JDK_DECOMPILED_CACHE) {
            jdkDecompiledCache.putIfAbsent(fqn, CachedClassNode(parsed))
        }
        return parsed
    }

    private fun readDecompiledUncached(fqn: String, loader: ClassLoader): ClassNode? =
        ClassFileResolver(loader).readDecompiledNode(fqn, unit)?.takeIf { it.hierarchyResolves(HashSet()) }

    private fun resolve(type: Class<*>): ClassNode? =
        resolve(type.name, type.classLoader ?: ClassLoader.getSystemClassLoader())

    /** Reads the supertypes now: a class-file node reads them on first use and throws when one is missing. */
    private fun ClassNode.hierarchyResolves(seen: MutableSet<String>): Boolean = try {
        !seen.add(name) || (listOfNotNull(superClass) + interfaces).all { it.hierarchyResolves(seen) }
    } catch (_: LinkageError) {
        false
    } catch (_: TypeNotPresentException) {
        false
    }
}

/**
 * Answers a lookup with one of the compiler's own shared nodes (`Object`, `String`, `List` and the other types
 * `ClassHelper` predefines, all classes of the server) or from a class file, or not at all. Groovy's default
 * resolver falls back to loading the class and reflecting over it, and tries a script; neither is wanted here.
 */
private class ClassFileResolver(private val loader: ClassLoader) : ClassNodeResolver() {
    override fun findClassNode(name: String, compilationUnit: CompilationUnit): LookupResult? {
        val shared = ClassHelper.make(name)
        if (shared.isResolved) return LookupResult(null, shared)
        val node = readNode(name, compilationUnit) ?: return null
        return LookupResult(null, node)
    }

    fun readDecompiledNode(name: String, compilationUnit: CompilationUnit): ClassNode? = readNode(name, compilationUnit)

    @Suppress("TooGenericExceptionCaught") // ASM reports a truncated or malformed class file as an index error.
    private fun readNode(name: String, compilationUnit: CompilationUnit): ClassNode? = try {
        loader.getResource(name.replace('.', '/') + ".class")
            ?.let { DecompiledClassNode(AsmDecompiler.parseClass(it), AsmReferenceResolver(this, compilationUnit)) }
            ?.takeIf { it.name == name }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IndexOutOfBoundsException) {
        null
    }
}
