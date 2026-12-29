// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GroovyParserSecurityTest {

    @Test
    fun `refuses deeply nested source before invoking Groovy compiler`() {
        val deeplyNested = "(".repeat(150) + "1" + ")".repeat(150)

        val result = GroovyParser().parse(deeplyNested)

        assertFalse(result.isSuccessful)
        assertTrue(result.problems.any { it.isError && it.message.contains("nesting", ignoreCase = true) })
    }
}
