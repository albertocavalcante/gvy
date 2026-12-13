// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.indexing

import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.TypeConstants
import com.github.albertocavalcante.gvy.semantics.db.GroovySemanticDB
import com.github.albertocavalcante.gvy.semantics.db.ImplementationFacts
import com.github.albertocavalcante.gvy.semantics.db.Range
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocument
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocumentBuilder
import com.github.albertocavalcante.gvy.semantics.db.SymbolInfo
import com.github.albertocavalcante.gvy.semantics.db.SymbolKind
import com.github.albertocavalcante.gvy.semantics.workspace.MemberLookup
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class FrozenMemberLookupTest {
    private val uri = URI.create("file:///workspace/C.groovy")

    private fun publish(index: WorkspaceSymbolIndex, vararg files: Pair<URI, String>) {
        val unit = CompilationUnit()
        val sources = files.map { (file, text) -> unit.addSource(file.toString(), text) }
        unit.compile(Phases.CANONICALIZATION)
        files.zip(sources).forEach { (file, source) ->
            val doc = SemanticDocumentBuilder(source.ast, file.first).build()
            index.updateDocument(file.first, doc, file.second, ImplementationFacts.build(source.ast))
        }
    }

    @Test
    fun `live and captured members walk visible ancestors once and preserve overrides and overloads`() {
        val parent = URI.create("file:///workspace/Parent.groovy")
        val hidden = mutableSetOf<URI>()
        val index = WorkspaceSymbolIndex(GroovySemanticDB()) { hidden }
        publish(
            index,
            parent to """
                package demo
                interface Root { void shared() }
                interface Left extends Root {}
                interface Right extends Root {}
                class Base { void read() {}; void read(String text) {}; private void secret() {} }
                class Parent extends Base { String title; private int hiddenField; void parentOnly() {} }
            """.trimIndent(),
            uri to "package demo; abstract class C extends Parent implements Left, Right { void read() {} }",
        )
        assertEquals("demo/Parent", index.getSuperclass("demo/C"))
        assertEquals(listOf("demo/Left", "demo/Right"), index.getInterfaces("demo/C"))
        assertEquals(listOf("demo/Parent", "demo/Base", "java/lang/Object"), index.getInheritanceChain("demo/C"))
        val captured = index.captureMembers(hidden)
        for (lookup in listOf(index, captured)) {
            val direct = lookup.getAllMembers("demo/C", false)
            assertEquals(listOf("read"), direct.map { it.name })
            val all = lookup.getAllMembers("demo/C", true)
            assertEquals(direct, all.take(direct.size))
            assertEquals(listOf("parentOnly", "read", "read", "shared", "title"), all.map { it.name }.sorted())
        }
        hidden.add(parent)
        assertEquals(listOf("demo/Parent"), index.getInheritanceChain("demo/C"))
        assertEquals(listOf("read"), index.getAllMembers("demo/C").map { it.name })
        assertEquals(index.getAllMembers("demo/C"), index.captureMembers(hidden).getAllMembers("demo/C"))
        index.clear()
        assertTrue(index.getAllMembers("demo/C").isEmpty())
        assertEquals(5, captured.getAllMembers("demo/C").size)
    }

    @Test
    fun `changing only the parent retires derived members without changing old captures`() {
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        fun source(parent: String) = "class A { void a() {} }; class B { void b() {} }; class C extends $parent {}"
        publish(index, uri to source("A"))
        val captured = index.captureMembers(emptySet())
        publish(index, uri to "  " + source("A"))
        assertEquals(captured.version, index.version)
        publish(index, uri to source("B"))
        assertTrue(index.version > captured.version)
        assertEquals(listOf("a"), captured.getAllMembers("C").map { it.name })
        assertEquals(listOf("b"), index.getAllMembers("C").map { it.name })
    }

    @Test
    fun `generic overrides use the receiver type while distinct overloads remain visible`() {
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        publish(
            index,
            uri to """
                interface Reader<T> { void read(T value); void read(int count) }
                abstract class C implements Reader<String> { void read(String value) {} }
            """.trimIndent(),
        )
        for (lookup in listOf(index, index.captureMembers(emptySet()))) {
            assertEquals(
                listOf("C#read(String).", "Reader#read(int)."),
                lookup.getAllMembers("C").map { it.symbolId },
            )
        }
    }

    @Test
    fun `reordering type parameters changes which parent overload is hidden`() {
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        fun source(parameters: String) = """
            interface Reader<$parameters> { void read(T value) }
            abstract class C implements Reader<String, Integer> { void read(String value) {} }
        """.trimIndent()
        publish(index, uri to source("T, U"))
        val captured = index.captureMembers(emptySet())
        publish(index, uri to source("U, T"))
        assertEquals(listOf("C#read(String)."), captured.getAllMembers("C").map { it.symbolId })
        assertEquals(listOf("C#read(String).", "Reader#read(Object)."), index.getAllMembers("C").map { it.symbolId })
        assertTrue(index.version > captured.version)
    }

    @Test
    fun `a private field hides an ancestor field without becoming inheritable`() {
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        publish(index, uri to "class A { public int x }; class B extends A { private int x }; class C extends B {}")
        for (lookup in listOf(index, index.captureMembers(emptySet()))) {
            assertEquals(listOf("B#x."), lookup.getAllMembers("B").map { it.symbolId })
            assertTrue(lookup.getAllMembers("C").isEmpty())
        }
    }

    @Test
    fun `a concrete trait method wins over the superclass but a plain interface does not`() {
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        publish(
            index,
            uri to """
                trait T { String read() { 'T' } }
                trait ChildTrait extends T {}
                interface ViaInterface extends T {}
                interface I { Object run() }
                class A { Object read() { 'A' }; String run() { 'A' } }
                class C extends A implements T, I {}
                class D extends A implements ChildTrait {}
                class E extends A implements ViaInterface {}
            """.trimIndent(),
        )
        for (lookup in listOf(index, index.captureMembers(emptySet()))) {
            val ids = lookup.getAllMembers("C").associate { it.name to it.symbolId }
            assertEquals("T#read().", ids["read"])
            assertEquals("A#run().", ids["run"])
            for (owner in listOf("D", "E")) {
                assertEquals("T#read().", lookup.getAllMembers(owner).single { it.name == "read" }.symbolId)
            }
        }
    }

    @Test
    fun `the more specific interface wins in either declaration order`() {
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        publish(
            index,
            uri to """
                interface A { Object read() }
                interface B extends A { String read() }
                abstract class C implements A, B {}
                abstract class D implements B, A {}
            """.trimIndent(),
        )
        for (lookup in listOf(index, index.captureMembers(emptySet()))) {
            for (owner in listOf("C", "D")) {
                assertEquals(listOf("B#read()."), lookup.getAllMembers(owner).map { it.symbolId })
            }
        }
    }

    @Test
    fun `package members stop at the first superclass edge outside their package`() {
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        publish(
            index,
            uri to """
                package a
                import groovy.transform.PackageScope
                class A { @PackageScope int x; @PackageScope void read() {}; protected void visible() {} }
                class Local extends A {}
            """.trimIndent(),
            URI.create("file:///Cross.groovy") to "package b; class Cross extends a.A {}",
            URI.create("file:///Back.groovy") to "package a; class Back extends b.Cross {}",
        )
        for (lookup in listOf(index, index.captureMembers(emptySet()))) {
            assertEquals(setOf("x", "read", "visible"), lookup.getAllMembers("a/Local").map { it.name }.toSet())
            for (owner in listOf("b/Cross", "a/Back")) {
                assertEquals(listOf("visible"), lookup.getAllMembers(owner).map { it.name })
            }
        }
    }

    @Test
    fun `visibility changes retire inherited members even with identical symbol IDs`() {
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        fun source(access: String) = "class A { $access void read() {} }; class C extends A {}"
        publish(index, uri to source("public"))
        val captured = index.captureMembers(emptySet())
        publish(index, uri to source("private"))
        assertTrue(index.version > captured.version)
        assertEquals(listOf("read"), captured.getAllMembers("C").map { it.name })
        assertTrue(index.getAllMembers("C").isEmpty())
        assertEquals(listOf("read"), index.getAllMembers("A").map { it.name })
    }

    @Test
    fun `captured lookup remains consistent across concurrent workspace publication`() {
        val db = GroovySemanticDB()
        val index = WorkspaceSymbolIndex(db)
        index.updateDocument(uri, document(TypeConstants.STRING))
        val captured = capture(index)
        val initialVersion = captured.version
        val started = CountDownLatch(1)
        val published = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val reader = executor.submit<List<SemanticType?>> {
                val before = captured.findField("C", "value")?.type
                started.countDown()
                check(published.await(30, TimeUnit.SECONDS))
                listOf(
                    before,
                    captured.findField("C", "value")?.type,
                    captured.findMethods("C", "read", 0).single().type,
                )
            }
            assertTrue(started.await(30, TimeUnit.SECONDS))
            index.updateDocument(uri, document(TypeConstants.INT))
            published.countDown()
            assertEquals(
                listOf(TypeConstants.STRING, TypeConstants.STRING, TypeConstants.STRING),
                reader.get(30, TimeUnit.SECONDS),
            )
            assertEquals(initialVersion, captured.version)
            assertEquals(TypeConstants.INT, index.findField("C", "value")?.type)
        } finally {
            published.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `capture preserves ordered duplicates and a copied shadow set`() {
        val db = GroovySemanticDB()
        val second = URI.create("file:///workspace/other/C.groovy")
        val hidden = mutableSetOf(uri)
        val index = WorkspaceSymbolIndex(db) { hidden }
        index.updateDocument(uri, document(TypeConstants.STRING))
        index.updateDocument(second, document(TypeConstants.INT, second))
        val captured = index.captureMembers(hidden)
        assertEquals(index.findField("C", "value"), captured.findField("C", "value"))
        assertEquals(index.findMethods("C", "read", 0), captured.findMethods("C", "read", 0))
        assertEquals(index.getAllMembers("C", false), captured.getAllMembers("C", false))

        hidden.clear()
        index.removeDocument(second)
        assertEquals(TypeConstants.INT, captured.findField("C", "value")?.type)
        assertEquals(TypeConstants.STRING, index.findField("C", "value")?.type)
    }

    @Test
    fun `captured member view reports database retirement without discarding old answers`() {
        val db = GroovySemanticDB()
        val index = WorkspaceSymbolIndex(db)
        index.updateDocument(uri, document(TypeConstants.STRING))
        val captured = index.captureMemberSnapshot(emptySet())
        assertTrue(captured.isDatabaseCurrent())
        val version = captured.lookup.version
        val moved = document(TypeConstants.STRING).copy(
            symbols = document(TypeConstants.STRING).symbols.map { it.copy(range = Range(9, 0, 9, 1)) },
        )
        index.updateDocument(uri, moved)
        assertEquals(version, db.version)
        assertEquals(false, captured.isDatabaseCurrent())
        assertEquals(TypeConstants.STRING, captured.lookup.findField("C", "value")?.type)
        assertTrue(index.captureMemberSnapshot(emptySet()).isDatabaseCurrent())
    }

    @Test
    fun `retained member view does not own its database`() {
        val queue = ReferenceQueue<GroovySemanticDB>()
        fun captureWithoutOwner(): Pair<CapturedWorkspaceMembers, WeakReference<GroovySemanticDB>> {
            val db = GroovySemanticDB()
            val index = WorkspaceSymbolIndex(db)
            index.updateDocument(uri, document(TypeConstants.STRING))
            return index.captureMemberSnapshot(emptySet()) to WeakReference(db, queue)
        }
        val (captured, reference) = captureWithoutOwner()
        repeat(50) {
            if (reference.get() == null) return@repeat
            System.gc()
            queue.remove(100)
        }
        assertEquals(null, reference.get())
        assertEquals(false, captured.isDatabaseCurrent())
        assertEquals(TypeConstants.STRING, captured.lookup.findField("C", "value")?.type)
    }

    @Test
    fun `capture freezes nested type arguments and does not expose mutable lists`() {
        val arguments = mutableListOf<SemanticType>(TypeConstants.STRING)
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        index.updateDocument(uri, document(SemanticType.Known("List", arguments)))
        // Published data must no longer alias the caller before a session captures it.
        arguments[0] = TypeConstants.INT
        val captured = index.captureMembers(emptySet())
        val type = captured.findField("C", "value")?.type as SemanticType.Known
        assertEquals(listOf(TypeConstants.STRING), type.typeArgs)
        assertThrows<UnsupportedOperationException> { (type.typeArgs as MutableList<SemanticType>).clear() }
    }

    @Test
    fun `captures remain stable while caller mutates its old type arguments`() {
        val arguments = mutableListOf<SemanticType>(TypeConstants.STRING)
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        index.updateDocument(uri, document(SemanticType.Known("List", arguments)))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val writer = executor.submit {
                started.countDown()
                check(release.await(30, TimeUnit.SECONDS))
                repeat(100) { arguments[0] = if (it % 2 == 0) TypeConstants.INT else TypeConstants.STRING }
            }
            assertTrue(started.await(30, TimeUnit.SECONDS))
            release.countDown()
            repeat(100) {
                val type = index.captureMembers(emptySet()).findField("C", "value")?.type as SemanticType.Known
                assertEquals(listOf(TypeConstants.STRING), type.typeArgs)
            }
            writer.get(30, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    private fun capture(index: WorkspaceSymbolIndex): MemberLookup = index.captureMembers(emptySet())

    private fun document(type: SemanticType, documentUri: URI = uri) = SemanticDocument(
        documentUri,
        listOf(
            SymbolInfo("C#", SymbolKind.CLASS, Range(0, 0, 0, 1), "C", null),
            SymbolInfo("C#value.", SymbolKind.FIELD, Range(1, 0, 1, 1), "value", "C#", type),
            SymbolInfo("C#read().", SymbolKind.METHOD, Range(2, 0, 2, 1), "read", "C#", type),
        ),
        emptyList(),
    )
}
