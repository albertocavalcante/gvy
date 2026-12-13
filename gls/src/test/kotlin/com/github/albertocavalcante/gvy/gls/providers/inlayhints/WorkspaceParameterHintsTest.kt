// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.inlayhints

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.InlayHintsConfiguration
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import com.github.albertocavalcante.gvy.semantics.QualifiedClassName
import com.github.albertocavalcante.gvy.semantics.db.SourceMethods
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.InlayHintParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/** Parameter hints resolved from workspace classes, for closed files and unsaved buffers (#1312). */
class WorkspaceParameterHintsTest {
    @TempDir
    lateinit var tempDir: Path

    private val compilation = GroovyCompilationService()

    @AfterEach
    fun close(): Unit = compilation.clearCaches()

    @Test
    fun `implicit and explicit calls inherit labels in the current buffer`(): Unit = runBlocking {
        val types = "class Parent { void send(String recipient) {} }; class Child extends Parent {}\n"
        assertEquals(listOf("recipient:"), hintsFor("new Child().send('abc')", imports = types))
        assertEquals(listOf("recipient:"), hintsFor("send('abc')", imports = types, parent = "Child"))
    }

    @Test
    fun `workspace inheritance prefers the override and preserves other overloads`(): Unit = runBlocking {
        index(
            "Types.groovy",
            """
                package box
                class Parent {
                    void send(String obsolete) {}
                    void send(int count) {}
                    private void secret(String hidden) {}
                    static void create(String factory) {}
                }
                class Child extends Parent { void send(String recipient) {} }
            """.trimIndent(),
        )
        assertEquals(listOf("recipient:"), hintsFor("new box.Child().send('abc')"))
        assertEquals(listOf("count:"), hintsFor("new box.Child().send(42)"))
        assertEquals(listOf("factory:"), hintsFor("box.Child.create('text')"))
        assertEquals(emptyList(), hintsFor("new box.Child().secret('abc')"))
        assertEquals(emptyList(), hintsFor("box.Child.send(42)"))
    }

    @Test
    fun `held child and workspace parent overloads compete before selection`(): Unit = runBlocking {
        index("Parent.groovy", "package box; class Parent { void send(String recipient) {} }")
        val types = "class Child extends box.Parent { void send(Object fallback) {} }\n"
        assertEquals(listOf("recipient:"), hintsFor("new Child().send('abc')", imports = types))
    }

    @Test
    fun `one nested class visited twice is still a unique parent`(): Unit = runBlocking {
        val uri = tempDir.resolve("Outer.groovy").toUri()
        compilation.compile(uri, "class Outer { static class Parent { void send(String recipient) {} } }")
        val parent = checkNotNull(compilation.getAstModel(uri)).getAllClassNodes().first { it.name.endsWith("Parent") }
        val methods = SourceMethods(listOf(parent, parent), emptyList())
        val result = methods.find(QualifiedClassName(parent.name), true, "send")
        assertEquals(listOf("recipient"), result.single().parameterNames)
    }

    @Test
    fun `generic parent arguments match override spellings in a partial parse`(): Unit = runBlocking {
        compilation.compile(tempDir.resolve("Base.groovy").toUri(), "package a; class Base<T> { void send(T old) {} }")
        index("Child.groovy", "package b; class Child extends a.Base<String> { void send(String renamed) {} }")
        assertEquals(listOf("renamed:"), hintsFor("new b.Child().send('abc')"))
    }

    @Test
    fun `specific overload beats inherited Object but unrelated interfaces stay ambiguous`(): Unit = runBlocking {
        index("Parent.groovy", "package box; class Parent { void send(Object fallback) {} }")
        val child = "class Child extends box.Parent { void send(java.lang.CharSequence text) {} }"
        assertEquals(listOf("text:"), hintsFor("new Child().send('abc')", imports = child + "\n"))
        val other = "class Other extends Child { void send(java.io.Serializable value) {} }"
        assertEquals(emptyList(), hintsFor("new Other().send('abc')", imports = "$child\n$other\n"))
    }

