// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition.resolution

import com.github.albertocavalcante.groovyparser.ast.types.Position
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.definition.DefinitionResolver
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Cross-file class definitions come from the class-name lookup, for closed and unsaved files (#1312). */
class GlobalClassWorkspaceLookupTest {
    @TempDir
    lateinit var tempDir: Path

    private val compilation = spyk(GroovyCompilationService())
    private val strategy = GlobalClassResolutionStrategy(compilation)

    @AfterEach
    fun close(): Unit = compilation.clearCaches()

    @Test
    fun `a script assignment shadows a bare class candidate`(): Unit = runBlocking {
        compilation.symbolIndexingService.indexFile(file("Greeter.groovy", "package app\nclass Greeter {}"))
        val uri = referencingFile("Script.groovy", "Greeter = 'abc'\nGreeter.trim()")
        val model = checkNotNull(compilation.getAstModel(uri))
        val call = model.getAllNodes().filterIsInstance<MethodCallExpression>().first { it.methodAsString == "trim" }
        val context = ResolutionContext(call, uri, Position(1, 1), isMemberTypeUse = false, model = model)
        assertTrue(strategy.resolve(context).isLeft())
        assertTrue(ClasspathResolutionStrategy(compilation, null).resolve(context).isLeft())
        verify(exactly = 0) { compilation.findClasspathClass("Greeter") }
    }

    @Test
    fun `a local in another method does not hide a class candidate`(): Unit = runBlocking {
        val uri = referencingFile(
            "Page.groovy",
            "class Page { def other() { def Greeter = 1 }; def run() { Greeter.hello() } }",
        )
        val model = checkNotNull(compilation.getAstModel(uri))
        val call = model.getAllNodes().filterIsInstance<MethodCallExpression>().first { it.methodAsString == "hello" }
        assertEquals("Greeter", referencedClass(call, model)?.value)
    }

    @Test
    fun `an unlinked local read still has a declaration in the enclosing block`(): Unit = runBlocking {
        val uri = referencingFile("Partial.groovy", "def Greeter = 'abc'\nGreeter.trim()")
        val model = checkNotNull(compilation.getAstModel(uri))
        val call = model.getAllNodes().filterIsInstance<MethodCallExpression>().first { it.methodAsString == "trim" }
        // Simulate a partial parse that lost the link from this read to its declaration.
        (call.objectExpression as VariableExpression).accessedVariable = null
        assertEquals(null, referencedClass(call, model))
    }

    private suspend fun candidate(name: String, source: String): String? {
        val uri = referencingFile(name, source)
        val model = checkNotNull(compilation.getAstModel(uri))
        val call = model.getAllNodes().filterIsInstance<MethodCallExpression>().first { it.methodAsString == "hello" }
        return referencedClass(call, model)?.value
    }

    @Test
    fun `a this binding owned by another class does not hide a script class candidate`(): Unit = runBlocking {
        assertEquals(
            "Greeter",
            candidate("Page.groovy", "class Holder { def run() { this.Greeter = 'a' } }\nGreeter.hello()"),
        )
    }

    @Test
    fun `a this binding in the reading class still hides the class candidate`(): Unit = runBlocking {
        assertEquals(null, candidate("Same.groovy", "class Same { def run() { this.Greeter = 'a'; Greeter.hello() } }"))
    }

    @Test
    fun `a later declaration does not hide an earlier class candidate`(): Unit = runBlocking {
        assertEquals("Greeter", candidate("Later.groovy", "Greeter.hello()\ndef Greeter = 1"))
    }

    @Test
    fun `a declaration does not hide a class candidate in its own initializer`(): Unit = runBlocking {
        assertEquals("Greeter", candidate("Init.groovy", "def Greeter = Greeter.hello()"))
    }

    @Test
    fun `a loop declaration does not hide a class candidate after the loop`(): Unit = runBlocking {
        assertEquals(
            "Greeter",
            candidate("Loop.groovy", "for (int Greeter = 0; Greeter < 1; Greeter++) {}\nGreeter.hello()"),
        )
    }

    @Test
    fun `an unqualified static import call does not name the owner class`(): Unit = runBlocking {
        val uri = referencingFile("Use.groovy", "import static java.lang.Math.abs\nabs(-1)")
        val model = checkNotNull(compilation.getAstModel(uri))
        val call = model.getAllNodes().filterIsInstance<StaticMethodCallExpression>().first { it.method == "abs" }
        assertEquals(null, referencedClass(call, model))
    }

    @Test
    fun `an uppercase local does not open an unrelated workspace or classpath class`(): Unit = runBlocking {
        compilation.symbolIndexingService.indexFile(file("Greeter.groovy", "package app\nclass Greeter {}"))
        val uri = referencingFile("Use.groovy", "def Greeter = 'abc'\nGreeter.trim()")
        val call = checkNotNull(compilation.getAstModel(uri)).getAllNodes()
            .filterIsInstance<MethodCallExpression>().first { it.methodAsString == "trim" }
        val context = ResolutionContext(call, uri, Position(1, 1), isMemberTypeUse = false)

        assertTrue(strategy.resolve(context).isLeft())
        assertTrue(ClasspathResolutionStrategy(compilation, null).resolve(context).isLeft())
        verify(exactly = 0) { compilation.findClasspathClass("Greeter") }
    }

    @Test
    fun `a class in a closed workspace file resolves to that file`(): Unit = runBlocking {
        val closed = file("Greeter.groovy", "package app\nclass Greeter {}")
        compilation.symbolIndexingService.indexFile(closed)

        assertEquals(closed to "app.Greeter", resolve("Greeter"))
        assertEquals(closed to "app.Greeter", resolve("app.Greeter"))
    }

    @Test
    fun `an unsaved buffer resolves and a renamed class does not`(): Unit = runBlocking {
        val buffer = tempDir.resolve("Draft.groovy").toUri() // never written to disk
        assertTrue(compilation.compile(buffer, "package buf\nclass Draft {}").isSuccess)
        assertEquals(buffer to "buf.Draft", resolve("Draft"))

        assertTrue(compilation.compile(buffer, "package buf\nclass Renamed {}").isSuccess)

        assertEquals(null, resolve("Draft"))
    }

    @Test
    fun `a qualified reference resolves to its own class, not the first same-name class`(): Unit = runBlocking {
        val first = file("a.groovy", "package a\nclass Shared {}")
        val second = file("b.groovy", "package b\nclass Shared {}")
        listOf(second, first).forEach { compilation.symbolIndexingService.indexFile(it) }

        assertEquals(second to "b.Shared", resolve("b.Shared"))
        assertEquals(first to "a.Shared", resolve("a.Shared"))
    }

    @Test
    fun `without a full-name match the simple name decides in URI order as before`(): Unit = runBlocking {
        val second = file("b.groovy", "package b\nclass Shared {}")
        val first = file("a.groovy", "package a\nclass Shared {}")
        listOf(second, first).forEach { compilation.symbolIndexingService.indexFile(it) }

        assertEquals(first to "a.Shared", resolve("c.Shared"))
    }

    @Test
    fun `an exact match that cannot be loaded falls back to the simple-name candidates`(): Unit = runBlocking {
        val first = file("a.groovy", "package a\nclass Shared {}")
        val gone = file("b.groovy", "package b\nclass Shared {}")
        listOf(first, gone).forEach { compilation.symbolIndexingService.indexFile(it) }
        java.nio.file.Files.delete(java.nio.file.Path.of(gone)) // still indexed, but its AST can no longer load

        assertEquals(first to "a.Shared", resolve("b.Shared"))
    }

    @Test
    fun `a bare name in a default-package file prefers the default-package class`(): Unit = runBlocking {
        val packaged = file("a.groovy", "package a\nclass Shared {}")
        val bare = file("z.groovy", "class Shared {}")
        listOf(packaged, bare).forEach { compilation.symbolIndexingService.indexFile(it) }
        val from = referencingFile("UsesBare.groovy", "class UsesBare {}")

        assertEquals(bare to "Shared", resolve("Shared", from))
        assertEquals(packaged to "a.Shared", resolve("a.Shared", from))
    }

    @Test
    fun `a bare name in a packaged file keeps the URI-order result`(): Unit = runBlocking {
        // Packaged code cannot use a default-package class, so it must not be preferred.
        val packaged = file("a.groovy", "package a\nclass Shared {}")
        val bare = file("z.groovy", "class Shared {}")
        listOf(packaged, bare).forEach { compilation.symbolIndexingService.indexFile(it) }
        val from = referencingFile("UsesPackaged.groovy", "package c\nclass UsesPackaged {}")

        assertEquals(packaged to "a.Shared", resolve("Shared", from))
    }

    @Test
    fun `a qualified nested class resolves to its own package`(): Unit = runBlocking {
        val first = file("a.groovy", "package a\nclass Outer { static class Inner {} }")
        val second = file("b.groovy", "package b\nclass Outer { static class Inner {} }")
        listOf(first, second).forEach { compilation.symbolIndexingService.indexFile(it) }

        assertEquals(second to "b.Outer\$Inner", resolve("b.Outer\$Inner"))
    }

    @Test
    fun `a class differing only in case does not resolve`(): Unit = runBlocking {
        // The name index folds case for prefix lookups; an exact lookup still compares names exactly.
        val lower = file("a.groovy", "package low\nclass greeter {}")
        val upper = file("b.groovy", "package app\nclass Greeter {}")
        listOf(lower, upper).forEach { compilation.symbolIndexingService.indexFile(it) }

        assertEquals(upper to "app.Greeter", resolve("Greeter"), "a.groovy sorts first but its class differs in case")
        assertEquals(null, resolve("GREETER"))
    }

    @Test
    fun `a nested class resolves by its binary name`(): Unit = runBlocking {
        val outer = file("Outer.groovy", "package app\nclass Outer { static class Inner {} }")
        compilation.symbolIndexingService.indexFile(outer)

        assertEquals(outer to "app.Outer\$Inner", resolve("app.Outer\$Inner"))
        assertEquals(outer to "app.Outer", resolve("Outer"))
    }

    @Test
    fun `a nested class written in source form resolves to its own package`(): Unit = runBlocking {
        val first = file("a.groovy", "package a\nclass Outer { static class Inner {} }")
        val second = file("b.groovy", "package b\nclass Outer { static class Mid { static class Inner {} } }")
        listOf(first, second).forEach { compilation.symbolIndexingService.indexFile(it) }

        assertEquals(first to "a.Outer\$Inner", resolve("a.Outer.Inner"))
        assertEquals(second to "b.Outer\$Mid\$Inner", resolve("b.Outer.Mid.Inner"))
        assertEquals(second to "b.Outer\$Mid", resolve("b.Outer.Mid"))
    }

    @Test
    fun `the lookup does not scan every indexed file`(): Unit = runBlocking {
        compilation.symbolIndexingService.indexFile(file("Greeter.groovy", "package app\nclass Greeter {}"))

        resolve("Greeter")

        verify(exactly = 0) { compilation.getAllSymbolStorages() }
    }

    private fun file(name: String, content: String): URI = tempDir.resolve(name).also { it.writeText(content) }.toUri()

    private suspend fun referencingFile(name: String, content: String): URI {
        val uri = tempDir.resolve("src").resolve(name).toUri() // an unsaved buffer outside the indexed files
        assertTrue(compilation.compile(uri, content).isSuccess)
        return uri
    }

    private suspend fun resolve(name: String, from: URI = URI.create("file:///Main.groovy")): Pair<URI, String>? {
        val context = ResolutionContext(
            targetNode = ClassNode(name, 0, ClassHelper.OBJECT_TYPE),
            documentUri = from,
            position = Position(0, 0),
            isMemberTypeUse = false,
        )
        return strategy.resolve(context).fold(
            ifLeft = { null },
            ifRight = { result ->
                val source = result as DefinitionResolver.DefinitionResult.Source
                source.uri to (source.node as ClassNode).name
            },
        )
    }
}
