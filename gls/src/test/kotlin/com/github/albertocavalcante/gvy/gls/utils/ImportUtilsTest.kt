// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.utils

import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ImportUtilsTest {

    @Test
    fun `ignores commented-out import and inserts outside block comment`() {
        val content = """
            /*
            import fake.Foo
            */
            class Bar {}
        """.trimIndent()

        assertEquals(emptySet(), ImportUtils.extractExistingImports(content))
        assertEquals(Position(0, 0), ImportUtils.findImportInsertPosition(content))
    }

    @Test
    fun `ignores string-literal imports and strips aliases`() {
        val content = "import java.util.List as MyList\ns = \"\"\"\nimport fake.Quoted\n\"\"\"\nclass Bar {}"

        assertEquals(setOf("java.util.List"), ImportUtils.extractExistingImports(content))
        assertEquals(Position(1, 0), ImportUtils.findImportInsertPosition(content))
    }

    @Test
    fun `advances insert position past open block comment after package or import`() {
        val afterPackage = """
            package com.example /*
            multiline comment
            */
            class Bar {}
        """.trimIndent()

        val afterImport = """
            import java.util.Date /*
            multiline comment
            */
            class Bar {}
        """.trimIndent()

        assertEquals(Position(3, 0), ImportUtils.findImportInsertPosition(afterPackage))
        assertEquals(Position(3, 0), ImportUtils.findImportInsertPosition(afterImport))
    }

    @Test
    fun `ignores identifiers prefixed with import`() {
        val content = """
            importHelper()
            imported = true
        """.trimIndent()

        assertEquals(emptySet(), ImportUtils.extractExistingImports(content))
        assertEquals(Position(0, 0), ImportUtils.findImportInsertPosition(content))
    }
}
