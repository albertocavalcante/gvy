// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class TextImportParserTest {

    @Test
    fun `parses imports after block comment containing double slashes`() {
        val content = """
            /* http://example.com */
            import java.util.Date
        """.trimIndent()

        val info = TextImportParser.parse(content)

        assertEquals(setOf("java.util.Date"), info.explicitImports)
        assertEquals(emptySet(), info.starImports)
    }

    @Test
    fun `ignores identifiers prefixed with import`() {
        val content = """
            importHelper()
            imported = true
        """.trimIndent()

        val info = TextImportParser.parse(content)

        assertEquals(emptySet(), info.explicitImports)
        assertEquals(emptySet(), info.starImports)
    }

    @Test
    fun `strips alias from aliased imports`() {
        val content = """
            import java.util.List as MyList
            import java.util.Map as M;
        """.trimIndent()

        val info = TextImportParser.parse(content)

        assertEquals(setOf("java.util.List", "java.util.Map"), info.explicitImports)
        assertEquals(emptySet(), info.starImports)
    }

    @Test
    fun `ignores imports inside block comments and triple-quoted strings`() {
        val content = "/*\nimport fake.Commented\n*/\ns = \"\"\"\nimport fake.Quoted\n\"\"\"\nimport java.util.Set"

        val info = TextImportParser.parse(content)

        assertEquals(setOf("java.util.Set"), info.explicitImports)
    }

    @Test
    fun `parses commented package, multi-line imports, and star imports while ignoring static imports`() {
        val content = """
            package/*comment*/com.example
            import static java.lang.Math.PI
            import java.util.
                Date
            import java.io.*
            class Foo {}
        """.trimIndent()

        val info = TextImportParser.parse(content)

        assertEquals("com.example", info.packageName)
        assertEquals(setOf("java.util.Date"), info.explicitImports)
        assertEquals(setOf("java.io"), info.starImports)
    }
}
