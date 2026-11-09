package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.ast.symbols.Symbol
import com.github.albertocavalcante.gvy.semantics.db.ImplementationQuery
import com.github.albertocavalcante.gvy.semantics.db.OccurrenceRole
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SemanticContextOwnershipTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `an unchanged target replaces semantic bindings when an open dependency changes`(): Unit = runTest {
        val fixture = ArtifactOwnershipFixture(directory, StandardTestDispatcher(testScheduler))
        val target = "import before.*\nimport after.*\nclass Example extends Chosen { String currentMember }"
        val dependency = directory.resolve("src/Chosen.groovy").toUri()
        val before = "package before\nabstract class Chosen {}"
        val after = "package after\nabstract class Chosen {}"
        Files.writeString(fixture.path, target)
        fixture.documents.put(fixture.uri, target, 1)
        fixture.documents.put(dependency, before, 1)
        val unchangedTarget = assertNotNull(fixture.documents.getSnapshot(fixture.uri))
        assertTrue(fixture.service.compile(dependency, before).isSuccess)
        assertTrue(fixture.service.compile(fixture.uri, target).isSuccess)
        val original = fixture.assertPublished(target, "currentMember")
        assertFalse(original.parsed.outcome.isDegraded)
        assertEquals("before.Chosen", original.parsed.ast?.classes?.single()?.superClass?.name)
        val index = assertNotNull(fixture.service.getWorkspaceSymbolIndex())
        val initialFacts = index.implementationSnapshot
        val oldParent = assertNotNull(initialFacts[dependency])
        val oldDeclaration = oldParent.document.occurrences.single {
            it.symbol == "before/Chosen#" && it.role == OccurrenceRole.DEFINITION
        }
        assertEquals(
            listOf(fixture.uri),
            ImplementationQuery.find(initialFacts, dependency, oldDeclaration).map { it.uri },
        )

        fixture.documents.update(dependency, after, 2)
        assertSame(unchangedTarget, fixture.documents.getSnapshot(fixture.uri))
        assertTrue(fixture.service.compile(dependency, after).isSuccess)
        assertTrue(fixture.service.compile(fixture.uri, target).isSuccess)

        val parsed = assertNotNull(fixture.service.getParseResult(fixture.uri))
        val symbols = assertNotNull(fixture.service.getSymbolStorage(fixture.uri))
        assertNotSame(original.parsed, parsed)
        assertNotSame(original.symbols, symbols)
        assertFalse(parsed.outcome.isDegraded)
        assertEquals("after.Chosen", parsed.ast?.classes?.single()?.superClass?.name)
        val indexedClass = symbols.getSymbols(fixture.uri).filterIsInstance<Symbol.Class>()
            .single { it.name == "Example" }
        assertEquals("after.Chosen", indexedClass.node.superClass.name)
        val current = assertNotNull(index.getDocumentSnapshot(fixture.uri))
        assertEquals(target, current.sourceText)
        assertTrue(current.document.occurrences.any {
            it.symbol == "after/Chosen#" && it.role == OccurrenceRole.TYPE_REF
        }, "Semantic bindings must describe the new compiler context")
        assertFalse(current.document.occurrences.any { it.symbol == "before/Chosen#" })
        assertNotSame(original.semantic, current.document)

        val currentFacts = index.implementationSnapshot
        assertSame(current.document, currentFacts[fixture.uri]?.document)
        val newDeclaration = assertNotNull(currentFacts[dependency]).document.occurrences.single {
            it.symbol == "after/Chosen#" && it.role == OccurrenceRole.DEFINITION
        }
        assertEquals(
            listOf(fixture.uri),
            ImplementationQuery.find(currentFacts, dependency, newDeclaration).map { it.uri },
        )
        // Keep the actual detached old declaration as an independent probe of the target's new ancestry.
        assertTrue(ImplementationQuery.find(currentFacts + (dependency to oldParent), dependency, oldDeclaration).isEmpty())
        assertSame(unchangedTarget, fixture.documents.getSnapshot(fixture.uri))
        assertEquals(after, fixture.requests.last { it.uri == fixture.uri }.openSources[dependency])

        fixture.service.compile(fixture.uri, target)
        assertSame(parsed, fixture.service.getParseResult(fixture.uri), "An equivalent context still reuses its parse")
        assertSame(current.document, index.getDocument(fixture.uri), "An equivalent semantic phase remains reusable")
    }
}
