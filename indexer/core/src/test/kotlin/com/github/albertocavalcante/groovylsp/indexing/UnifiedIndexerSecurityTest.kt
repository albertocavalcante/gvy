// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovylsp.indexing

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class UnifiedIndexerSecurityTest {

    @Test
    fun `skips deeply nested source without overflowing the stack`() {
        var starts = 0
        var ends = 0
        var definitions = 0
        val writer = object : IndexWriter {
            override fun visitDocumentStart(path: String, content: String) {
                starts++
            }

            override fun visitDefinition(range: Range, symbol: String, isLocal: Boolean, documentation: String?) {
                definitions++
            }

            override fun visitReference(range: Range, symbol: String, isDefinition: Boolean) = Unit

            override fun visitDocumentEnd() {
                ends++
            }

            override fun close() = Unit
        }

        val deeplyNested = "(".repeat(150) + "1" + ")".repeat(150)
        UnifiedIndexer(listOf(writer)).indexDocument("Deep.groovy", deeplyNested)

        assertEquals(1, starts)
        assertEquals(1, ends)
        assertEquals(0, definitions)
    }
}
