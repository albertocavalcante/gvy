// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

import com.github.albertocavalcante.gvy.build.DependencyProvenance
import com.github.albertocavalcante.gvy.build.DependencyRole
import com.github.albertocavalcante.gvy.build.DependencyTarget
import com.github.albertocavalcante.gvy.build.TargetDependencyEvidence
import com.github.albertocavalcante.gvy.build.TargetDependencySnapshot
import com.github.albertocavalcante.gvy.build.TargetDependencyState
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverContentGenerator
import com.github.albertocavalcante.gvy.gls.providers.hover.HoverProvider
import com.github.albertocavalcante.gvy.gls.providers.hover.MethodCallMetadataResolver
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DocLinkWorkspaceResolutionTest {

    @TempDir
    lateinit var tempDir: Path

    private fun createHoverSetup(): Triple<GroovyCompilationService, DocumentProvider, HoverProvider> {
        val documents = DocumentProvider()
        val compilation = GroovyCompilationService(documentProvider = documents)
        val semantics = GroovySemantics(compilation.classpathService.getTypeLookup())
        val resolver = MethodCallMetadataResolver(compilation.classpathService, compilation.gdkProvider, semantics)
        val generator = HoverContentGenerator(semantics, resolver)
        val provider = HoverProvider(compilation, documents, generator)
        return Triple(compilation, documents, provider)
    }

    @Test
    fun `unopened indexed workspace class resolves without DocumentProvider or precompilation`(): Unit = runTest {
        val (compilation, documents, provider) = createHoverSetup()
        compilation.workspaceManager.initializeWorkspace(tempDir)
        val unopenedFile = tempDir.resolve("UnopenedService.groovy")
        Files.writeString(unopenedFile, "/** Indexed from disk. */\nclass UnopenedService {}\n")
        compilation.symbolIndexingService.indexAllWorkspaceSources(listOf(unopenedFile.toUri()))

        val callerUri = tempDir.resolve("Caller.groovy").toUri()
        val callerCode = "/** Uses {@link UnopenedService}. */\nclass Caller {}"
        documents.put(callerUri, callerCode)
        compilation.compile(callerUri, callerCode)

        val col = callerCode.indexOf("UnopenedService")
        val indexedHover = assertNotNull(provider.provideHover(callerUri.toString(), Position(0, col + 3)))
        assertContains(indexedHover.contents.right.value, "class UnopenedService")
    }

    @Test
    fun `edited open document rejects stale cached methods and broken buffers return null`(): Unit = runTest {
        val (compilation, documents, provider) = createHoverSetup()
        val otherUri = URI.create("file:///Other.groovy")
        val initialOther = """
            class Other {
                void removed() {}
                void kept() {}
            }
        """.trimIndent()
        documents.put(otherUri, initialOther)
        compilation.compile(otherUri, initialOther)

        val callerUri = URI.create("file:///CallerFreshness.groovy")
        val callerCode = """
            /** See {@link Other#removed()} and {@link Other#kept()}. */
            class CallerFreshness {}
        """.trimIndent()
        documents.put(callerUri, callerCode)
        compilation.compile(callerUri, callerCode)

        val removedCol = callerCode.indexOf("Other#removed()") + 6
        val keptCol = callerCode.indexOf("Other#kept()") + 6
        assertNotNull(provider.provideHover(callerUri.toString(), Position(0, removedCol)))

        // Simulate debounced open-buffer edit removing `removed()` without calling compile() explicitly.
        documents.put(
            otherUri,
            """
                class Other {
                    void kept() {}
                }
            """.trimIndent(),
        )
        assertNull(provider.provideHover(callerUri.toString(), Position(0, removedCol)))
        assertContains(
            assertNotNull(provider.provideHover(callerUri.toString(), Position(0, keptCol))).contents.right.value,
            "void kept()",
        )

        // Broken open buffer must not fall back to a stale cached declaration.
        documents.put(otherUri, "class Other { void (")
        assertNull(provider.provideHover(callerUri.toString(), Position(0, keptCol)))
    }

    @Test
    fun `ambiguous duplicate FQNs in workspace decline rather than guess`(): Unit = runTest {
        val (dupComp, dupDocs, dupProvider) = createHoverSetup()
        val dupA = URI.create("file:///DupA.groovy")
        val dupB = URI.create("file:///DupB.groovy")
        val dupCode = "package dup\nclass Same {}\n"
        dupDocs.put(dupA, dupCode)
        dupDocs.put(dupB, dupCode)
        dupComp.compile(dupA, dupCode)
        dupComp.compile(dupB, dupCode)

        val dupCaller = URI.create("file:///DupCaller.groovy")
        val dupCallerCode = "/** {@link dup.Same} */\nclass DupCaller {}"
        dupDocs.put(dupCaller, dupCallerCode)
        dupComp.compile(dupCaller, dupCallerCode)
        assertNull(dupProvider.provideHover(dupCaller.toString(), Position(0, dupCallerCode.indexOf("dup.Same") + 4)))
    }

    @Test
    fun `scoped workspace targets isolate doc links to the requesting document target`(): Unit = runTest {
        val (scopedComp, scopedDocs, scopedProvider) = createHoverSetup()
        val rootA = tempDir.resolve("modA/src/main/groovy")
        val rootB = tempDir.resolve("modB/src/main/groovy")
        Files.createDirectories(rootA.resolve("demo"))
        Files.createDirectories(rootB.resolve("demo"))

        val sharedA = rootA.resolve("demo/Shared.groovy")
        val sharedB = rootB.resolve("demo/Shared.groovy")
        val onlyInB = rootB.resolve("demo/OnlyInB.groovy")
        Files.writeString(sharedA, "package demo\n/** Target A Shared. */\nclass Shared {}\n")
        Files.writeString(sharedB, "package demo\n/** Target B Shared. */\nclass Shared {}\n")
        Files.writeString(onlyInB, "package demo\n/** Exclusive to Target B. */\nclass OnlyInB {}\n")

        val evidence = TargetDependencyEvidence.Scoped(
            listOf(
                TargetDependencySnapshot(
                    target = DependencyTarget(URI.create("test:modA"), tempDir.resolve("modA"), "main"),
                    role = DependencyRole.COMPILE,
                    provenance = DependencyProvenance("test", 1),
                    state = TargetDependencyState.COMPLETE,
                    artifacts = emptyList(),
                    sourceRoots = listOf(rootA),
                ),
                TargetDependencySnapshot(
                    target = DependencyTarget(URI.create("test:modB"), tempDir.resolve("modB"), "main"),
                    role = DependencyRole.COMPILE,
                    provenance = DependencyProvenance("test", 1),
                    state = TargetDependencyState.COMPLETE,
                    artifacts = emptyList(),
                    sourceRoots = listOf(rootB),
                ),
            ),
        )
        scopedComp.updateWorkspaceModel(tempDir, emptyList(), listOf(rootA, rootB), evidence)
        scopedComp.symbolIndexingService.indexAllWorkspaceSources(
            listOf(sharedA.toUri(), sharedB.toUri(), onlyInB.toUri()),
        )

        val callerA = rootA.resolve("demo/CallerA.groovy").toUri()
        val callerACode = """
            package demo
            /** Uses {@link Shared} and {@link OnlyInB}. */
            class CallerA {}
        """.trimIndent()
        scopedDocs.put(callerA, callerACode)
        scopedComp.compile(callerA, callerACode)

        val sharedHover = assertNotNull(
            scopedProvider.provideHover(callerA.toString(), Position(1, callerACode.lines()[1].indexOf("Shared") + 2)),
        )
        assertContains(sharedHover.contents.right.value, "Target A Shared.")
        assertNull(
            scopedProvider.provideHover(callerA.toString(), Position(1, callerACode.lines()[1].indexOf("OnlyInB") + 2)),
        )
    }

    @Test
    fun `missing transitive binary dependency on classpath doc-link member degrades cleanly to null`(): Unit = runTest {
        val compiler = ToolProvider.getSystemJavaCompiler()
        assertNotNull(compiler, "JDK Java compiler must be available for binary fixture test")

        val srcDir = tempDir.resolve("bin-src")
        val outDir = tempDir.resolve("bin-out")
        Files.createDirectories(srcDir.resolve("binpkg"))
        Files.createDirectories(outDir)

        val missingSrc = srcDir.resolve("binpkg/MissingBase.java")
        val holderSrc = srcDir.resolve("binpkg/SubHolder.java")
        Files.writeString(missingSrc, "package binpkg; public class MissingBase {}")
        Files.writeString(
            holderSrc,
            "package binpkg; public class SubHolder extends MissingBase { public void broken() {} }",
        )
        val rc = compiler.run(
            null,
            null,
            null,
            "-d",
            outDir.toString(),
            missingSrc.toString(),
            holderSrc.toString(),
        )
        assertEquals(0, rc, "Fixture compilation should succeed")
        Files.delete(outDir.resolve("binpkg/MissingBase.class"))

        val (compilation, documents, provider) = createHoverSetup()
        compilation.updateWorkspaceModel(tempDir, listOf(outDir), emptyList())

        val uri = tempDir.resolve("UseHolder.groovy").toUri()
        val code = "/** Uses {@link binpkg.SubHolder#broken()}. */\nclass UseHolder {}"
        documents.put(uri, code)
        compilation.compile(uri, code)

        // Missing supertype dependency must degrade cleanly to null without throwing NoClassDefFoundError.
        assertNull(provider.provideHover(uri.toString(), Position(0, code.indexOf("broken") + 2)))
    }
}
