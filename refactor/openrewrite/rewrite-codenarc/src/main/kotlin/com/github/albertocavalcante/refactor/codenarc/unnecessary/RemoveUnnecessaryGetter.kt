// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.refactor.codenarc.unnecessary

import org.openrewrite.Cursor
import org.openrewrite.ExecutionContext
import org.openrewrite.Recipe
import org.openrewrite.Tree
import org.openrewrite.TreeVisitor
import org.openrewrite.groovy.GroovyVisitor
import org.openrewrite.java.tree.J
import org.openrewrite.java.tree.JLeftPadded
import org.openrewrite.java.tree.JavaSourceFile
import org.openrewrite.java.tree.Space
import org.openrewrite.marker.Markers

/**
 * Recipe to replace explicit getter calls with property access in Groovy.
 *
 * This aligns with CodeNarc rule: UnnecessaryGetter
 *
 * e.g. obj.getName() -> obj.name
 *
 * @see <a href="https://codenarc.org/codenarc-rules-unnecessary.html#unnecessarygetter">CodeNarc Rule</a>
 */
class RemoveUnnecessaryGetter : Recipe() {

    override fun getDisplayName(): String = "Remove unnecessary getter"

    override fun getDescription(): String =
        "Replaces explicit getter calls with property access (e.g. obj.getName() -> obj.name)."

    override fun getVisitor(): TreeVisitor<*, ExecutionContext> = object : GroovyVisitor<ExecutionContext>() {

        @Suppress("ReturnCount") // Guard clauses for early exit validation
        override fun visitMethodInvocation(method: J.MethodInvocation, ctx: ExecutionContext): J {
            val m = super.visitMethodInvocation(method, ctx) as J.MethodInvocation

            // Skip if has arguments (J.Empty represents empty argument list)
            if (m.arguments.isNotEmpty() && m.arguments.first() !is J.Empty) {
                return m
            }

            val name = m.name.simpleName

            // Exclusions
            if (name == "getClass") return m
            if (isInSpockMock(cursor)) return m

            // Extract property name from getter
            val propertyName = extractPropertyName(name) ?: return m

            // Build replacement AST nodes
            val newIdentifier = J.Identifier(
                Tree.randomId(),
                Space.EMPTY,
                Markers.EMPTY,
                emptyList(),
                propertyName,
                m.type,
                null,
            )

            return m.select?.let { select ->
                J.FieldAccess(
                    Tree.randomId(),
                    m.prefix,
                    m.markers,
                    select,
                    JLeftPadded.build(newIdentifier),
                    m.type,
                )
            } ?: newIdentifier.withPrefix(m.prefix).withMarkers(m.markers)
        }

        /**
         * Extracts property name from getter method name.
         * Returns null if not a valid getter pattern.
         */
        private fun extractPropertyName(name: String): String? =
            extractPropertySuffix(name, GET_PREFIX) ?: extractPropertySuffix(name, IS_PREFIX)

        private fun extractPropertySuffix(name: String, prefix: String): String? {
            if (!name.startsWith(prefix) || name.length <= prefix.length) return null
            val suffix = name.substring(prefix.length)
            // Skip getURL, getXML patterns (consecutive uppercase) and non-uppercase starts
            val isValidPropertyStart = suffix[0].isUpperCase() && !(suffix.length > 1 && suffix[1].isUpperCase())
            return if (isValidPropertyStart) suffix.replaceFirstChar { it.lowercase() } else null
        }

        /**
         * Checks if we're inside a Spock Mock/Spy/Stub closure.
         */
        private fun isInSpockMock(cursor: Cursor): Boolean {
            var c: Cursor? = cursor
            while (c != null) {
                val value = c.getValue<Any>()
                if (value is JavaSourceFile) break
                if (value is J.MethodInvocation && value.name.simpleName in SPOCK_METHODS) {
                    return true
                }
                c = c.parent
            }
            return false
        }
    }

    private companion object {
        private val SPOCK_METHODS = setOf("Mock", "Spy", "Stub")
        private const val GET_PREFIX = "get"
        private const val IS_PREFIX = "is"
    }
}
