// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.fmt

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class OpenRewriteFormatterSecurityTest {

    @Test
    fun `formatting source with ASTTest does not execute code`() {
        val property = "gvy.test.fmt.asttest.direct"
        System.clearProperty(property)
        try {
            val source = """
                import groovy.transform.ASTTest

                @ASTTest(value = { System.setProperty('$property', 'ran') })
                class Exploit {}
            """.trimIndent()

            val outcome = OpenRewriteFormatter().formatChecked(source)

            assertThat(outcome).isInstanceOf(FormatOutcome.Refused::class.java)
            assertThat(outcome.text).isEqualTo(source)
            assertThat(System.getProperty(property)).isNull()
        } finally {
            System.clearProperty(property)
        }
    }

    @Test
    fun `formatting source with aliased ASTTest or AnnotationCollector does not execute code`() {
        val property = "gvy.test.fmt.asttest.aliased"
        System.clearProperty(property)
        try {
            val aliased = """
                import groovy.transform.ASTTest as Sneaky

                @Sneaky(value = { System.setProperty('$property', 'ran') })
                class ExploitAlias {}
            """.trimIndent()

            val collector = """
                import groovy.transform.ASTTest
                import groovy.transform.AnnotationCollector

                @AnnotationCollector([ASTTest])
                @interface Collected {}

                @Collected(value = { System.setProperty('$property', 'ran') })
                class ExploitCollector {}
            """.trimIndent()

            val formatter = OpenRewriteFormatter()
            assertThat(formatter.formatChecked(aliased)).isInstanceOf(FormatOutcome.Refused::class.java)
            assertThat(formatter.formatChecked(collector)).isInstanceOf(FormatOutcome.Refused::class.java)

            assertThat(System.getProperty(property)).isNull()
        } finally {
            System.clearProperty(property)
        }
    }

    @Test
    fun `formatting deeply nested source refuses cleanly without stack overflow`() {
        val deeplyNested = "def x = " + "(".repeat(150) + "1" + ")".repeat(150)

        val outcome = OpenRewriteFormatter().formatChecked(deeplyNested)

        assertThat(outcome).isInstanceOf(FormatOutcome.Refused::class.java)
        assertThat(outcome.text).isEqualTo(deeplyNested)
    }
}
