// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion.strategy

import com.github.albertocavalcante.groovyparser.resolution.typesolvers.ReflectionTypeSolver
import com.github.albertocavalcante.gvy.gls.providers.completion.CompletionProvider
import com.github.albertocavalcante.gvy.gls.test.LspTestFixture
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Import completion offers the packages and classes of the workspace next to those of the classpath. */
class WorkspaceImportCompletionTest {

    private lateinit var fixture: LspTestFixture

    @BeforeEach
    fun setUp() {
        fixture = LspTestFixture()
        compileWorkspaceFile("file:///ws/Animal.groovy", "package demo\n\nclass Animal {}")
        compileWorkspaceFile("file:///ws/Dog.groovy", "package demo\n\nclass Dog {}")
        compileWorkspaceFile("file:///ws/Tags.groovy", "package demo.util\n\nclass Tags {}")
    }

    private fun compileWorkspaceFile(uri: String, content: String) = runBlocking {
        val result = fixture.compilationService.compile(URI.create(uri), content)
        assertTrue(result.isSuccess, "workspace file must compile: ${result.diagnostics}")
    }

    /** Completes at the end of [importLine], the first line of the edited file. */
    private fun completeImport(importLine: String): List<CompletionItem> = runBlocking {
        val code = "$importLine\n\nclass Sample {}"
        fixture.documentProvider.put(fixture.uri, code)
        CompletionProvider.getContextualCompletions(
            fixture.uri.toString(),
            0,
            importLine.length,
            fixture.compilationService,
            SemanticTypeResolver(ReflectionTypeSolver()),
            code,
        )
    }

    private fun List<CompletionItem>.labels() = map { it.label }

    @Test
    fun `a dotted prefix offers the classes and sub-packages of that package`() {
        val items = completeImport("import demo.")

        assertEquals(listOf("demo.Animal", "demo.Dog", "demo.util"), items.labels().sorted())
        assertTrue("static" !in items.labels(), "a dotted prefix is not the static keyword")
    }

    @Test
    fun `a class item looks like a classpath class item`() {
        val animal = completeImport("import demo.").single { it.label == "demo.Animal" }

        assertEquals(CompletionItemKind.Class, animal.kind)
        assertEquals("demo.Animal", animal.detail)
        assertEquals("demo.Animal", animal.insertText)
        assertEquals("demo.Animal", animal.textEdit.left.newText)
        assertEquals(7, animal.textEdit.left.range.start.character)
        assertEquals("import demo.".length, animal.textEdit.left.range.end.character)
    }

    @Test
    fun `a package item is a module that replaces the typed prefix`() {
        val util = completeImport("import demo.").single { it.label == "demo.util" }

        assertEquals(CompletionItemKind.Module, util.kind)
        assertEquals("demo.util", util.insertText)
        assertEquals("demo.util", util.textEdit.left.newText)
    }

    @Test
    fun `a package prefix offers the package`() {
        val items = completeImport("import de")

        assertTrue("demo" in items.labels(), "got ${items.labels()}")
        assertEquals(CompletionItemKind.Module, items.single { it.label == "demo" }.kind)
    }

    @Test
    fun `a class prefix offers only the matching class of the package`() {
        val labels = completeImport("import demo.A").labels()

        assertTrue("demo.Animal" in labels, "got $labels")
        assertTrue("demo.Dog" !in labels, "got $labels")
    }

    @Test
    fun `a nested package lists its own classes only`() {
        assertEquals(listOf("demo.util.Tags"), completeImport("import demo.util.").labels())
    }

    @Test
    fun `a blank prefix still offers static and no workspace class`() {
        val labels = completeImport("import ").labels()

        assertTrue("static" in labels, "got $labels")
        assertTrue(labels.none { it.startsWith("demo") }, "got $labels")
    }

    @Test
    fun `a static import of a workspace package offers what it offered before`() {
        assertEquals(emptyList(), completeImport("import static demo.").labels())
    }

    @Test
    fun `a classpath package still offers its classes within the limit`() {
        val labels = completeImport("import java.util.").labels()

        assertEquals(50, labels.size)
        assertTrue("java.util.AbstractList" in labels, "got $labels")
    }

    @Test
    fun `a classpath class prefix still offers the well-known names`() {
        val labels = completeImport("import java.util.Li").labels()

        assertTrue("java.util.List" in labels, "got $labels")
        assertTrue("java.util.LinkedList" in labels, "got $labels")
    }

    @Test
    fun `a simple-name prefix offers workspace classes by simple name`() {
        val labels = completeImport("import Ani").labels()

        assertTrue("demo.Animal" in labels, "got $labels")
        assertTrue("demo.Dog" !in labels, "got $labels")
    }

    @Test
    fun `a look-alike package is not offered under the package`() {
        compileWorkspaceFile("file:///ws/Other.groovy", "package demos\n\nclass Other {}")

        assertEquals(listOf("demo.Animal", "demo.Dog", "demo.util"), completeImport("import demo.").labels().sorted())
        val packages = completeImport("import de").labels()
        assertTrue("demo" in packages && "demos" in packages, "got $packages")
    }

