// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.syntax

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxCheckResult
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersion
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersionChecks
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class NativeSyntaxVersionCheckTest {
    private val check = assertNotNull(GroovySyntaxVersionChecks.default(), "registered in META-INF/services")

    @Test
    fun `the service registration finds the native check`() {
        assertIs<NativeSyntaxVersionCheck>(check)
    }

    @Test
    fun `a lambda is found for 2_4 and not for 3_0`() {
        val source = "Runnable r = () -> 1\n"

        val at24 = assertIs<GroovySyntaxCheckResult.Checked>(check.check(source, "a.groovy", GroovySyntaxVersion.V2_4))
        val at30 = assertIs<GroovySyntaxCheckResult.Checked>(check.check(source, "a.groovy", GroovySyntaxVersion.V3_0))

        assertEquals(listOf("lambda"), at24.findings.map { it.featureId })
        assertEquals(emptyList(), at30.findings)
    }

    @Test
    fun `source that does not parse is not parseable with its position`() {
        val result = assertIs<GroovySyntaxCheckResult.NotParseable>(
            check.check("def x = (\n", "a.groovy", GroovySyntaxVersion.V2_4),
        )

        assertEquals(true, result.line != null)
    }
}
