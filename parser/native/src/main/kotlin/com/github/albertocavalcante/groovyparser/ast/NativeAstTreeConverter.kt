// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.Expression
import java.lang.reflect.Modifier

/**
 * Compiler-free 1-based source range for a projected Native Groovy AST node.
 * Groovy-derived ranges are provided only when their endpoints are known UTF-16 coordinates.
 */
data class NativeAstRange(
    val startLine: Int,
    val startColumn: Int,
    val endLine: Int,
    val endColumn: Int,
)

/**
 * Compiler-free symbol table summary for a projected Native Groovy AST node.
 */
data class NativeAstSymbolInfo(val kind: String, val scope: String, val visibility: String)

/**
 * Compiler-free type resolution summary for a projected Native Groovy AST node.
 */
data class NativeAstTypeInfo(val resolvedType: String, val isInferred: Boolean, val typeParameters: List<String>)

/**
 * Compiler-free tree projection of a Native Groovy AST node.
 */
data class NativeAstNode(
    val id: String,
    val type: String,
    val range: NativeAstRange?,
    val children: List<NativeAstNode>,
    val properties: Map<String, String>,
    val symbolInfo: NativeAstSymbolInfo? = null,
    val typeInfo: NativeAstTypeInfo? = null,
)

/**
 * Keeps Groovy-derived positions only when both endpoints are in an unambiguous BMP prefix.
 * Groovy can report mixed column widths, so positions on or after a surrogate are unavailable.
 */
class GroovyRangeGuard(source: String) {
    private data class LineInfo(val length: Int, val firstSurrogate: Int)

    private val lines = source.lines().map { line ->
        LineInfo(line.length, line.indexOfFirst { it in '\uD800'..'\uDFFF' })
    }

    fun validRange(range: NativeAstRange): NativeAstRange? {
        if (!validPosition(range.startLine, range.startColumn)) return null
        if (!validPosition(range.endLine, range.endColumn)) return null
        if (range.endLine < range.startLine) return null
        if (range.endLine == range.startLine && range.endColumn < range.startColumn) return null
        return range
    }

    private fun validPosition(line: Int, column: Int): Boolean {
        val info = lines.getOrNull(line - 1) ?: return false
        if (column < 1 || column > info.length + 1) return false
        return info.firstSurrogate < 0 || column <= info.firstSurrogate
    }
}

/** Numbers one conversion's nodes in visit order: `node-1`, `node-2`, ... A conversion runs on one thread. */
private class NodeIds {
    private var last = 0

    fun next(): String = "node-${++last}"
}

/**
 * Projects Native Groovy AST (`org.codehaus.groovy.ast.*`) into compiler-free [NativeAstNode] trees
 * with sequential node IDs, properties, symbol info, type info, and UTF-16 BMP-guarded ranges.
 */
class NativeAstTreeConverter {

    /**
     * Converts a [ModuleNode] using the exact parsed [source]; a null source makes all ranges unavailable.
     */
    @JvmOverloads
    fun convert(moduleNode: ModuleNode, source: String? = null): NativeAstNode =
        convertNode(moduleNode, NodeIds(), source?.let(::GroovyRangeGuard))

    private fun convertNode(node: ASTNode, ids: NodeIds, guard: GroovyRangeGuard?): NativeAstNode {
        val id = ids.next()
        val type = node.javaClass.simpleName
        val range = extractRange(node)?.let { guard?.validRange(it) }
        val children = extractChildren(node, ids, guard)
        val properties = extractProperties(node)
        val symbolInfo = extractSymbolInfo(node)
        val typeInfo = extractTypeInfo(node)

        return NativeAstNode(
            id = id,
            type = type,
            range = range,
            children = children,
            properties = properties,
            symbolInfo = symbolInfo,
            typeInfo = typeInfo,
        )
    }

    private fun extractRange(node: ASTNode): NativeAstRange? {
        val lineNumber = node.lineNumber
        val columnNumber = node.columnNumber
        val lastLineNumber = node.lastLineNumber
        val lastColumnNumber = node.lastColumnNumber

        val hasStart = lineNumber > 0 && columnNumber > 0
        val hasEnd = lastLineNumber > 0 && lastColumnNumber > 0
        if (!hasStart || !hasEnd) {
            return null
        }

        return NativeAstRange(
            startLine = lineNumber,
            startColumn = columnNumber,
            endLine = lastLineNumber,
            endColumn = lastColumnNumber,
        )
    }

    private fun extractChildren(node: ASTNode, ids: NodeIds, guard: GroovyRangeGuard?): List<NativeAstNode> =
        buildList {
            when (node) {
                is ModuleNode -> {
                    node.imports?.forEach { add(convertNode(it, ids, guard)) }
                    node.starImports?.forEach { add(convertNode(it, ids, guard)) }
                    node.staticImports?.values?.forEach { add(convertNode(it, ids, guard)) }
                    node.staticStarImports?.values?.forEach { add(convertNode(it, ids, guard)) }
                    node.classes?.forEach { add(convertNode(it, ids, guard)) }
                }
                is ClassNode -> {
                    node.fields?.forEach { add(convertNode(it, ids, guard)) }
                    node.properties?.forEach { add(convertNode(it, ids, guard)) }
                    node.methods?.forEach { add(convertNode(it, ids, guard)) }
                    node.declaredConstructors?.forEach { add(convertNode(it, ids, guard)) }
                }
                is MethodNode -> {
                    node.parameters?.forEach { add(convertNode(it, ids, guard)) }
                }
            }
        }
}