    @Test
    fun `a partial workspace parse preserves an override with mixed type spellings`(): Unit = runBlocking {
        index("Parent.groovy", "package a; class Parent { void send(java.lang.String obsolete) {} }")
        index(
            "Child.groovy",
            "package b; import a.Parent as Base; class Child extends Base { void send(String current) {} }",
        )
        assertEquals(listOf("current:"), hintsFor("new b.Child().send('abc')"))
    }

    @Test
    fun `an imported parameter alias ranks like the type it overrides`(): Unit = runBlocking {
        index("Parent.groovy", "package a; class Parent { void send(java.lang.String obsolete) {} }")
        index(
            "Child.groovy",
            "package b; import java.lang.String as Text; class Child extends a.Parent { void send(Text current) {} }",
        )
        assertEquals(listOf("current:"), hintsFor("new b.Child().send('abc')"))
    }

    @Test
    fun `a local variable at the root of a property chain is not a static receiver`(): Unit = runBlocking {
        index("Library.groovy", "package box; class Child { static void create(String factory) {} }")
        assertEquals(emptyList(), hintsFor("def box = [:]; box.Child.create('text')"))
        assertEquals(emptyList(), hintsFor("this.box = [:]; box.Child.create('text')"))
        assertEquals(emptyList(), hintsFor("box = [:]; box.Child.create('text')"))
    }

    @Test
    fun `an existing qualified owner without the method cannot borrow a workspace label`(): Unit = runBlocking {
        index("A.groovy", "package a\nclass Util {}")
        index("B.groovy", "package b\nclass Util { void send(String unrelated) {} }")
        assertEquals(emptyList(), hintsFor("new a.Util().send('a')"))
    }

    @Test
    fun `a later assignment only invalidates subsequent straight line calls`(): Unit = runBlocking {
        index("A.groovy", "package a\nclass Util { void send(String recipient) {} }")
        val before = "def u = new a.Util()\n    u.send('a')\n    u = missing"
        assertEquals(listOf("recipient:"), hintsFor(before))
        assertEquals(listOf("recipient:"), hintsFor("def u = new a.Util(); u.send('a'); u = missing"))
        assertEquals(emptyList(), hintsFor("def u = new a.Util(); while (ok) { u.send('a'); u = missing }"))
        assertEquals(listOf("recipient:"), hintsFor("$before\n    u.send('b')"))
    }

    @Test
    fun `an explicit Object variable can also change type`(): Unit = runBlocking {
        index("A.groovy", "package a\nclass Util { void send(String stale) {} }")
        assertEquals(emptyList(), hintsFor("Object u = new a.Util()\n    u = missing\n    u.send('a')"))
    }

    @Test
    fun `a qualified receiver skips same-file methods in another package`(): Unit = runBlocking {
        index("A.groovy", "package a\nclass Util { void send(String recipient) {} }")
        val local = "package b\nclass Util { void send(String unrelated) {} }\n"
        assertEquals(listOf("recipient:"), hintsFor("new a.Util().send('a')", imports = local))
    }

    @Test
    fun `a reassigned dynamic local cannot reuse a unique initializer method`(): Unit = runBlocking {
        index("A.groovy", "package a\nclass Util { void send(String stale) {} }")
        assertEquals(emptyList(), hintsFor("def u = new a.Util()\n    u = missing\n    u.send('a')"))
    }

    @Test
    fun `ambiguous receivers cannot borrow parameter names from the enclosing class`(): Unit = runBlocking {
        val method = "void send(String recipient) {}"
        assertEquals(listOf("recipient:"), hintsFor("send('a')", member = method))
        assertEquals(emptyList(), hintsFor("def task = { send('a') }", member = method))
        assertEquals(emptyList(), hintsFor("missing.send('a')", member = method))
        assertEquals(emptyList(), hintsFor("this*.send('a')", member = method))
    }

