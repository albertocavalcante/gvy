// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.indexing.WorkspaceSymbolIndex
import com.github.albertocavalcante.gvy.gls.worker.InProcessWorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.gvy.semantics.db.GroovySemanticDB
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocumentBuilder
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParserDiagnostic
import com.github.albertocavalcante.nativeapi.ParserRange
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.Phases
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceCompilerTest {
    private lateinit var parser: GroovyParserFacade
    private lateinit var workerSessionManager: WorkerSessionManager
    private lateinit var workspaceManager: WorkspaceManager
    private lateinit var workspaceCompiler: WorkspaceCompiler
    private lateinit var tempDir: java.nio.file.Path
    private val modules = ConcurrentHashMap<URI, ModuleNode>()

    @BeforeTest
    fun setup() {
        tempDir = Files.createTempDirectory("workspace-compiler-test")
        parser = GroovyParserFacade()
        workerSessionManager = WorkerSessionManager(
            defaultSession = InProcessWorkerSession(parser),
            sessionFactory = { InProcessWorkerSession(parser) },
        )
        workspaceManager = WorkspaceManager()
        workspaceCompiler = WorkspaceCompiler(
            workerSessionManager = workerSessionManager,
            workspaceManager = workspaceManager,
            // Keeps the published ASTs for the assertions; the compiler's result only names the files.
            semanticIndexer = SemanticIndexer(WorkspaceSymbolIndex(GroovySemanticDB())) { ast, uri ->
                modules[uri] = ast
                SemanticDocumentBuilder(ast, uri).build()
            },
        )
    }

    @AfterTest
    fun cleanup() {
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `cancellation during semantic document construction prevents the index commit`(): Unit = runTest {
        val file = Files.createDirectories(tempDir.resolve("src")).resolve("Cancelled.groovy")
        file.writeText("class Cancelled {}")
        workspaceManager.initializeWorkspace(tempDir)
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        lateinit var work: Job
        val indexer = SemanticIndexer(index) { ast, uri ->
            val document = SemanticDocumentBuilder(ast, uri).build()
            work.cancel()
            document
        }
        val compiler = WorkspaceCompiler(workerSessionManager, workspaceManager, indexer)

        work = async(start = CoroutineStart.LAZY) { compiler.compileWorkspace() }
        work.start()
        work.join()

        assertTrue(work.isCancelled)
        assertNull(index.getDocument(file.toUri()))
    }

    @Test
    fun `cancellation on semantic return releases workspace loaders without publishing`(): Unit = runTest {
        val file = Files.createDirectories(tempDir.resolve("src")).resolve("Cancelled.groovy")
        file.writeText("class Cancelled {}")
        val marker = "workspace-loader.marker"
        tempDir.resolve(marker).writeText("local")
        workspaceManager.initializeWorkspace(tempDir)
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        val worker = mockk<WorkerSessionManager>()
        val loaders = mutableListOf<groovy.lang.GroovyClassLoader>()
        val compiler = WorkspaceCompiler(worker, workspaceManager, SemanticIndexer(index))
        val work = async(start = CoroutineStart.LAZY) { compiler.compileWorkspace() }
        coEvery { worker.parse(any()) } coAnswers {
            val input = firstArg<ParseRequest>()
            val result = parser.parse(input)
            val loader = result.compilationUnit.classLoader
            loader.addClasspath(tempDir.toString())
            assertNotNull(loader.findResource(marker))
            loaders.add(loader)
            if (input.compilePhase == Phases.SEMANTIC_ANALYSIS) work.cancel()
            result
        }

        work.start()
        work.join()

        assertTrue(work.isCancelled)
        assertNull(index.getDocument(file.toUri()))
        assertEquals(2, loaders.size)
        loaders.forEach { assertNull(it.findResource(marker)) }
    }

    @Test
    fun `deletion during parsing cannot restore semantic records`(): Unit = runTest {
        val file = Files.createDirectories(tempDir.resolve("src")).resolve("Deleted.groovy")
        file.writeText("class Deleted { void greet() {} }")
        workspaceManager.initializeWorkspace(tempDir)
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        val indexer = SemanticIndexer(index)
        val worker = mockk<WorkerSessionManager>()
        coEvery { worker.parse(any()) } coAnswers {
            val result = parser.parse(firstArg())
            Files.delete(file)
            indexer.remove(file.toUri())
            result
        }
        val compiler = WorkspaceCompiler(worker, workspaceManager, indexer)

        compiler.compileWorkspace()

        assertNull(index.getDocument(file.toUri()), "in-flight results must not resurrect deleted records")
    }

    @Test
    fun `cache clear during parsing cannot restore semantic records`(): Unit = runTest {
        val file = Files.createDirectories(tempDir.resolve("src")).resolve("Cleared.groovy")
        file.writeText("class Cleared { void greet() {} }")
        workspaceManager.initializeWorkspace(tempDir)
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        val indexer = SemanticIndexer(index)
        val worker = mockk<WorkerSessionManager>()
        coEvery { worker.parse(any()) } coAnswers {
            val result = parser.parse(firstArg())
            indexer.clear()
            result
        }
        val compiler = WorkspaceCompiler(worker, workspaceManager, indexer)

        compiler.compileWorkspace()

        assertNull(index.getDocument(file.toUri()), "in-flight results must not undo cache invalidation")
    }

    @Test
    fun `compileWorkspace compiles multiple files together`(): Unit = runTest {
        // Create source directory structure
        val srcDir = tempDir.resolve("src")
        Files.createDirectories(srcDir)

        // Create two Groovy files
        val file1 = srcDir.resolve("File1.groovy")
        val file2 = srcDir.resolve("File2.groovy")

        file1.writeText("class File1 { String name }")
        file2.writeText("class File2 { File1 ref }")

        workspaceManager.initializeWorkspace(tempDir)

        // Compile workspace
        val result = workspaceCompiler.compileWorkspace()

        // Verify both files were compiled
        assertTrue(result.success, "Workspace compilation should succeed")
        assertEquals(2, result.compiled.size, "Should have compiled 2 modules")
        assertTrue(file1.toUri() in result.compiled, "Should contain File1 module")
        assertTrue(file2.toUri() in result.compiled, "Should contain File2 module")
    }

    @Test
    fun `compileWorkspace resolves cross-file class references`(): Unit = runTest {
        // Create source directory structure
        val srcDir = tempDir.resolve("src")
        Files.createDirectories(srcDir)

        // Create test files with cross-file references
        val baseClass = srcDir.resolve("BaseClass.groovy")
        val derivedClass = srcDir.resolve("DerivedClass.groovy")

        baseClass.writeText(
            """
            class BaseClass {
                String baseField
                void baseMethod() {}
            }
            """.trimIndent(),
        )

        derivedClass.writeText(
            """
            class DerivedClass extends BaseClass {
                void test() {
                    baseField = "test"  // Should resolve to BaseClass.baseField
                }
            }
            """.trimIndent(),
        )

        workspaceManager.initializeWorkspace(tempDir)

        // Compile workspace
        val result = workspaceCompiler.compileWorkspace()

        // Verify compilation succeeded with cross-file resolution
        assertTrue(result.success, "Workspace compilation should succeed")
        assertEquals(2, result.compiled.size)

        // Verify the resolved module is part of the result
        val derivedModule = modules[derivedClass.toUri()]
        assertNotNull(derivedModule, "Should have DerivedClass module")

        // Verify the class structure
        val derivedClassNode = derivedModule.classes.find { it.name == "DerivedClass" }
        assertNotNull(derivedClassNode, "Should find DerivedClass node")
        assertEquals("BaseClass", derivedClassNode.superClass.name, "Should extend BaseClass")
    }

    @Test
    fun `compileWorkspace resolves cross-file method calls`(): Unit = runTest {
        // Create source directory structure
        val srcDir = tempDir.resolve("src")
        Files.createDirectories(srcDir)

        // Create files with cross-file method calls
        val service = srcDir.resolve("Service.groovy")
        val client = srcDir.resolve("Client.groovy")

        service.writeText(
            """
            class Service {
                String getData() { return "data" }
            }
            """.trimIndent(),
        )

        client.writeText(
            """
            class Client {
                void useService() {
                    def svc = new Service()
                    def result = svc.getData()  // Cross-file method call
                }
            }
            """.trimIndent(),
        )

        workspaceManager.initializeWorkspace(tempDir)

        // Compile workspace
        val result = workspaceCompiler.compileWorkspace()

        // Should compile successfully with cross-file method resolution
        assertTrue(result.success, "Workspace compilation should succeed")
        assertTrue(result.errors.isEmpty(), "Should have no errors")
    }

    @Test
    fun `compileWorkspace handles syntax errors gracefully`(): Unit = runTest {
        // Create source directory structure
        val srcDir = tempDir.resolve("src")
        Files.createDirectories(srcDir)

        // Create one valid file and one with syntax error
        val validFile = srcDir.resolve("Valid.groovy")
        val invalidFile = srcDir.resolve("Invalid.groovy")

        validFile.writeText("class Valid { String field }")
        invalidFile.writeText("class Invalid { this is not valid groovy }")

        workspaceManager.initializeWorkspace(tempDir)

        // Compile workspace
        val result = workspaceCompiler.compileWorkspace()

        // Compilation should report failure and errors
        assertFalse(result.success, "Workspace compilation should fail due to syntax error")
        assertTrue(result.errors.isNotEmpty(), "Should have compilation errors")

        // At least one error should be for the invalid file
        val invalidFileErrors = result.errors.filter { it.uri == invalidFile.toUri() }
        assertTrue(invalidFileErrors.isNotEmpty(), "Should have errors for invalid file")
    }

    @Test
    fun `workspace reports semantic errors even when an AST was produced`(): Unit = runTest {
        val source = Files.createDirectories(tempDir.resolve("src")).resolve("Invalid.groovy")
        source.writeText("class Invalid {}")
        workspaceManager.initializeWorkspace(tempDir)
        val worker = mockk<WorkerSessionManager>()
        coEvery { worker.parse(any()) } coAnswers {
            parser.parse(firstArg()).copy(
                diagnostics = listOf(ParserDiagnostic(range = ParserRange.point(0, 0), message = "semantic error")),
            )
        }
        val compiler =
            WorkspaceCompiler(worker, workspaceManager, SemanticIndexer(WorkspaceSymbolIndex(GroovySemanticDB())))

        val result = compiler.compileWorkspace()

        assertTrue(source.toUri() in result.compiled, "the recovered AST should remain available")
        assertFalse(result.success)
        assertTrue(result.errors.any { it.uri == source.toUri() && "semantic error" in it.message })
    }

    @Test
    fun `compileWorkspace uses SEMANTIC_ANALYSIS phase for full resolution`(): Unit = runTest {
        // Create source directory structure
        val srcDir = tempDir.resolve("src")
        Files.createDirectories(srcDir)

        // Create files that require semantic analysis
        val file = srcDir.resolve("Test.groovy")
        file.writeText(
            """
            class Test {
                String name = "test"
                void method() {
                    println name  // Requires type resolution
                }
            }
            """.trimIndent(),
        )

        workspaceManager.initializeWorkspace(tempDir)

        // Compile workspace
        val result = workspaceCompiler.compileWorkspace()

        // Should compile to SEMANTIC_ANALYSIS phase
        assertTrue(result.success)
        val module = modules[file.toUri()]
        assertNotNull(module, "Should have compiled module")

        // Verify the module has resolved types (semantic analysis complete)
        val testClass = module.classes.find { it.name == "Test" }
        assertNotNull(testClass, "Should find Test class")
        val nameField = testClass.fields.find { it.name == "name" }
        assertNotNull(nameField, "Should find name field")
        assertEquals("java.lang.String", nameField.type.name, "Field type should be resolved")
    }

    @Test
    fun `compileWorkspace returns empty result for empty workspace`(): Unit = runTest {
        workspaceManager.initializeWorkspace(tempDir)

        val result = workspaceCompiler.compileWorkspace()

        assertTrue(result.success, "Empty workspace should compile successfully")
        assertTrue(result.compiled.isEmpty(), "Should have no modules")
        assertTrue(result.errors.isEmpty(), "Should have no errors")
    }

    @Test
    fun `compileWorkspace handles nested package structure`(): Unit = runTest {
        // Create source directory structure
        val srcDir = tempDir.resolve("src")
        Files.createDirectories(srcDir)

        // Create nested package structure
        val packageDir = srcDir.resolve("com/example")
        Files.createDirectories(packageDir)

        val file1 = packageDir.resolve("Class1.groovy")
        val file2 = packageDir.resolve("Class2.groovy")

        file1.writeText(
            """
            package com.example
            class Class1 { String name }
            """.trimIndent(),
        )

        file2.writeText(
            """
            package com.example
            class Class2 {
                Class1 ref  // Same package reference
            }
            """.trimIndent(),
        )

        workspaceManager.initializeWorkspace(tempDir)

        val result = workspaceCompiler.compileWorkspace()

        assertTrue(result.success)
        assertEquals(2, result.compiled.size)
    }

    @Test
    fun `refreshFromDisk persists upToDate when source set is unchanged`(): Unit = runTest {
        val srcDir = Files.createDirectories(tempDir.resolve("src"))
        val fileA = srcDir.resolve("Alpha.groovy")
        val fileB = srcDir.resolve("Beta.groovy")
        fileA.writeText("class Alpha { int v1() { 1 } }")
        fileB.writeText("class Beta { int b() { 2 } }")
        workspaceManager.initializeWorkspace(tempDir)

        val semanticParses = ConcurrentHashMap.newKeySet<URI>()
        val worker = mockk<WorkerSessionManager>()
        coEvery { worker.parse(any()) } coAnswers {
            val request = firstArg<ParseRequest>()
            if (request.compilePhase == Phases.SEMANTIC_ANALYSIS) semanticParses.add(request.uri)
            parser.parse(request)
        }
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        val compiler = WorkspaceCompiler(worker, workspaceManager, SemanticIndexer(index))

        compiler.compileWorkspace()

        // Edit A and refresh while the source set is unchanged (sameSources == true).
        fileA.writeText("class Alpha { int v2() { 2 } }")
        compiler.refreshFromDisk(listOf(fileA.toUri()))

        // Now add an unrelated file C (sameSources == false). Because A's updated snapshot was
        // persisted on the sameSources branch, only C should be compiled, not A again.
        val fileC = srcDir.resolve("Gamma.groovy")
        fileC.writeText("class Gamma { int g() { 3 } }")
        workspaceManager.applySourceChanges(created = listOf(fileC), deleted = emptyList())
        semanticParses.clear()

        compiler.refreshFromDisk(listOf(fileC.toUri()))

        assertEquals(setOf(fileC.toUri()), semanticParses.toSet())
    }

    @Test
    fun `refreshFromDisk skips re-reading unchanged stat-stamped files unless explicitly changed`(): Unit = runTest {
        val srcDir = Files.createDirectories(tempDir.resolve("src"))
        val fileA = srcDir.resolve("First.groovy")
        val fileB = srcDir.resolve("Second.groovy")
        fileA.writeText("class First { int a = 1 }")
        fileB.writeText("class Second { int x = 1 }")
        workspaceManager.initializeWorkspace(tempDir)

        val parsedUris = ConcurrentHashMap.newKeySet<URI>()
        val worker = mockk<WorkerSessionManager>()
        coEvery { worker.parse(any()) } coAnswers {
            val request = firstArg<ParseRequest>()
            parsedUris.add(request.uri)
            parser.parse(request)
        }
        val index = WorkspaceSymbolIndex(GroovySemanticDB())
        val compiler = WorkspaceCompiler(worker, workspaceManager, SemanticIndexer(index))

        compiler.compileWorkspace()

        // Overwrite B with same-size content and restore its original mtime so its stat stamp matches `known`.
        val originalTime = Files.getLastModifiedTime(fileB)
        fileB.writeText("class Second { int y = 2 }")
        Files.setLastModifiedTime(fileB, originalTime)

        // Refresh only A: B's matching stat stamp must prevent re-reading / re-parsing B.
        fileA.writeText("class First { int a = 2 }")
        parsedUris.clear()
        compiler.refreshFromDisk(listOf(fileA.toUri()))

        assertFalse(fileB.toUri() in parsedUris, "Unchanged stat-stamped file should not be re-parsed")

        // Explicitly refreshing B bypasses the stat-stamp cache and recompiles B with the new field `y`.
        parsedUris.clear()
        compiler.refreshFromDisk(listOf(fileB.toUri()))

        assertTrue(fileB.toUri() in parsedUris, "Explicitly changed file must bypass stat-stamp cache")
        val docB = assertNotNull(index.getDocument(fileB.toUri()))
        assertTrue(docB.symbols.any { it.name == "y" }, "Updated symbol 'y' should be published for B")
    }
}
