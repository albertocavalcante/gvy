// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * A field or property rename edits every use of the member the document spells, or refuses the whole rename (#3121).
 * In the fixtures `<x>` marks a name the rename must edit, and the first mark is where the rename starts.
 */
class MemberRenameUsesTest {
    @TempDir
    lateinit var workspace: Path

    private val rename by lazy { SingleFileRename(workspace) }

    @Test
    fun `qualified uses are renamed with the bare ones`(): Unit = assertRenamed(
        """
        class C {
            int <count> = 1
            int next() { this.<count> + <count> }
            void copy(C other) { this.<count> = other.<count>; this.@<count> = 2 }
        }
        class D {
            C held
            int read(C c) { c.<count> + c?.<count> + held.<count> + this.held.<count> }
            int made() { new C().<count> + ((C) null).<count> }
            String text(C c) { "${'$'}c.<count> ${'$'}{c.<count>}" }
        }
        """,
    )

    @Test
    fun `a rename started at a qualified use edits the same names`(): Unit = assertRenamed(
        """
        class C {
            int next() { this.<count> + <count> }
            int <count> = 1
        }
        """,
    )

    @Test
    fun `static and enum constants are renamed through their class`() {
        assertRenamed(
            """
            class Limits {
                static final int <MIN> = 1
                static int twice() { <MIN> + this.<MIN> }
            }
            int low = Limits.<MIN>
            """,
        )
        assertRenamed(
            """
            enum E { <A>, B }
            def first = E.<A>
            """,
        )
    }

    @Test
    fun `a variable initialised by a constructor call and never reassigned has that class`(): Unit = assertRenamed(
        """
        class Greeter {
            String <name>
            String greet() { "Hello ${'$'}<name>" }
        }
        def ada = new Greeter()
        println ada.greet()
        println ada.<name>
        """,
    )

    @Test
    fun `a subclass shares the member it inherits`(): Unit = assertRenamed(
        """
        class Base { String <name> }
        class Sub extends Base {
            String shout() { <name> + this.<name> + super.<name> }
        }
        String read(Sub sub) { sub.<name> }
        """,
    )

    @Test
    fun `other things spelled like the member are left alone`(): Unit = assertRenamed(
        """
        package org.name.demo

        import java.beans.ConstructorProperties

        @interface Column { String name() }
        class Other {
            @Column(name = 'other') String name
            String name(int name) { name.toString() }
        }
        class Greeter {
            @Column(name = 'x') String <name>
            Greeter(String name) { this.<name> = name }
            Map toMap() { [name: <name>] }
            String read(Other o, Map m) { o.name + m.name + o.name(1) + send(name: 1) }
            String send(Map args) { def name = args.name; name }
            static String type() { Greeter.name + this.name + Greeter.class.name + new Greeter('a').getClass().name }
        }
        """,
    )

    @Test
    fun `a private field of the same name in a related class is another field`(): Unit = assertRenamed(
        """
        class Base { private static final String <LOG> = 'b'; String a() { <LOG> } }
        class Sub extends Base { private static final String LOG = 's'; String b() { LOG } }
        """,
    )

    @Test
    fun `a receiver whose type is not proven refuses the rename`() {
        assertRefusedAt(3, "class C { int <count> }", "int f(c) {", "c.count", "}")
        assertRefusedAt(3, "class C { int <count> }", "def f(Object c) {", "c.count", "}")
        assertRefusedAt(4, "class C { int <count> }", "def c = new C()", "c = [count: 1]", "println c.count")
        assertRefusedAt(2, "class C { int <count> }", "def f(List<C> cs) { cs.count }")
        assertRefusedAt(2, "class C { int <count> }", "def f(List<C> cs) { cs*.count }")
        assertRefusedAt(2, "class C { int <count> }", "def f(C c) { c.with { count } }")
        assertRefusedAt(2, "class C { int <count> }", "class W { @Delegate C c }; def f(W w) { w.count }")
    }

    @Test
    fun `an untyped field that is assigned by name is not known to keep its first type`() {
        assertRenamed("class C { int <count> }\nclass H { def m = [:]; int f() { m.count } }")
        assertRefusedAt(2, "class C { int <count> }", "class H { def m = [:]; int f() { m.count } }", "new H(m: 1)")
        assertRefusedAt(2, "class C { int <count> }", "class H { def m = [:]; int f() { m.count } }", "new H().m = 1")
        assertRefusedAt(2, "class C { int <count> }", "class H { def m = [:]; int f() { m = 1; m.count } }")
    }