    @Test
    fun `a partial static keyword still offers static`() {
        assertTrue("static" in completeImport("import sta").labels())
    }

    @Test
    fun `partial static prefixes offer both static and matching packages and classes`() {
        compileWorkspaceFile("file:///ws/SampleSpec.groovy", "package spock.demo\n\nclass SampleSpec {}")
        compileWorkspaceFile("file:///ws/StackHelper.groovy", "package stack\n\nclass StackHelper {}")
        val workspaceLabels = setOf("spock", "spock.demo.SampleSpec", "stack", "stack.StackHelper")

        val singleCharItems = completeImport("import s")
        val singleCharLabels = singleCharItems.labels()
        assertTrue("static" in singleCharLabels, "got $singleCharLabels")
        assertTrue("spock" in singleCharLabels, "got $singleCharLabels")
        assertTrue("stack" in singleCharLabels, "got $singleCharLabels")
        assertTrue("spock.demo.SampleSpec" in singleCharLabels, "got $singleCharLabels")
        assertTrue(
            singleCharItems.any {
                it.kind == CompletionItemKind.Class &&
                    it.label !in workspaceLabels &&
                    it.label.substringAfterLast('.').startsWith("s", ignoreCase = true)
            },
            "Expected classpath class candidates in $singleCharLabels",
        )
        val spockEdit = singleCharItems.single { it.label == "spock" }.textEdit.left
        assertEquals(7, spockEdit.range.start.character)
        assertEquals("import s".length, spockEdit.range.end.character)

        val twoCharItems = completeImport("import st")
        val twoCharLabels = twoCharItems.labels()
        assertTrue("static" in twoCharLabels, "got $twoCharLabels")
        assertTrue("stack" in twoCharLabels, "got $twoCharLabels")
        assertTrue("stack.StackHelper" in twoCharLabels, "got $twoCharLabels")
        assertTrue(
            twoCharItems.any {
                it.kind == CompletionItemKind.Class &&
                    it.label !in workspaceLabels &&
                    it.label.substringAfterLast('.').startsWith("st", ignoreCase = true)
            },
            "Expected classpath class candidates in $twoCharLabels",
        )
        val stackEdit = twoCharItems.single { it.label == "stack" }.textEdit.left
        assertEquals(7, stackEdit.range.start.character)
        assertEquals("import st".length, stackEdit.range.end.character)

        val threeCharItems = completeImport("import sta")
        val threeCharLabels = threeCharItems.labels()
        assertTrue("static" in threeCharLabels, "got $threeCharLabels")
        assertTrue("stack" in threeCharLabels, "got $threeCharLabels")
        assertTrue("stack.StackHelper" in threeCharLabels, "got $threeCharLabels")
        assertTrue(
            threeCharItems.any {
                it.kind == CompletionItemKind.Class &&
                    it.label !in workspaceLabels &&
                    it.label.substringAfterLast('.').startsWith("sta", ignoreCase = true)
            },
            "Expected classpath class candidates in $threeCharLabels",
        )
        assertTrue("spock" !in threeCharLabels, "got $threeCharLabels")
    }

    @Test
    fun `trailing space after partial static prefix does not offer static keyword`() {
        assertTrue("static" in completeImport("import ").labels())
        assertTrue("static" in completeImport("import st").labels())
        val afterSpaceLabels = completeImport("import st ").labels()
        assertTrue("static" !in afterSpaceLabels, "Did not expect static after trailing space: $afterSpaceLabels")
    }

    @Test
    fun `nested and generated classes are offered in source form only under their outer class`() {
        compileWorkspaceFile(
            "file:///ws/Outer.groovy",
            "package demo\nclass Outer { static class Inner { } ; def r = new Runnable() { void run() { } } }",
        )

        val inPackage = completeImport("import demo.").labels()
        assertTrue("demo.Outer" in inPackage, "got $inPackage")
        assertTrue(inPackage.none { '$' in it || it.startsWith("demo.Outer.") }, "got $inPackage")
        assertEquals(listOf("demo.Outer.Inner"), completeImport("import demo.Outer.").labels())
    }

    @Test
    fun `a class renamed in a recompiled buffer is no longer offered under its old name`() {
        compileWorkspaceFile("file:///ws/Animal.groovy", "package demo\n\nclass Creature {}")

        val labels = completeImport("import demo.").labels()
        assertTrue("demo.Creature" in labels, "got $labels")
        assertTrue("demo.Animal" !in labels, "got $labels")
    }

    @Test
    fun `a prefix matching both a package and its class offers both`() {
        compileWorkspaceFile("file:///ws/Zoologist.groovy", "package zoo\n\nclass Zoologist {}")

        val items = completeImport("import zo")

        assertEquals(CompletionItemKind.Module, items.single { it.label == "zoo" }.kind)
        assertEquals(CompletionItemKind.Class, items.single { it.label == "zoo.Zoologist" }.kind)
    }

    @Test
    fun `a large workspace stays within the result limit`() {
        repeat(120) { n ->
            compileWorkspaceFile("file:///ws/Big$n.groovy", "package big\n\nclass Big$n {}")
        }

        assertEquals(50, completeImport("import big.").size)
    }
}
