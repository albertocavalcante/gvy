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
 * file never reflects, and so never loads or initialises anything.
 */
internal object ClassFileClassNodes {
    /** The node of [type], with supertypes read the same way, or null when its class file cannot be read. */
    fun of(type: Class<*>): ClassNode? {
        val loader = type.classLoader ?: ClassLoader.getSystemClassLoader()
        val unit = CompilationUnit(CompilerConfiguration(), null, GroovyClassLoader(loader))
        val found = ClassFileResolver(loader).resolveName(type.name, unit)
        return found?.takeIf { it.isClassNode }?.classNode
    }
}

/**
 * Answers every lookup from a class file, or not at all. Groovy's default resolver falls back to loading the class
 * and reflecting over it, and tries a script; neither is wanted here.
 */
private class ClassFileResolver(private val loader: ClassLoader) : ClassNodeResolver() {
    override fun findClassNode(name: String, compilationUnit: CompilationUnit): LookupResult? {
        // Object, String and the primitives are the compiler's own nodes, shared by every caller.
        val shared = ClassHelper.make(name)
        if (shared.isResolved) return LookupResult(null, shared)
        val node = readNode(name, compilationUnit) ?: return null
        return LookupResult(null, node)
    }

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
