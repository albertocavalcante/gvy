// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.registry

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Variable
import java.net.URI

/**
 * Reader component for symbol registry operations.
 * Handles all read/find operations from the symbol storage.
 */
class SymbolReader(private val storage: SymbolStorage) {

    fun findVariables(uri: URI, name: String): List<Variable> {
        val list = storage.variableDeclarations[uri]?.get(name) ?: return emptyList()
        return synchronized(list) { list.toList() }
    }

    fun findMethods(uri: URI, name: String): List<MethodNode> {
        val list = storage.methodDeclarations[uri]?.get(name) ?: return emptyList()
        return synchronized(list) { list.toList() }
    }

    fun findClass(uri: URI, name: String): ClassNode? = storage.classDeclarations[uri]?.get(name)

    fun findImport(uri: URI, name: String): ImportNode? = storage.importDeclarations[uri]?.get(name)

    fun findField(classNode: ClassNode, name: String): ASTNode? = storage.fieldDeclarations[classNode]?.get(name)

    fun getAllVariables(uri: URI): Map<String, List<Variable>> =
        storage.variableDeclarations[uri]?.mapValues { (_, list) -> synchronized(list) { list.toList() } } ?: emptyMap()

    fun getAllMethods(uri: URI): Map<String, List<MethodNode>> =
        storage.methodDeclarations[uri]?.mapValues { (_, list) -> synchronized(list) { list.toList() } } ?: emptyMap()

    fun getAllClasses(uri: URI): Map<String, ClassNode> = storage.classDeclarations[uri]?.toMap() ?: emptyMap()

    fun getAllImports(uri: URI): Map<String, ImportNode> = storage.importDeclarations[uri]?.toMap() ?: emptyMap()
}