    @Test
    fun `workspace overloads, constructors and default-package classes give the same hints`(): Unit = runBlocking {
        index(
            "Greeter.groovy",
            "package w\nclass Greeter {\n  Greeter(String name) {}\n" +
                "  String greet(String who, int times) { '' }\n  String greet(int count) { '' }\n}\n",
        )
        index("Plain.groovy", "class Plain {\n  Plain(int size) {}\n  void put(String key, Object value) {}\n}\n")
        val draft = tempDir.resolve("Draft.groovy").toUri() // unsaved: never written to disk
        compilation.compile(draft, "package u\nclass Draft {\n  Draft(boolean flag) {}\n}\n")

        assertEquals(listOf("name:", "who:", "times:"), hintsFor("new w.Greeter('a').greet('x', 2)"))
        assertEquals(listOf("name:", "count:"), hintsFor("new w.Greeter('a').greet(3)"), "overload by arity")
        assertEquals(listOf("size:", "key:", "value:"), hintsFor("new Plain(1).put('k', 2)"), "default package")
        assertEquals(listOf("flag:"), hintsFor("new u.Draft(true)"), "unsaved buffer")
    }

    private var targets = 0

    private suspend fun hintsFor(
        call: String,
        imports: String = "",
        member: String = "",
        parent: String? = null,
    ): List<String> {
        val name = "T${targets++}"
        val target = tempDir.resolve("$name.groovy")
        val base = parent?.let { " extends $it" }.orEmpty()
        val source = "${imports}class $name$base {\n  $member\n  void run() {\n    $call\n  }\n}\n"
        target.writeText(source)
        compilation.compile(target.toUri(), source)
        return InlayHintsProvider(
            compilation,
            SemanticTypeResolver(compilation.classpathService.getTypeSolver()),
            InlayHintsConfiguration(typeHints = false, parameterHints = true),
        ).provideInlayHints(
            InlayHintParams(TextDocumentIdentifier(target.toUri().toString()), Range(Position(0, 0), Position(20, 0))),
        ).sortedBy { it.position.character }.map { it.label.left } // source order; traversal order varies
    }

    @Test
    fun `the exact owner class wins over a same-named class in another package`(): Unit = runBlocking {
        index("A.groovy", "package a\nclass Util {\n  Util(String first) {}\n  def send(String first) {}\n}\n")
        index("B.groovy", "package b\nclass Util {\n  Util(String other) {}\n  def send(String other) {}\n}\n")

        assertEquals(listOf("first:", "first:"), hintsFor("new a.Util('x').send('y')"))
        assertEquals(listOf("other:", "other:"), hintsFor("new b.Util('x').send('y')"))
        assertEquals(
            listOf("other:", "other:"),
            hintsFor("def u = new Util('x')\n    u.send('y')", imports = "import b.Util\n"),
            "an imported simple name keeps its package",
        )
    }

    @Test
    fun `a bare name prefers the default-package class only in default-package code`(): Unit = runBlocking {
        index("Plain.groovy", "class Util {\n  Util(int size) {}\n  def send(int size) {}\n}\n")
        index("C.groovy", "package c\nclass Util {\n  Util(int count) {}\n  def send(int count) {}\n}\n")

        assertEquals(listOf("size:", "size:"), hintsFor("new Util(1).send(2)"))
        // Packaged code cannot use a default-package class. The compiler qualifies `new Util` with the
        // file's package, and a variable receiver keeps its initializer's package, so both pick c.Util.
        assertEquals(listOf("count:", "count:"), hintsFor("new Util(1).send(2)", imports = "package c\n"))
        assertEquals(
            listOf("count:", "count:"),
            hintsFor("def u = new Util(1)\n    u.send(2)", imports = "package c\n"),
        )
    }

    @Test
    fun `a variable receiver keeps the package of its initializer`(): Unit = runBlocking {
        index("A.groovy", "package a\nclass Util {\n  Util(String first) {}\n  def send(String first) {}\n}\n")
        index("B.groovy", "package b\nclass Util {\n  Util(String other) {}\n  def send(String other) {}\n}\n")

        assertEquals(listOf("first:", "first:"), hintsFor("def u = new a.Util('x')\n    u.send('y')"))
        assertEquals(listOf("other:", "other:"), hintsFor("def u = new b.Util('x')\n    u.send('y')"))
    }

