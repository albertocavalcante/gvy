// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.symbols

import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CompileUnit
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import java.util.IdentityHashMap

/**
 * Detaches AST nodes retained by this [SymbolIndex] from their [CompileUnit], `SourceUnit`,
 * script statement block, and method/field bodies so long-lived workspace symbol entries do not
 * pin compiler units, classloaders, or full statement trees in memory.
 *
 * Preserves package name, imports, star imports, class declarations, supertypes, interfaces,
 * member signatures, and source positions needed by workspace symbol queries, import/member
 * completion, inlay hints, and declared-class discovery.
 *
 * Callers MUST invoke this only on an unshared [SymbolIndex] whose AST is NOT cached in a
 * compilation cache (for example, disk-only workspace indexing), and BEFORE publishing the index
 * to other threads.
 */
fun SymbolIndex.detachAst() {
    val modules = IdentityHashMap<ModuleNode, ModuleNode>()
    val visitedClasses = IdentityHashMap<ClassNode, Boolean>()
    val allSymbols = symbols.values.flatten()

    allSymbols.forEach { symbol ->
        detachSymbol(symbol, modules, visitedClasses)
    }

    // Also detach any remaining classes owned by the same original modules (e.g. inner or script classes).
    modules.forEach { (original, detached) ->
        if (detached !== original) {
            runCatching { original.classes }.getOrNull().orEmpty().forEach { classNode ->
                detachClass(classNode, modules, visitedClasses)
            }
        }
    }
}

private fun detachSymbol(
    symbol: Symbol,
    modules: IdentityHashMap<ModuleNode, ModuleNode>,
    visitedClasses: IdentityHashMap<ClassNode, Boolean>,
) {
    when (symbol) {
        is Symbol.Class -> detachClass(symbol.node, modules, visitedClasses)
        is Symbol.Method -> {
            symbol.owner?.let { detachClass(it, modules, visitedClasses) }
            stripMethodBody(symbol.node)
        }
        is Symbol.Field -> {
            symbol.owner?.let { detachClass(it, modules, visitedClasses) }
            symbol.node.initialValueExpression = null
        }
        is Symbol.Property -> symbol.owner?.let { detachClass(it, modules, visitedClasses) }
        is Symbol.Variable, is Symbol.Import -> Unit
    }
}

private fun detachClass(
    classNode: ClassNode,
    modules: IdentityHashMap<ModuleNode, ModuleNode>,
    visitedClasses: IdentityHashMap<ClassNode, Boolean>,
) {
    if (ClassHelper.isCachedType(classNode) || visitedClasses.put(classNode, true) != null) return
    val originalModule = classNode.module
    if (originalModule != null) {
        val detached = detachedModuleFor(originalModule, modules)
        if (detached !== originalModule) {
            detached.addClass(classNode)
        } else if (classNode.compileUnit != null) {
            classNode.module = detached
        }
    } else if (classNode.compileUnit != null) {
        // Groovy 4's ClassNode.setModule(null) does not overwrite compileUnit; assign a null-unit
        // ModuleNode first so setModule clears redirect().compileUnit, then drop the transient module.
        classNode.module = ModuleNode(null as CompileUnit?)
        classNode.module = null
    }
    stripClassBodies(classNode)
}

private fun detachedModuleFor(original: ModuleNode, modules: IdentityHashMap<ModuleNode, ModuleNode>): ModuleNode =
    modules.getOrPut(original) {
        if (original.context == null && original.unit == null) {
            original
        } else {
            createDetachedModule(original)
        }
    }

private fun createDetachedModule(original: ModuleNode): ModuleNode {
    val detached = ModuleNode(null as CompileUnit?)
    original.packageName?.takeIf { it.isNotEmpty() }?.let { detached.packageName = it }
    copyImports(original, detached)
    copyStaticImports(original, detached)
    return detached
}

private fun copyImports(original: ModuleNode, detached: ModuleNode) {
    original.imports.orEmpty().forEach { imp ->
        val alias = imp.alias
        val type = imp.type
        if (alias != null && type != null) {
            detached.addImport(alias, type)
        }
    }
    original.starImports.orEmpty().forEach { imp ->
        val pkg = imp.packageName
        if (pkg != null) {
            detached.addStarImport(pkg)
        }
    }
}

private fun copyStaticImports(original: ModuleNode, detached: ModuleNode) {
    original.staticImports.orEmpty().forEach { (alias, imp) ->
        val type = imp.type
        val fieldName = imp.fieldName
        if (alias != null && type != null && fieldName != null) {
            detached.addStaticImport(type, fieldName, alias)
        }
    }
    original.staticStarImports.orEmpty().forEach { (alias, imp) ->
        val type = imp.type
        if (alias != null && type != null) {
            detached.addStaticStarImport(alias, type)
        }
    }
}

private fun stripClassBodies(classNode: ClassNode) {
    runCatching { classNode.methods }.getOrNull().orEmpty().forEach(::stripMethodBody)
    runCatching { classNode.declaredConstructors }.getOrNull().orEmpty().forEach(::stripMethodBody)
    runCatching { classNode.fields }.getOrNull().orEmpty().forEach { field ->
        field.initialValueExpression = null
    }
    runCatching { classNode.objectInitializerStatements }.getOrNull()?.clear()
}

private fun stripMethodBody(method: MethodNode) {
    method.code = null
    method.parameters.orEmpty().forEach { param ->
        param.initialExpression = null
    }
}