    @Test
    fun `places whose syntax the rename does not read refuse it`() {
        assertRefusedAt(2, "class C { int <count> }", "count: for (i in 1..2) { continue count }")
        assertRefusedAt(2, "class C { int <count>; def f() {", "def g = this.&count } }")
        // The compiler replaces the constant by its value, so nothing says what the annotation names.
        assertRefusedAt(2, "class C { static final String <ID> = 'x'", "@SuppressWarnings(ID) int x }")
        assertRefusedAt(3, "class C { int <count>", "class I { int f() {", "this.count } } }")
    }

    @Test
    fun `a constant of an outer class is renamed in an annotation that keeps it`(): Unit = assertRenamed(
        "class C { static int <MAX> = 1; static class D { @SuppressWarnings(<MAX>) int x } }",
    )

    @Test
    fun `a trait field and a script field are renamed whole or refused`() {
        assertRenamedOrRefused("trait T { int <count>; int f() { count + this.count } }")
        assertRenamedOrRefused(
            "import groovy.transform.Field\n@Field int <count> = 1\nint f() { count }\nprintln count",
        )
    }

    @Test
    fun `a use written as a quoted name refuses the rename`() {
        assertRefusedAt(2, "class C { int <count> }", "def f(C c) { c.'count' }")
        assertRefusedAt(2, "class C { int <count> }", "def f(c) { c.'count' }")
    }

    @Test
    fun `a map that becomes the class refuses the rename`() {
        assertRefusedAt(2, "class C { int <count> }", "def c = new C(count: 1)")
        assertRefusedAt(2, "class C { int <count> }", "def c = new C('count': 1)")
        assertRefusedAt(2, "class C { int <count> }", "def c = [count: 1] as C")
        assertRefusedAt(2, "class C { int <count> }", "C c = [count: 1]")
        assertRefusedAt(2, "class C { int <count> }", "C make() { [count: 1] }")
        assertRefusedAt(2, "class C { int <count> }", "def c = C.newInstance(count: 1)")
    }

    @Test
    fun `a property that a related class declares again refuses the rename`() {
        val message = refusal("class A { String <name> }\nclass B extends A { String name }")
        assertEquals("Cannot rename 'name': 'B' declares it as well, and may override it", message)
    }

    @Test
    fun `a call that may reach a closure property refuses the rename`() {
        assertRefusedAt(2, "class C { Closure <action> }", "def f(C c) { c.action() }")
        assertRenamed("class C { String <name> }\nenum E { A }\ndef f(E e, x) { e.name() + x.name() }")
    }

    private fun assertRenamed(marked: String) {
        val fixture = Marked(marked.trimIndent())
        val renamed = runBlocking { rename.apply(fixture.source, fixture.start, "renamed") }.getOrThrow()
        assertEquals(fixture.expected, renamed)
        val prepared = runBlocking { rename.prepare(fixture.source, fixture.start) }.getOrThrow()
        assertEquals(fixture.name, prepared?.placeholder)
    }

    /** For uses whose resolution depends on the compiler: a partial edit is the one wrong answer. */
    private fun assertRenamedOrRefused(marked: String) {
        val fixture = Marked(marked)
        val result = runBlocking { rename.apply(fixture.source, fixture.start, "renamed") }
        result.onSuccess { assertEquals(fixture.source.replace(fixture.name, "renamed"), it) }
    }

    private fun assertRefusedAt(line: Int, vararg lines: String) {
        val marked = lines.joinToString("\n")
        val reason = "Cannot rename '${Marked(marked).name}': a use at line $line could not be classified"
        assertEquals(reason, refusal(marked), marked)
    }

    /** The reason a rename is refused, which must be the same when the editor asks before taking a new name. */
    private fun refusal(marked: String): String {
        val fixture = Marked(marked)
        val failure = runBlocking { rename.apply(fixture.source, fixture.start, "renamed") }.exceptionOrNull()
        val refused = assertInstanceOf(RenameRefusedException::class.java, failure, "$marked: $failure")
        assertEquals(ResponseErrorCode.RequestFailed.value, refused.responseError.code)
        val prepared = runBlocking { rename.prepare(fixture.source, fixture.start) }.exceptionOrNull()
        assertEquals(refused.message, assertInstanceOf(RenameRefusedException::class.java, prepared).message)
        return refused.responseError.message
    }

    private class Marked(marked: String) {
        val name = checkNotNull(MARK.find(marked)).groupValues[1]
        val source = marked.replace("<$name>", name)
        val expected = marked.replace("<$name>", "renamed")
        val start: Position = marked.substringBefore("<$name>")
            .let { before -> Position(before.count { it == '\n' }, before.length - (before.lastIndexOf('\n') + 1)) }
    }

    private companion object {
        val MARK = Regex("<([a-zA-Z]+)>")
    }
}
