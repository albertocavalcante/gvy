// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.provider

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RewriteParserProviderSecurityTest {

    @Test
    fun `parsing source with ASTTest does not execute code`() {
        val property = "gvy.test.rewrite.asttest"
        System.clearProperty(property)
        try {
            val source = """
                import groovy.transform.ASTTest

                @ASTTest(value = { System.setProperty('$property', 'ran') })
                class Exploit {}
            """.trimIndent()

            RewriteParserProvider().parse(source)

            assertNull(System.getProperty(property))
        } finally {
            System.clearProperty(property)
        }
    }

    @Test
    fun `parsing deeply nested source fails closed without stack overflow`() {
        val deeplyNested = "def x = " + "(".repeat(150) + "1" + ")".repeat(150)

        val unit = RewriteParserProvider().parse(deeplyNested)

        assertFalse(unit.isSuccessful)
        assertNotNull(unit.diagnostics().firstOrNull())
    }
}
