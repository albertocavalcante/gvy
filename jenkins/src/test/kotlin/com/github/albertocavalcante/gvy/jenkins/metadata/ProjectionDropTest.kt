// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.metadata

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** A uniquely selected symbol without a legacy view carries a stated reason and stays in the catalogue. */
class ProjectionDropTest {
    private val step = TypedSymbol(
        id = "step",
        name = "deploy",
        kind = SymbolKind.EXECUTABLE_STEP,
        ownerPlugin = "p",
        ownerEvidence = OwnerEvidence.CURATED,
        parameters = listOf(TypedParameter("target", "String")),
    )

    @Test
    fun `a representable symbol has no drop reason and is projected`() {
        assertNull(step.unqualifiedDrop())
        assertNull(step.legacyShapeDrop(requireOwner = true))
        assertNotNull(TypedCatalogue(symbols = listOf(step)).projectSteps(SymbolKind.EXECUTABLE_STEP)["deploy"])
    }

    @Test
    fun `an untyped parameter is a stated drop in every legacy view`() {
        val untyped = step.copy(parameters = listOf(TypedParameter("target", null)))
        val catalogue = TypedCatalogue(symbols = listOf(untyped))

        assertEquals(ProjectionDrop.UNTYPED_PARAMETER, untyped.legacyShapeDrop())
        assertNull(catalogue.projectSteps(SymbolKind.EXECUTABLE_STEP)["deploy"])
        assertNull(catalogue.projectBundledSteps()["deploy"])
        assertEquals(listOf(untyped), catalogue.candidates(SymbolKind.EXECUTABLE_STEP, "deploy"))
    }

    @Test
    fun `repeated parameter names are a stated drop`() {
        val repeated = step.copy(
            parameters = listOf(TypedParameter("target", "String"), TypedParameter("target", "int")),
        )

        assertEquals(ProjectionDrop.DUPLICATE_PARAMETER, repeated.legacyShapeDrop())
        assertNull(TypedCatalogue(symbols = listOf(repeated)).projectSteps(SymbolKind.EXECUTABLE_STEP)["deploy"])
    }

    @Test
    fun `views that need an owner state its absence`() {
        val option = step.copy(kind = SymbolKind.OPTION, ownerPlugin = null, contexts = listOf("options"))

        assertEquals(ProjectionDrop.UNKNOWN_OWNER, option.legacyShapeDrop(requireOwner = true))
        assertNull(option.legacyShapeDrop())
        assertNull(TypedCatalogue(symbols = listOf(option)).projectOptions(SymbolKind.OPTION, "options")["deploy"])
    }

    @Test
    fun `contextual GDSL is published unqualified while unavailable symbols state why they are not`() {
        val closureContext = Json.parseToJsonElement("""{"scope":{"type":"closure"}}""").jsonObject
        val contextual = step.copy(provenance = MetadataProvenance(SourceKind.GDSL), gdslContext = closureContext)
        val unavailable = step.copy(availability = Availability.UNAVAILABLE)

        assertNull(contextual.unqualifiedDrop())
        assertNotNull(TypedCatalogue(symbols = listOf(contextual)).projectSteps(SymbolKind.EXECUTABLE_STEP)["deploy"])
        assertEquals(ProjectionDrop.UNAVAILABLE, unavailable.unqualifiedDrop())
        val catalogue = TypedCatalogue(symbols = listOf(unavailable))
        assertNull(catalogue.projectSteps(SymbolKind.EXECUTABLE_STEP)["deploy"])
        assertEquals(listOf(unavailable), catalogue.candidates(SymbolKind.EXECUTABLE_STEP, "deploy"))
    }

    @Test
    fun `same-name GDSL declarations give one view with every parameter`() {
        val gdsl = MetadataProvenance(SourceKind.GDSL)
        val positional =
            step.copy(id = "positional", ownerPlugin = null, provenance = gdsl, positional = listOf("target"))
        val named = step.copy(
            id = "named",
            ownerPlugin = null,
            provenance = gdsl,
            parameters = listOf(TypedParameter("target", "String"), TypedParameter("dryRun", "boolean")),
            documentation = "Deploys",
        )
        val catalogue = TypedCatalogue(symbols = listOf(positional, named))

        val view = assertNotNull(catalogue.projectSteps(SymbolKind.EXECUTABLE_STEP)["deploy"])

        assertEquals(setOf("target", "dryRun"), view.namedParams.keys)
        assertEquals(listOf("target"), view.positionalParams)
        assertEquals("Deploys", view.documentation)
        assertEquals(2, catalogue.candidates(SymbolKind.EXECUTABLE_STEP, "deploy").size)
    }
}
