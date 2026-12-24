// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api.syntax

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GroovySyntaxFeaturesTest {
    @Test
    fun `the table keeps the corpus feature ids and versions`() {
        val v3 = listOf(
            "lambda",
            "method-reference",
            "not-in",
            "not-instanceof",
            "identity-comparison",
            "elvis-assignment",
            "safe-index",
            "do-while",
            "var-declaration",
            "try-with-resources",
            "array-initializer",
            "interface-default-method",
        )
        val v4 = listOf("switch-arrow", "switch-expression", "record", "sealed", "non-sealed", "permits")

        assertEquals(v3 + v4, GroovySyntaxFeatures.all.map { it.id })
        assertEquals(v3.toSet(), GroovySyntaxFeatures.all.filter { it.since == GroovySyntaxVersion.V3_0 }.ids())
        assertEquals(v4.toSet(), GroovySyntaxFeatures.all.filter { it.since == GroovySyntaxVersion.V4_0 }.ids())
    }

    @Test
    fun `every feature has a label and can be found by id`() {
        GroovySyntaxFeatures.all.forEach {
            assertTrue(it.label.isNotBlank(), it.id)
            assertEquals(it, GroovySyntaxFeatures.find(it.id))
        }
        assertNull(GroovySyntaxFeatures.find("no-such-feature"))
    }

    @Test
    fun `newerThan lists what a target cannot use`() {
        assertEquals(GroovySyntaxFeatures.all, GroovySyntaxFeatures.newerThan(GroovySyntaxVersion.V2_4))
        assertEquals(
            GroovySyntaxFeatures.all.filter { it.since == GroovySyntaxVersion.V4_0 },
            GroovySyntaxFeatures.newerThan(GroovySyntaxVersion.V3_0),
        )
        assertTrue(GroovySyntaxFeatures.newerThan(GroovySyntaxVersion.V4_0).isEmpty())
    }

    private fun List<GroovySyntaxFeature>.ids(): Set<String> = map { it.id }.toSet()
}
