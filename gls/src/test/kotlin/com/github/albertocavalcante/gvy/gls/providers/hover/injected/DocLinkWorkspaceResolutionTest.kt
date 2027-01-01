// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

import com.github.albertocavalcante.gvy.build.DependencyProvenance
import com.github.albertocavalcante.gvy.build.DependencyRole
import com.github.albertocavalcante.gvy.build.DependencyTarget
import com.github.albertocavalcante.gvy.build.ResolvedDependencyArtifact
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

    @Test
    fun `selected target resolves binary doc links from its own ordered classpath`(): Unit = runTest {
        val dirA = compileJavaFixture("binA", "sample", "Service", "public void fromA() {}")
        val dirB = compileJavaFixture("binB", "sample", "Service", "public void fromB() {}")
        val rootA = tempDir.resolve("tA/src")
        val rootB = tempDir.resolve("tB/src")
        Files.createDirectories(rootA)
        Files.createDirectories(rootB)

        val (compilation, documents, provider) = createHoverSetup()
        val evidence = TargetDependencyEvidence.Scoped(
            listOf(
                targetSnapshot("modA", tempDir.resolve("tA"), listOf(rootA), listOf(dirA)),
                targetSnapshot("modB", tempDir.resolve("tB"), listOf(rootB), listOf(dirB)),
            ),
        )
        // Global workspace classpath puts dirA first, while Target B only has dirB.
        compilation.updateWorkspaceModel(tempDir, listOf(dirA, dirB), listOf(rootA, rootB), evidence)

        val callerB = rootB.resolve("CallerB.groovy").toUri()
        val code = "/** {@link sample.Service#fromB()} and {@link sample.Service#fromA()}. */\nclass CallerB {}"
        documents.put(callerB, code)
        compilation.compile(callerB, code)

        val fromBHover =
            assertNotNull(provider.provideHover(callerB.toString(), Position(0, code.indexOf("fromB") + 2)))
        assertContains(fromBHover.contents.right.value, "void fromB()")
        assertNull(provider.provideHover(callerB.toString(), Position(0, code.indexOf("fromA") + 2)))
    }

    @Test
    fun `ambiguous shared-source caller requires agreement across all owning targets`(): Unit = runTest {
        val rootA = tempDir.resolve("ambA/src")
        val rootB = tempDir.resolve("ambB/src")
        val sharedRoot = tempDir.resolve("shared/src")
        listOf(rootA, rootB, sharedRoot).forEach { Files.createDirectories(it.resolve("demo")) }

        val sharedFirst = sharedRoot.resolve("demo/First.groovy")
        val exclusiveA = rootA.resolve("demo/ExclusiveA.groovy")
        val conflictA = rootA.resolve("demo/Conflict.groovy")
        val conflictB = rootB.resolve("demo/Conflict.groovy")
        Files.writeString(sharedFirst, "package demo\n/** Shared First. */\nclass First {}\n")
        Files.writeString(exclusiveA, "package demo\n/** Only in A. */\nclass ExclusiveA {}\n")
        Files.writeString(conflictA, "package demo\n/** Conflict A. */\nclass Conflict {}\n")
        Files.writeString(conflictB, "package demo\n/** Conflict B. */\nclass Conflict {}\n")

        val (compilation, documents, provider) = createHoverSetup()
        val evidence = TargetDependencyEvidence.Scoped(
            listOf(
                targetSnapshot("ambA", tempDir.resolve("ambA"), listOf(rootA, sharedRoot), emptyList()),
                targetSnapshot("ambB", tempDir.resolve("ambB"), listOf(rootB, sharedRoot), emptyList()),
            ),
        )
        compilation.updateWorkspaceModel(tempDir, emptyList(), listOf(rootA, rootB, sharedRoot), evidence)
        compilation.symbolIndexingService.indexAllWorkspaceSources(
            listOf(sharedFirst.toUri(), exclusiveA.toUri(), conflictA.toUri(), conflictB.toUri()),
        )

        val callerUri = sharedRoot.resolve("demo/SharedCaller.groovy").toUri()
        val code = """
            package demo
            /** {@link First}, {@link ExclusiveA}, {@link Conflict}, {@link java.util.List}. */
            class SharedCaller {}
        """.trimIndent()
        documents.put(callerUri, code)
        compilation.compile(callerUri, code)

        val line = code.lines()[1]
        val firstHover =
            assertNotNull(provider.provideHover(callerUri.toString(), Position(1, line.indexOf("First") + 2)))
        assertContains(firstHover.contents.right.value, "Shared First.")
        assertNull(provider.provideHover(callerUri.toString(), Position(1, line.indexOf("ExclusiveA") + 2)))
        assertNull(provider.provideHover(callerUri.toString(), Position(1, line.indexOf("Conflict") + 2)))
        assertContains(
            assertNotNull(provider.provideHover(callerUri.toString(), Position(1, line.indexOf("List") + 2)))
                .contents.right.value,
            "interface List",
        )
    }

    @Test
    fun `ambiguous same-package class terminates lookup instead of falling through to default imports`(): Unit =
        runTest {
            val (compilation, documents, provider) = createHoverSetup()
            val dateA = URI.create("file:///DateA.groovy")
            val dateB = URI.create("file:///DateB.groovy")
            val dateCode = "package demo\nclass Date {}\n"
            documents.put(dateA, dateCode)
            documents.put(dateB, dateCode)
            compilation.compile(dateA, dateCode)
            compilation.compile(dateB, dateCode)

            val caller = URI.create("file:///DateCaller.groovy")
            val callerCode = "package demo\n/** Uses {@link Date}. */\nclass DateCaller {}"
            documents.put(caller, callerCode)
            compilation.compile(caller, callerCode)

            val col = callerCode.lines()[1].indexOf("Date") + 1
            assertNull(provider.provideHover(caller.toString(), Position(1, col)))
        }

    @Test
    fun `symlinked disk index and open buffer deduplicate by canonical file identity`(): Unit = runTest {
        val realRoot = tempDir.resolve("real-src")
        Files.createDirectories(realRoot.resolve("demo"))
        val realFile = realRoot.resolve("demo/Helper.groovy")
        Files.writeString(realFile, "package demo\nclass Helper {\n    void oldMethod() {}\n}\n")

        val linkRoot = tempDir.resolve("link-src")
        Files.createSymbolicLink(linkRoot, realRoot)
        val linkFile = linkRoot.resolve("demo/Helper.groovy")

        val (compilation, documents, provider) = createHoverSetup()
        compilation.workspaceManager.initializeWorkspace(tempDir)
        compilation.symbolIndexingService.indexAllWorkspaceSources(listOf(linkFile.toUri()))

        // Open the same physical file via its real path and add a new method without false ambiguity.
        documents.put(realFile.toUri(), "package demo\nclass Helper {\n    void addedMethod() {}\n}\n")

        val callerUri = realRoot.resolve("demo/UseHelper.groovy").toUri()
        val callerCode = "package demo\n/** See {@link Helper#addedMethod()}. */\nclass UseHelper {}"
        documents.put(callerUri, callerCode)
        compilation.compile(callerUri, callerCode)

        val col = callerCode.lines()[1].indexOf("addedMethod") + 2
        val hover = assertNotNull(provider.provideHover(callerUri.toString(), Position(1, col)))
        assertContains(hover.contents.right.value, "void addedMethod()")
    }

    private fun targetSnapshot(
        name: String,
        projectDir: Path,
        roots: List<Path>,
        artifactPaths: List<Path>,
    ): TargetDependencySnapshot = TargetDependencySnapshot(
        target = DependencyTarget(URI.create("test:$name"), projectDir, "main"),
        role = DependencyRole.COMPILE,
        provenance = DependencyProvenance("test", 1),
        state = TargetDependencyState.COMPLETE,
        artifacts = artifactPaths.map { ResolvedDependencyArtifact(it) },
        sourceRoots = roots,
    )

    private fun compileJavaFixture(label: String, pkg: String, className: String, body: String): Path {
        val compiler = ToolProvider.getSystemJavaCompiler()
        assertNotNull(compiler, "JDK Java compiler must be available for binary fixture test")
        val srcDir = tempDir.resolve("$label-src")
        val outDir = tempDir.resolve("$label-out")
        Files.createDirectories(srcDir.resolve(pkg))
        Files.createDirectories(outDir)
        val srcFile = srcDir.resolve("$pkg/$className.java")
        Files.writeString(srcFile, "package $pkg; public class $className { $body }")
        assertEquals(0, compiler.run(null, null, null, "-d", outDir.toString(), srcFile.toString()))
        return outDir
    }
}