    @Test
    fun `a variable reassigned in the same scope does not pick the initializer owner`(): Unit = runBlocking {
        index("A.groovy", "package a\nclass Util {\n  Util(String first) {}\n  def send(String first) {}\n}\n")
        index("B.groovy", "package b\nclass Util {\n  Util(String other) {}\n  def send(String other) {}\n}\n")

        // Only the two constructor hints: the initializer's class must not decide `send`, which stays ambiguous.
        val sameScope = hintsFor("def u = new a.Util('x')\n    u = new b.Util('y')\n    u.send('z')")
        assertEquals(listOf("first:", "other:"), sameScope.sorted())
    }

    @Test
    fun `a variable reassigned by multiple assignment does not pick the initializer owner`(): Unit = runBlocking {
        index("A.groovy", "package a\nclass Util {\n  Util(String first) {}\n  def send(String first) {}\n}\n")
        index("B.groovy", "package b\nclass Util {\n  Util(String other) {}\n  def send(String other) {}\n}\n")

        val tuple = hintsFor("def u = new a.Util('x')\n    def v\n    (u, v) = [new b.Util('y'), 1]\n    u.send('z')")
        assertEquals(listOf("first:", "other:"), tuple.sorted(), "only constructor hints: send stays ambiguous")
    }

    @Test
    fun `a variable reassigned inside a closure does not pick the initializer owner`(): Unit = runBlocking {
        index("A.groovy", "package a\nclass Util {\n  Util(String first) {}\n  def send(String first) {}\n}\n")
        index("B.groovy", "package b\nclass Util {\n  Util(String other) {}\n  def send(String other) {}\n}\n")

        val inClosure = hintsFor("def u = new a.Util('x')\n    def swap = { u = new b.Util('y') }\n    u.send('z')")
        assertEquals(listOf("first:", "other:"), inClosure.sorted(), "a closure that reassigns the local also counts")
    }

    @Test
    fun `without an exact owner the same-named classes are still considered`(): Unit = runBlocking {
        index("A.groovy", "package a\nclass Util {\n  Util(String first) {}\n}\n")

        // `c.Util` does not exist: the simple-name candidates stay, as before.
        assertEquals(listOf("first:"), hintsFor("new c.Util('x')"))
    }

    @Test
    fun `workspace symbols are scanned once per request, not once per call`(): Unit = runBlocking {
        index("C0.groovy", "package p0\nclass C0 {\n  def m0(int a, String b) { a }\n  def m1(int c) { c }\n}\n")
        val calls = (0 until 5).joinToString("\n") { "    new p0.C0().m0(1, 'x')\n    new p0.C0().m1(2)" }
        val target = tempDir.resolve("Many.groovy")
        val source = "class Many {\n  void run() {\n$calls\n  }\n}\n"
        target.writeText(source)
        val uri = target.toUri()
        compilation.compile(uri, source)
        val astModel = checkNotNull(compilation.getAstModel(uri))
        val symbols = CountingList(compilation.getAllSymbolStorages().values.flatMap { it.symbols.values.flatten() })
        val context = HintContext(
            astModel = astModel,
            moduleNode = compilation.getAst(uri) as? org.codehaus.groovy.ast.ModuleNode,
            symbolTable = null,
            workspaceSymbols = symbols,
            compilationService = compilation,
            semanticResolver = SemanticTypeResolver(compilation.classpathService.getTypeSolver()),
            config = InlayHintsConfiguration(typeHints = false, parameterHints = true),
            logger = io.github.oshai.kotlinlogging.KotlinLogging.logger {},
        )
        val strategy = ParameterInlayHintStrategy()

        val hints = astModel.getAllNodes().filter { strategy.canHandle(it, context) }
            .flatMap { strategy.generateHints(it, context) }

        assertEquals(15, hints.size, "five m0 calls with two hints and five m1 calls with one")
        assertEquals(1, symbols.iterations, "the request's symbols must be grouped once")
    }

    /** Counts full passes over the workspace symbols. */
    private class CountingList<T>(private val inner: List<T>) : AbstractList<T>() {
        var iterations = 0
        override val size: Int get() = inner.size
        override fun get(index: Int): T = inner[index]
        override fun iterator(): Iterator<T> = inner.iterator().also { iterations++ }
    }

    private fun index(name: String, content: String) = runBlocking {
        compilation.symbolIndexingService.indexFile(tempDir.resolve(name).also { it.writeText(content) }.toUri())
    }
}
