// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api.untrusted

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UntrustedAstParserClassBodyLimitTest {

    @Test
    fun `rejects class methods that exceed maxStatements`() {
        val body = (1..20).joinToString("\n") { "def v$it = $it" }
        val source = "class Big {\nvoid run() {\n$body\n}\n}"

        val result = UntrustedAstParser.parse(source, "Big.groovy", UntrustedParseLimits(maxStatements = 5))

        assertTrue(result is UntrustedParseResult.Rejected, "Class method statements must count toward maxStatements")
    }
}
