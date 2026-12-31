// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SemanticTypeFormatterTest {
    private val unknown = SemanticType.Unknown("internal diagnostic")
    private val explicitlyObject = SemanticType.Known("java.lang.Object")
    private val string = SemanticType.Known("java.lang.String")

    @Test
    fun `editor descriptions distinguish failed inference from dynamic Groovy and Object`() {
        val examples = listOf(
            unknown to "unresolved",
            SemanticType.Dynamic() to "def",
            explicitlyObject to "Object",
            SemanticType.Null to "null",
            SemanticType.Known("java.util.List", listOf(unknown)) to "List<unresolved>",
            SemanticType.Array(unknown) to "unresolved[]",
            SemanticType.Union(setOf(string, unknown)) to "String | unresolved",
        )
        for ((type, expected) in examples) {
            assertEquals(expected, SemanticTypeFormatter.formatForHover(type))
            assertEquals(expected, SemanticTypeFormatter.formatForCompletion(type))
        }
    }

    @Test
    fun `classpath names require a concrete type even inside arrays`() {
        for (type in listOf(unknown, SemanticType.Dynamic("String"), SemanticType.Null)) {
            assertNull(SemanticTypeFormatter.formatToFqn(type))
            assertNull(SemanticTypeFormatter.formatToFqn(SemanticType.Array(type)))
        }
        assertEquals("java.lang.Object", SemanticTypeFormatter.formatToFqn(explicitlyObject))
        assertEquals("java.lang.String[]", SemanticTypeFormatter.formatToFqn(SemanticType.Array(string)))
        assertEquals("int", SemanticTypeFormatter.formatToFqn(SemanticType.Primitive(PrimitiveKind.INT)))
    }

    @Test
    fun `classpath lookup never picks the first union member`() {
        assertNull(SemanticTypeFormatter.formatToFqn(SemanticType.Union(setOf(string, explicitlyObject))))
        assertNull(SemanticTypeFormatter.formatToFqn(SemanticType.Union(setOf(explicitlyObject, string))))
        assertNull(SemanticTypeFormatter.formatToFqn(SemanticType.Union(setOf(unknown, string))))
    }

    @Test
    fun `format renders source-style names for all SemanticType variants`() {
        val union = SemanticType.Union(setOf(string, SemanticType.Primitive(PrimitiveKind.INT)))
        val nestedArray = SemanticType.Array(SemanticType.Array(SemanticType.Primitive(PrimitiveKind.INT)))

        assertEquals("String", SemanticTypeFormatter.format(string))
        assertEquals("int", SemanticTypeFormatter.format(SemanticType.Primitive(PrimitiveKind.INT)))
        assertEquals("def", SemanticTypeFormatter.format(SemanticType.Dynamic()))
        assertEquals("might be String", SemanticTypeFormatter.format(SemanticType.Dynamic("might be String")))
        assertEquals("def", SemanticTypeFormatter.format(unknown))
        assertEquals("String | int", SemanticTypeFormatter.format(union))
        assertEquals("null", SemanticTypeFormatter.format(SemanticType.Null))
        assertEquals("String[]", SemanticTypeFormatter.format(SemanticType.Array(string)))
        assertEquals("int[][]", SemanticTypeFormatter.format(nestedArray))
    }
}
