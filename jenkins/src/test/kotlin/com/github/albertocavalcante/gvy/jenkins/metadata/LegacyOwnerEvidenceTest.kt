// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.metadata

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Legacy contributions without owner evidence join the sole evidenced record of their namespace. */
class LegacyOwnerEvidenceTest {
    private val curated = TypedSymbol(
        id = "curated",
        name = "sh",
        kind = SymbolKind.EXECUTABLE_STEP,
        ownerPlugin = "workflow-durable-task-step",
        ownerEvidence = OwnerEvidence.CURATED,
        legacyDerived = true,
        parameters = listOf(TypedParameter("script", "String", Requiredness.REQUIRED)),
        documentation = "Curated docs",
    )

    private val unattributed = TypedSymbol(
        id = "scanned",
        name = "sh",
        kind = SymbolKind.EXECUTABLE_STEP,
        legacyDerived = true,
        parameters = listOf(TypedParameter("extra", "String")),
        provenance = MetadataProvenance(SourceKind.STATIC_DISCOVERY, plugin = "scanned-plugin-1.0"),
        documentation = "Scanned docs",
    )

    @Test
    fun `unattributed contribution enriches the evidenced record and keeps its owner`() {
        val merged = TypedCatalogue(symbols = listOf(curated)).withLegacyContributions(listOf(unattributed))

        val symbol = assertNotNull(merged.unique(SymbolKind.EXECUTABLE_STEP, "sh"))
        assertEquals("curated", symbol.id)
        assertEquals("workflow-durable-task-step", symbol.ownerPlugin)
        assertEquals(OwnerEvidence.CURATED, symbol.ownerEvidence)
        assertEquals(listOf("script", "extra"), symbol.parameters.map { it.name })
        assertEquals("Scanned docs", symbol.documentation)
        assertEquals(listOf(unattributed.provenance), symbol.contributors)
    }

    @Test
    fun `evidenced contribution adopts the unattributed record and supplies its owner`() {
        val merged = TypedCatalogue(symbols = listOf(unattributed)).withLegacyContributions(listOf(curated))

        val symbol = assertNotNull(merged.unique(SymbolKind.EXECUTABLE_STEP, "sh"))
        assertEquals("scanned", symbol.id)
        assertEquals("workflow-durable-task-step", symbol.ownerPlugin)
        assertEquals(OwnerEvidence.CURATED, symbol.ownerEvidence)
        assertEquals(listOf("extra", "script"), symbol.parameters.map { it.name })
        assertEquals("Curated docs", symbol.documentation)
    }

    @Test
    fun `conflicting evidenced owners remain separate candidates`() {
        val other = curated.copy(id = "other", ownerPlugin = "another-plugin", ownerEvidence = OwnerEvidence.DESCRIPTOR)

        val merged = TypedCatalogue(symbols = listOf(curated)).withLegacyContributions(listOf(other))

        assertEquals(2, merged.candidates(SymbolKind.EXECUTABLE_STEP, "sh").size)
        assertNull(merged.unique(SymbolKind.EXECUTABLE_STEP, "sh"))
    }

    @Test
    fun `unattributed contribution does not choose between conflicting evidenced owners`() {
        val other = curated.copy(id = "other", ownerPlugin = "another-plugin", ownerEvidence = OwnerEvidence.DESCRIPTOR)

        val merged = TypedCatalogue(symbols = listOf(curated, other)).withLegacyContributions(listOf(unattributed))

        assertEquals(3, merged.candidates(SymbolKind.EXECUTABLE_STEP, "sh").size)
    }

    @Test
    fun `two unattributed records remain separate candidates`() {
        val second = unattributed.copy(id = "second", parameters = emptyList())

        val merged = TypedCatalogue(symbols = listOf(unattributed)).withLegacyContributions(listOf(second))

        assertEquals(2, merged.candidates(SymbolKind.EXECUTABLE_STEP, "sh").size)
    }

    @Test
    fun `canonical records and other namespaces are never joined by a missing owner`() {
        val canonical = curated.copy(id = "canonical", legacyDerived = false)
        val scoped = curated.copy(id = "scoped", contexts = listOf("node"))
        val global = curated.copy(id = "global", kind = SymbolKind.GLOBAL)

        for (existing in listOf(canonical, scoped, global)) {
            val merged = TypedCatalogue(symbols = listOf(existing)).withLegacyContributions(listOf(unattributed))
            assertEquals(2, merged.symbols.size, "${existing.id} must not absorb the unattributed record")
        }
    }
}
