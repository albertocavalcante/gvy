// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api.syntax

import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFindingKind.MEANING_DIFFERS
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFindingKind.UNSUPPORTED
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GroovySyntaxFeaturesTest {
    private val v24 = GroovySyntaxVersion.V2_4
    private val v25 = GroovySyntaxVersion(2, 5)
    private val v30 = GroovySyntaxVersion.V3_0
    private val v40 = GroovySyntaxVersion.V4_0

    @Test
    fun `the table keeps the corpus feature ids and versions`() {
        val bothAt30 = listOf(
            "lambda",
            "method-reference",
            "not-in",
            "not-instanceof",
            "identity-comparison",
            "elvis-assignment",
            "safe-index",
            "do-while",
            "try-with-resources",
            "array-initializer",
            "interface-default-method",
            "for-classic-comma",
            "for-multi-assignment",
            "nested-code-block",
            "decimal-no-leading-zero",
            "intersection-cast-lambda",
            "var-multi-assignment",
        )
        val bothAt40 = listOf(
            "switch-arrow",
            "switch-expression",
            "sealed",
            "non-sealed",
            "permits",
            "range-exclusive-left",
        )
        val pairs = GroovySyntaxFeatures.all.associate { it.id to (it.compilesSince to it.meaningSince) }

        assertEquals(
            (bothAt30 + bothAt40 + listOf("var-declaration", "inner-class-new", "record")).toSet(),
            pairs.keys,
        )
        bothAt30.forEach { assertEquals(v30 to v30, pairs[it], it) }
        bothAt40.forEach { assertEquals(v40 to v40, pairs[it], it) }
        assertEquals(null to v30, pairs["var-declaration"])
        assertEquals(null to v30, pairs["inner-class-new"])
        assertEquals(v30 to v40, pairs["record"])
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
    fun `a reason is present exactly when compiling and meaning differ`() {
        val withReason = GroovySyntaxFeatures.all.filter { it.meaningDiffersReason != null }.map { it.id }.toSet()

        assertEquals(setOf("var-declaration", "inner-class-new", "record"), withReason)
    }

    @Test
    fun `a construct that does not compile is an error until it compiles`() {
        val identity = GroovySyntaxFeatures.IDENTITY_COMPARISON

        assertEquals(UNSUPPORTED, identity.kindFor(v24))
        assertEquals(UNSUPPORTED, identity.kindFor(v25))
        assertNull(identity.kindFor(v30))
        assertNull(identity.kindFor(v40))
    }

    @Test
    fun `a construct that compiles with another meaning is a warning until it has its meaning`() {
        val record = GroovySyntaxFeatures.RECORD

        assertEquals(UNSUPPORTED, record.kindFor(v24))
        assertEquals(UNSUPPORTED, record.kindFor(v25))
        assertEquals(MEANING_DIFFERS, record.kindFor(v30))
        assertNull(record.kindFor(v40))
    }

    @Test
    fun `a construct that always compiles is only a warning below its meaning`() {
        listOf(GroovySyntaxFeatures.VAR_DECLARATION, GroovySyntaxFeatures.INNER_CLASS_NEW).forEach {
            assertEquals(MEANING_DIFFERS, it.kindFor(v24), it.id)
            assertEquals(MEANING_DIFFERS, it.kindFor(v25), it.id)
            assertNull(it.kindFor(v30), it.id)
            assertNull(it.kindFor(v40), it.id)
        }
    }

    @Test
    fun `affectedBy lists what a target rejects or reads differently`() {
        assertEquals(GroovySyntaxFeatures.all, GroovySyntaxFeatures.affectedBy(v24))
        assertEquals(
            GroovySyntaxFeatures.all.filter { it.meaningSince == v40 }.map { it.id }.toSet(),
            GroovySyntaxFeatures.affectedBy(v30).map { it.id }.toSet(),
        )
        assertTrue(GroovySyntaxFeatures.affectedBy(v40).isEmpty())
    }

    @Test
    fun `an inconsistent feature is rejected`() {
        assertThrows<IllegalArgumentException> { GroovySyntaxFeature("x", "x", v40, v30) }
        assertThrows<IllegalArgumentException> { GroovySyntaxFeature("x", "x", v30, v40) }
        assertThrows<IllegalArgumentException> { GroovySyntaxFeature("x", "x", v30, v30, "why") }
        assertThrows<IllegalArgumentException> { GroovySyntaxFeature("x", "x", null, v30, " ") }
        assertThrows<IllegalArgumentException> { GroovySyntaxFeature("", "x", v30, v30) }
        GroovySyntaxFeature("x", "x", null, v24)
    }
}