private fun extractProperties(node: ASTNode): Map<String, String> = buildMap {
    when (node) {
        is ModuleNode -> extractModuleProperties(node, this)
        is ImportNode -> extractImportProperties(node, this)
        is ClassNode -> extractClassProperties(node, this)
        is MethodNode -> extractMethodProperties(node, this)
        is FieldNode -> extractFieldProperties(node, this)
        is PropertyNode -> extractPropertyProperties(node, this)
        is Parameter -> extractParameterProperties(node, this)
    }
}

private fun extractModuleProperties(node: ModuleNode, map: MutableMap<String, String>) {
    node.packageName?.let { map["packageName"] = it }
    node.classes?.size?.let { map["classCount"] = it.toString() }
    node.imports?.size?.let { map["importCount"] = it.toString() }
}

private fun extractImportProperties(node: ImportNode, map: MutableMap<String, String>) {
    node.className?.let { map["className"] = it }
    node.fieldName?.let { map["fieldName"] = it }
    map["isStatic"] = node.isStatic.toString()
}

private fun extractClassProperties(node: ClassNode, map: MutableMap<String, String>) {
    map["name"] = node.name ?: ""
    map["isInterface"] = node.isInterface.toString()
    map["isEnum"] = node.isEnum.toString()
    map["isScript"] = node.isScriptSafe().toString()
    map["isAbstract"] = node.isAbstract.toString()

    node.superClass?.let {
        if (it.name != "java.lang.Object") {
            map["superClass"] = it.name
        }
    }

    val interfaces = node.interfaces
    if (interfaces?.isNotEmpty() == true) {
        map["interfaces"] = interfaces.joinToString(", ") { it.name }
    }

    extractModifiers(node.modifiers, map)
}

private fun extractMethodProperties(node: MethodNode, map: MutableMap<String, String>) {
    map["name"] = node.name ?: ""
    node.returnType?.let { map["returnType"] = it.name }
    map["isAbstract"] = node.isAbstract.toString()
    map["isStatic"] = node.isStatic.toString()
    map["isFinal"] = node.isFinal.toString()
    map["isVoidMethod"] = node.isVoidMethod.toString()

    val paramCount = node.parameters?.size ?: 0
    map["parameterCount"] = paramCount.toString()

    extractModifiers(node.modifiers, map)
}

private fun extractFieldProperties(node: FieldNode, map: MutableMap<String, String>) {
    map["name"] = node.name ?: ""
    node.type?.let { map["type"] = it.name }
    map["isStatic"] = node.isStatic.toString()
    map["isFinal"] = node.isFinal.toString()
    map["isVolatile"] = Modifier.isVolatile(node.modifiers).toString()

    extractModifiers(node.modifiers, map)
}

private fun extractPropertyProperties(node: PropertyNode, map: MutableMap<String, String>) {
    map["name"] = node.name ?: ""
    node.type?.let { map["type"] = it.name }
    map["isStatic"] = node.isStatic.toString()
}

private fun extractParameterProperties(node: Parameter, map: MutableMap<String, String>) {
    map["name"] = node.name ?: ""
    node.type?.let { map["type"] = it.name }
    map["hasInitialExpression"] = (node.initialExpression != null).toString()
}

private fun extractModifiers(modifiers: Int, map: MutableMap<String, String>) {
    map["visibility"] = when {
        Modifier.isPublic(modifiers) -> "public"
        Modifier.isProtected(modifiers) -> "protected"
        Modifier.isPrivate(modifiers) -> "private"
        else -> "package-private"
    }
}

private fun extractSymbolInfo(node: ASTNode): NativeAstSymbolInfo? = when (node) {
    is ClassNode -> NativeAstSymbolInfo("CLASS", "FILE", symbolVisibility(node.modifiers))
    is MethodNode -> NativeAstSymbolInfo("METHOD", "CLASS", symbolVisibility(node.modifiers))
    is FieldNode -> NativeAstSymbolInfo("FIELD", "CLASS", symbolVisibility(node.modifiers))
    is PropertyNode -> NativeAstSymbolInfo("PROPERTY", "CLASS", symbolVisibility(node.modifiers))
    is Parameter -> NativeAstSymbolInfo("PARAMETER", "METHOD", symbolVisibility(0))
    else -> null
}

private fun symbolVisibility(modifiers: Int): String = when {
    Modifier.isPublic(modifiers) -> "PUBLIC"
    Modifier.isProtected(modifiers) -> "PROTECTED"
    Modifier.isPrivate(modifiers) -> "PRIVATE"
    else -> "PACKAGE_PRIVATE"
}

private fun extractTypeInfo(node: ASTNode): NativeAstTypeInfo? {
    val resolvedType = extractResolvedType(node) ?: return null
    return NativeAstTypeInfo(
        resolvedType = resolvedType,
        isInferred = false,
        typeParameters = extractTypeParameters(node),
    )
}

private fun extractResolvedType(node: ASTNode): String? = when (node) {
    is ClassNode -> node.name
    is MethodNode -> node.returnType?.name
    is FieldNode -> node.type?.name
    is PropertyNode -> node.type?.name
    is Parameter -> node.type?.name
    is Expression -> node.type?.name
    else -> null
}

private fun extractTypeParameters(node: ASTNode): List<String> = when (node) {
    is ClassNode -> node.genericsTypes?.map { it.name } ?: emptyList()
    is MethodNode -> node.returnType?.genericsTypes?.map { it.name } ?: emptyList()
    is FieldNode -> node.type?.genericsTypes?.map { it.name } ?: emptyList()
    else -> emptyList()
}
