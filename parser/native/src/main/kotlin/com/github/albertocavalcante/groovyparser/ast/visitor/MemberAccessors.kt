// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.visitor

import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode

/** The methods Groovy calls for a read or write of the property [name] from outside its class. */
internal class MemberAccessors(name: String) {
    private val capitalized = setOf(name.replaceFirstChar { it.uppercaseChar() }, name)

    fun anyDeclaredIn(type: ClassNode): Boolean = type.getters().isNotEmpty() || type.setters().isNotEmpty()

    fun readable(type: ClassNode): Boolean = type.redirect().withSuperTypes().any { it.getters().isNotEmpty() }

    /** Whether a declared accessor answers every part of an access made [how]; the field answers any other part. */
    fun callable(type: ClassNode, how: PropertyAccess): Boolean {
        val types = type.redirect().withSuperTypes().toList()
        val isRead = types.any { it.getters().isNotEmpty() }
        val isWritten = types.any { it.setters().isNotEmpty() }
        return (isRead || !how.reads) && (isWritten || !how.writes)
    }

    fun anyVisibleOn(type: ClassNode): Boolean = types(type).isNotEmpty()

    /** The types that the accessors declared for a value of [type] return or take. */
    fun types(type: ClassNode): List<ClassNode> = type.redirect().withSuperTypes()
        .flatMap { declaring ->
            declaring.getters().map { it.returnType } +
                declaring.setters().map { it.parameters[0].type }
        }
        .toList()

    private fun ClassNode.getters(): List<MethodNode> =
        declared("get", parameters = 0) + declared("is", parameters = 0).filter { it.returnType in BOOLEANS }

    private fun ClassNode.setters(): List<MethodNode> = declared("set", parameters = 1)

    /** A method without a position in a source class is generated, for `@Delegate` from the class it forwards to. */
    private fun ClassNode.declared(prefix: String, parameters: Int): List<MethodNode> = capitalized
        .flatMap { getDeclaredMethods("$prefix$it") }
        .filter { it.parameters.size == parameters && (it.lineNumber > 0 || !isPrimaryClassNode) }

    private companion object {
        val BOOLEANS = setOf(ClassHelper.boolean_TYPE, ClassHelper.Boolean_TYPE)
    }
}
