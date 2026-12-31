// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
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
    fun `named constructor arguments are renamed with the property they set`() {
        assertRenamed(
            """
            class Person {
                String <name>
                String describe() { <name> }
            }
            class Employee extends Person { int id }
            class Other { String name }
            def fred = new Person(<name>: 'Fred')
            def ann = new Employee(id: 1, <name>: 'Ann')
            def map = new Person([<name>: 'Bo'])
            def other = new Other(name: fred.<name>)
            println fred.<name> + ann.<name>
            """,
        )
        assertRenamed("class C { int <count>; C() { } }\ndef c = new C(<count>: 1)")
        assertRenamed("class C { int <count> }\ndef c = new C(<count>: 1)\ndef o = new missing.Other(count: c.<count>)")
    }

    @Test
    fun `a named argument that a declared constructor receives as a map refuses the rename`() {
        assertRefusedAt(2, "class C { int <count>; C(Map m) { } }", "def c = new C(count: 1)")
        assertRefusedAt(2, "class C { int <count>; C() { }; C(Map m) { } }", "def c = new C(count: 1)")
        assertRefusedAt(2, "class C { int <count>; C(m) { } }", "def c = new C(count: 1)")
        assertRefused("@groovy.transform.TupleConstructor class C { def <count> }\ndef c = new C(count: 1)")
    }

    @Test
    fun `a named argument refuses the rename when any constructor may receive the map`() {
        listOf(
            "Map m, int x = 0",
            "int x = 0, Map m",
            "LinkedHashMap m, boolean b = true",
            "Object m, int x = 0",
            "Map m, Object... a",
            "Object... a",
            "Map... a",
            "Serializable m",
            "Cloneable m",
        ).forEach { assertRefused("class C { int <count>; C() { }; C($it) { } }\ndef c = new C(count: 1)") }
        assertRenamed("class C { int <count>; C() { }; C(String s, int n = 0) { } }\ndef c = new C(<count>: 1)")
    }

    @Test
    fun `a named argument of an anonymous class refuses the rename`() {
        assertRefused("class C { int <count>; C(Map m) { } }\ndef c = new C(count: 1) { int twice() { 2 } }")
        assertRefused("class C { int <count> }\ndef c = new C(count: 1) { }")
        assertRefused("class B { B(Map m) { } }\ndef c = new B(count: 1) { int <count> = 3 }")
    }

    @Test
    fun `a named argument is renamed only for a generated constructor that sets properties`() {
        val base = "class B { B() { }; B(Map m) { } }"
        assertRefused("$base\n@groovy.transform.InheritConstructors class C extends B { int <count> }\nnew C(count: 1)")
        assertRefused("@groovy.transform.Canonical class C { Map <count> }\nnew C(count: [a: 1])")
        assertRefused("@groovy.transform.TupleConstructor class C { Serializable <count> }\nnew C(count: 1)")
        assertRefused(
            "@groovy.transform.MapConstructor(post = { args.count }) class C { int <count> }\nnew C(count: 1)",
        )
        listOf("Immutable", "Canonical", "TupleConstructor", "MapConstructor").forEach {
            assertRenamed("@groovy.transform.$it class C { int <count> }\nnew C(<count>: 1)")
        }
    }

    @Test
    fun `a named argument that a setter receives is not edited`() {
        assertRefused("class C { int <count>; void setCount(int n) { } }\ndef c = new C(count: 1)")
        assertRenamed(
            "class C { private int <count>; void setCount(int n) { <count> = n } }\ndef c = new C(count: 1)",
        )
    }

    @Test
    fun `a map that becomes the class refuses the rename`() {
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

    @Test
    fun `an access that an accessor answers is not a use of the private field behind it`() {
        assertRenamed(
            """
            class P {
                private String <name>
                P(String name) { this.<name> = name }
                String getName() { <name>.toUpperCase() }
                boolean same(P other) { this.@<name> == other.@<name> && other.name == name() }
                String name() { <name> }
            }
            def p = new P('a')
            println p.name
            """,
        )
        assertRenamed("class P { private static int <max>; static int getMax() { <max> } }\ndef f(P p) { p.max }")
        assertRefused("class P { private static int <max>; static int getMax() { <max> } }\ndef m = P.max")
        assertRenamed("class P { private int <max>; int getMax() { <max> }; def f() { [1].each { this.max } } }")
        assertRefused("class P { private int <max>; int getMax() { <max> }; def f() { [1].each { max } } }")
    }

    @Test
    fun `a property with an accessor of its own refuses a use that may call it`() {
        assertRefusedAt(2, "class C { int <count>; int getCount() { count * 10 } }", "def f(C c) { c.count }")
        assertRefusedAt(2, "class C { int <count>; void setCount(int n) { } }", "def f(C c) { c.count = 2 }")
        assertRefusedAt(2, "class C { boolean <ok>; boolean isOk() { true } }", "def f(C c) { c.ok }")
        assertRefusedAt(
            3,
            "class C { int <count> }",
            "class D extends C { int getCount() { 1 } }",
            "def f(C c) { c.count }",
        )
        assertRefusedAt(
            2,
            "class C { int <count>; int getCount() { count } }",
            "class D extends C { def f() { count } }",
        )
    }

    @Test
    fun `a map that becomes a property of its class refuses the rename`() {
        listOf(
            "class H { C c = [count: 5] }",
            "class H { private C c = [count: 5] }",
            "class H { C c }\ndef h = new H(c: [count: 5])",
            "class H { C c }\nH h = [c: [count: 5]]",
            "def f(h) { h.c = [count: 5] }",
            "def f(C c = [count: 5]) { c }",
            "C make(boolean b) { b ? [count: 5] : null }",
        ).forEach { assertRefused("class C { int <count> }\n$it") }
    }

    @Test
    fun `a map refuses the rename when the document turns some map into the class`() {
        listOf(
            "C create(Map a) { new C(a) }\ncreate(count: 5)",
            "def args = [count: 5]\ndef c = new C(args)",
            "def args = [count: 5]\nC c = args",
            "C make() { def r = [count: 5]; r }",
            "def cs = [[count: 5]].collect { new C(it) }",
            "def cs = [[count: 5]].collect { it as C }",
            "C[] cs = [[count: 5]]",
            "def cs = [[count: 5]] as C[]",
            "def (C a, int b) = [[count: 5], 2]",
            "for (C c in [[count: 5]]) { }",
            "def cs = [[count: 5]].collect(C::new)",
            "def m = [count: 5]\ndef c = m.asType(C)",
        ).forEach { assertRefused("class C { int <count> }\n$it") }
        assertRefused("class C { int <count>; Map toMap() { [count: count] }; static C from(Map m) { new C(m) } }")
        assertRefused("enum E { A(count: 5); int <count> }")
    }

    @Test
    fun `a closure with a delegate looks names up there first`() {
        assertRenamed("class C { int <count> }\ndef f(C c) { c.with { <count> } }")
        assertRenamed("class C { int <count> }\nclass H { int count; def f(C c) { c.with { <count> } } }")
        assertRefused("class C { int <count>; def f(O o) { o.with { count } } }\nclass O { int count }")
        assertRefused("class C { int <count>; def f(Map m) { m.with { count } } }")
        assertRefused("class C { int <count>; def f(m) { m.with { count } } }")
        assertRefused("class C { int <count>; def f(m) { def c = { count }; c.resolveStrategy = 1; c.delegate = m } }")
        assertRefused(
            """
            class C { int <count>; def f() { run { count } } }
            def run(@DelegatesTo(value = Map, strategy = Closure.DELEGATE_FIRST) Closure c) { c() }
            """,
        )
        assertRenamed(
            """
            class C { int <count>; def f(O o) { [1].each { <count> }; o.with { int count = 1; count } } }
            class O { }
            """,
        )
    }

    @Test
    fun `a record component refuses the rename where its method or constructor may be meant`() {
        assertRefused("record P(int <count>) { }\ndef f(P p) { p.count() }")
        assertRefused("record P(int <count>) { int twice() { this.count() * 2 } }")
        assertRefused("record P(int <count>) { P { assert count > 0 } }")
    }

    @Test
    fun `a property named by a string refuses the rename`() {
        assertRefused("class C { int <count> }\ndef f(C c) { c['count'] }")
        assertRefused("class C { int <count> }\ndef f(C c) { c.getProperty('count') }")
        assertRenamed("class C { int <count> }\ndef f(Map m) { m['count'] }")
        listOf(
            "EqualsAndHashCode(includes = 'count')",
            "ToString(excludes = ['count'])",
            "ToString(excludes = 'a,count')",
        )
            .forEach { assertRefused("@groovy.transform.$it\nclass C { int <count>; int a }") }
    }

    @Test
    fun `a method generated for the property refuses the rename`() {
        assertRefused(
            """
            import groovy.transform.builder.*
            class C { int <count> }
            @Builder(builderStrategy = ExternalStrategy, forClass = C) class CB { }
            def c = new CB().count(5).build()
            """,
        )
    }

    @Test
    fun `a call that no declared overload takes may run the closure in the property`() {
        assertRefused("class C { Closure <action>; def action(int n) { n } }\ndef f(C c) { c.action() }")
        assertRenamed("class C { Closure <action>; def action(int n) { n } }\ndef f(C c) { c.action(1) }")
    }

    @Test
    fun `a private field of a subclass does not hide the property from other classes`(): Unit =
        assertRefused("class C { int <count> }\nclass D extends C { private int count }\ndef f(D d) { d.count }")

    @Test
    fun `an untyped field set through its setter or a delegate is not known to keep its first type`() {
        val holder = "class C { int <count> }\nclass H { def m = [:]; int f() { m.count } }"
        assertRefused("$holder\nnew H().setM(new C())")
        assertRefused("$holder\nnew H().with { m = new C() }")
    }

    @Test
    fun `an update needs both accessors to leave the private field alone`() {
        val setter = "void setCount(int n) { <count> = n }"
        val getter = "int getCount() { <count> }"
        listOf("p.count += 1", "p.count++", "--p.count").forEach { update ->
            assertRefused("class P { private int <count>; $setter }\ndef f(P p) { $update }")
            assertRenamed("class P { private int <count>; $setter; $getter }\ndef f(P p) { $update }")
        }
        assertRenamed("class P { private int <count>; $setter }\ndef f(P p) { p.count = 1 }")
    }

    @Test
    fun `a receiver has the type its accessor gives, not the one of the field behind it`() {
        val held = "class C { int <count> }\nclass Other { int count }\n"
        assertRefused("${held}class H { private C c; Other getC() { null } }\ndef f(H h) { h.c.count }")
        assertRefused("${held}class H { private Other c; C getC() { null } }\ndef f(H h) { h.c.count }")
        assertRenamed("${held}class H { private C c; C getC() { c } }\ndef f(H h) { h.c.<count> }")
        val settings = "protected C c; Other getC() { null }"
        assertRefused("${held}class B { $settings }\nclass D extends B { def f() { c.count } }")
        assertRefused("${held}class B { $settings }\nclass D extends B { def f() { this.c.count } }")
        assertRefused("${held}class B { $settings; class I { def f() { c.count } } }")
        assertRefused("${held}class H { private static C c; static Other getC() { null } }\ndef n = H.c.count")
        assertRenamed("${held}class H { $settings; def f() { c.<count> + this.c.<count> } }")
        assertRefused("${held}class H { private Map c; void setC(C c) { } }\ndef f(H h) { h.c = [count: 1] }")
    }

    @Test
    fun `a method call has the type of the overload that takes its arguments`() {
        val made = "class C { int <count> }\nclass O { int count }\n"
        assertRenamed("${made}class M { C make(int n) { null }; O make() { null } }\ndef f(M m) { m.make(1).<count> }")
        assertRefused(
            "${made}class M { Closure make = { new C() }; O make(int n) { null } }\ndef f(M m) { m.make().count }",
        )
        assertRefused(
            "${made}class M { C make(int n) { null }; O make(a, b) { null } }\ndef f(M m, l) { m.make(*l).count }",
        )
    }

    @Test
    fun `a method that returns a wrapped Boolean is not a getter`(): Unit = assertRenamed(
        "class P { private Boolean <ok>; Boolean isOk() { !<ok> } }\ndef f(P p) { p.<ok> }",
    )

    @Test
    fun `a map returned early becomes the class the method returns`() {
        listOf(
            "C parse(String s) { def m = [count: 1]; if (s) { return m }; null }",
            "C parse(List l) { def x = [[count: 1]]; for (m in x) { return m }; null }",
            "C parse() { def m = [count: 1]; try { return m } finally { println 1 } }",
        ).forEach { assertRefused("class C { int <count> }\n$it") }
    }

    @Test
    fun `a bare call in a closure may name the property to whoever runs it`() {
        assertRefused("class Book { String <title>; static constraints = { title blank: false } }")
        assertRefused("class Book { String <title>; static mapping = { title(column: 'x') } }")
        assertRefused("class C { Closure <action> }\nclass H { Closure action; def f(C c) { c.with { action() } } }")
        assertRenamed("class C { String <title>; def f() { [1].each { title(it) } }; def title(int n) { n } }")
    }

    @Test
    fun `a closure given to a method that sets its delegate looks names up there first`() {
        assertRefused("class C { int <count>; def f(O o) { def z = { count }; o.with(z) } }\nclass O { int count }")
        assertRefused(
            "class C { int <count>; def z = { count }; def f(O o) { o.with(this.z) } }\nclass O { int count }",
        )
        val strategy = "@DelegatesTo(value = Map, strategy = Closure.DELEGATE_FIRST) Closure c"
        assertRefused("class C { int <count>; static run($strategy) { c() }; def f() { run { count } } }")
        assertRefused("class C { int <count>; def f() { new R({ count }) } }\nclass R { R($strategy) { c() } }")
    }

    @Test
    fun `a property set through a computed name or a helper refuses the rename`() {
        assertRefused("class C { int <count> }\ndef f(C c) { [count: 1].each { k, v -> c[k] = v } }")
        assertRefused("class C { int <count> }\ndef f(C c) { [count: 1].each { k, v -> c.\"${'$'}k\" = v } }")
        assertRefused("class C { int <count> }\ndef f(C c) { [count: 1].each { k, v -> c.setProperty(k, v) } }")
        assertRefused("class C { int <count> }\nList<C> cs = [[count: 5]]\nC c = cs[0]")
        assertRefused("class C { int <count> }\ndef c = C.metaClass.invokeConstructor([count: 5])")
        assertRefused("class C { int <count> }\ndef f(C c) { c.hasProperty('count') }")
        assertRenamed("class P { private String <name>; String isName() { <name> } }\ndef f(P p) { p.<name> }")
    }

    @Test
    fun `values whose type the source states do not turn a map into the class`() {
        assertRenamed(
            """
            class P {
                String <name>
                Map toMap() { [name: <name>] }
                static String first(List<P> ps) { P p = ps[0]; p.<name> }
                static void all(List<P> ps) { for (P p : ps) { println p.<name> } }
            }
            """,
        )
        assertRenamed("class P { int <id>; boolean equals(Object o) { def that = (P) o; that.<id> == <id> } }")
    }

    @Test
    fun `a method the document declares is not the one Groovy adds`() {
        val with = "class C { int <count>; def with(Closure body) { body() } }"
        assertRefused("$with\nclass H { int count; def f(C c) { c.with { count } } }")
        assertRefused(
            """
            class C { int <count> }
            class M { Closure make = { String s -> 1 }; C make(Integer n) { null } }
            def f(M m) { m.make('x').count }
            """,
        )
        assertRefused("class C { Closure <action>; def action(int n) { n } }\ndef f(C c) { c.action('x') }")
    }

    @Test
    fun `an untyped field set through a computed name is not known to keep its first type`() {
        val holder = "class C { int <count> }\nclass H { def m = new C(); def f() { m.count }"
        assertRefused("$holder; void set(String key) { this[key] = 1 } }")
        assertRefused("$holder; void set(String key) { this.\"${'$'}key\" = 1 } }")
        assertRefused("$holder; void set(String key) { setProperty(key, 1) } }")
    }

    @Test
    fun `an accessor or a setter decides what a property holds`() {
        assertRefused("class C { int <count> }\nclass H { private Map c; void setC(C v) { } }\nnew H(c: [count: 9])")
        assertRefused(
            """
            class Raw { String <name> }
            class H { protected Raw conf }
            class Q extends H { Map getConf() { [:] } }
            def f(H h) { h.conf.name }
            """,
        )
    }

    @Test
    fun `an iterable class is made from a map like any other`(): Unit = assertRefused(
        """
        class C implements Iterable { int <count>; Iterator iterator() { null } }
        C c = [count: 5]
        """,
    )

    @Test
    fun `a map that never becomes the class keeps its keys`(): Unit = assertRenamed(
        """
        class P {
            String <name>
            Map toMap() { [name: <name>] }
            void set(String k, String v) { System.setProperty(k, v) }
            P log(List l) { l << [name: 'x']; null }
        }
        """,
    )

    @Test
    fun `a named argument passed with others refuses the rename`() {
        assertRefused("class C { int <count>; C() { }; C(Map m, int x) { } }\ndef c = new C(count: 1, 5)")
        assertRefused("class C { int <count>; C() { }; C(Map m, int x) { } }\ndef c = new C([count: 1], 5)")
        assertRefused("class C { int <count>; C() { }; C(Map m, Closure c) { } }\ndef c = new C(count: 1, { 2 })")
    }

    @Test
    fun `an array before parameters with defaults may take the map`() {
        assertRefused("class C { int <count>; C() { }; C(Object[] a, int x = 0) { } }\ndef c = new C(count: 1)")
        assertRefused("@groovy.transform.TupleConstructor class C { Object[] s; int <count> }\nnew C(count: 1)")
    }

    @Test
    fun `a generated constructor of an inner class may take the map`() {
        val inner = "@groovy.transform.Canonical class C { Map <count> }"
        assertRefused("class O { $inner; def f() { new C(count: [a: 1]) } }")
        val inherits = "@groovy.transform.InheritConstructors class C extends B { int <count> }"
        assertRefused("class B { B() { }; B(Map m) { } }\nclass O { $inherits; def f() { new C(count: 1) } }")
        assertRenamed("class O { class C { int <count> }; def f() { new C(<count>: 1) } }")
        assertRenamed("class O { class C { int <count>; C() { } }; def f() { new C(<count>: 1) } }")
        assertRefused("class O { class C { int <count> }; def f() { def m = [count: 1]; new C(m) } }")
    }

    @Test
    fun `a named argument of a record is renamed with its component`() {
        assertRenamed("record P(int <count>) { }\ndef p = new P(<count>: 1)")
        assertRenamed("record P(String s, int <count>) { }\ndef p = new P(s: 'a', <count>: 1)")
    }

    @Test
    fun `an accessor that only a subclass declares makes the property's type unknown`() {
        val held = "class C { int <count> }\nclass H { C c }\nclass Q extends H { void setC(String s) { } }"
        assertRefused("$held\nnew H(c: [count: 5])")
        assertRefused("$held\ndef f(H h) { h.c = [count: 5] }")
    }

    @Test
    fun `a spread call may run the closure in the property`(): Unit =
        assertRefused("class C { Closure <action>; def action(x) { x } }\ndef f(C c, List l) { c.action(*l) }")

    @Test
    fun `writing a map entry or calling a method named like a field leaves types known`() {
        assertRenamed(
            """
            class Lib {
                String <name>
                def config = [name: 'q']
                Map env = [:]
                def f(String k, String v) { env[k] = v; config.name + <name> }
            }
            """,
        )
        assertRenamed(
            "class Conf { String <name> }\nclass H { Conf conf; Conf conf() { conf } }\ndef f(H h) { h.conf().<name> }",
        )
    }

    private fun assertRefused(marked: String) {
        refusal(marked.trimIndent())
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
        result.fold(
            onSuccess = { assertEquals(fixture.source.replace(fixture.name, "renamed"), it) },
            onFailure = { assertInstanceOf(ResponseErrorException::class.java, it) },
        ).let {}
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
