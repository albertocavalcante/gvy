// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.documentation.Documentation
import com.github.albertocavalcante.gvy.gls.providers.hover.model.CrossFileSourceReader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.DeclarationLookupDescriptor
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.sources.SourceNavigator
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import kotlinx.coroutines.test.runTest
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HoverDocsPipelineTest {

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
    fun `override method inherits superclass doc with provenance`(): Unit = runTest {
        val (compilation, documents, provider) = createHoverSetup()
        val code = """
            class BaseProcessor {
                /**
                 * Executes the processing pipeline.
                 *
                 * @param payload incoming bytes
                 * @return processed status code
                 */
                int execute(String payload) { 0 }
            }

            class CustomProcessor extends BaseProcessor {
                @Override
                int execute(String payload) { 1 }
            }
        """.trimIndent()
        val uri = URI.create("file:///override-superclass.groovy")
        documents.put(uri, code)
        compilation.compile(uri, code)

        val hover = assertNotNull(provider.provideHover(uri.toString(), Position(12, 10)))
        val content = hover.contents.right.value

        assertTrue(content.contains("Executes the processing pipeline."), content)
        assertTrue(content.contains("incoming bytes"), content)
        assertTrue(content.contains("processed status code"), content)
        assertTrue(content.contains("**Inherited from:** `BaseProcessor.execute()`"), content)
    }

    @Test
    fun `override method inherits documentation from interface and Groovy trait`(): Unit = runTest {
        val (compilation, documents, provider) = createHoverSetup()
        val code = """
            interface Auditable {
                /**
                 * Emits an audit event for the current action.
                 */
                void audit(String action)
            }

            trait Loggable {
                /// Writes a diagnostic log entry.
                void logEntry(String message) {}
            }

            class ServiceImpl implements Auditable, Loggable {
                @Override
                void audit(String action) {}

                @Override
                void logEntry(String message) {}
            }
        """.trimIndent()
        val uri = URI.create("file:///override-interface-trait.groovy")
        documents.put(uri, code)
        compilation.compile(uri, code)

        val ifaceHover = assertNotNull(provider.provideHover(uri.toString(), Position(14, 11)))
        val ifaceContent = ifaceHover.contents.right.value
        assertTrue(ifaceContent.contains("Emits an audit event"), ifaceContent)
        assertTrue(ifaceContent.contains("`Auditable.audit()`"), ifaceContent)

        val traitHover = assertNotNull(provider.provideHover(uri.toString(), Position(17, 11)))
        val traitContent = traitHover.contents.right.value
        assertTrue(traitContent.contains("Writes a diagnostic log entry."), traitContent)
        assertTrue(traitContent.contains("`Loggable.logEntry()`"), traitContent)
    }

    @Test
    fun `expands inheritDoc inline in description, param, return, and throws across multi-level hierarchy`(): Unit =
        runTest {
            val (compilation, documents, provider) = createHoverSetup()
            val code = """
                class GrandParent {
                    /**
                     * Validates input payloads before storage.
                     *
                     * @param input raw user input
                     * @return normalized payload
                     * @throws IllegalArgumentException if payload is malformed
                     */
                    String validate(String input) { input }
                }

                class Parent extends GrandParent {
                    @Override
                    String validate(String input) { input.trim() }
                }

                class Child extends Parent {
                    /**
                     * {@inheritDoc} Also enforces strict UTF-8 length caps.
                     *
                     * @param input {@inheritDoc} (non-null)
                     * @return {@inheritDoc}
                     * @throws IllegalArgumentException {@inheritDoc}
                     */
                    @Override
                    String validate(String input) { input }
                }
            """.trimIndent()
            val uri = URI.create("file:///inheritdoc-multilevel.groovy")
            documents.put(uri, code)
            compilation.compile(uri, code)

            val hover = assertNotNull(provider.provideHover(uri.toString(), Position(25, 13)))
            val content = hover.contents.right.value

            val occurrences = Regex("Validates input payloads before storage\\.").findAll(content).count()
            assertEquals(1, occurrences, "Inherited summary must not be duplicated:\n$content")
            assertTrue(content.contains("Also enforces strict UTF-8 length caps."), content)
            assertTrue(content.contains("raw user input (non-null)"), content)
            assertTrue(content.contains("normalized payload"), content)
            assertTrue(content.contains("if payload is malformed"), content)
            assertFalse(content.contains("inheritDoc"), "Must never leak inheritDoc token:\n$content")
        }

    @Test
    fun `inheritDoc in prose inherits missing param, return, and throws without duplicating prose`(): Unit = runTest {
        val (compilation, documents, provider) = createHoverSetup()
        val code = """
            class BaseRepo {
                /**
                 * Loads a record by id.
                 *
                 * @param id primary key
                 * @return loaded entity
                 * @throws IllegalStateException when closed
                 */
                String load(String id) { id }
            }

            class CachedRepo extends BaseRepo {
                /**
                 * {@inheritDoc}
                 */
                @Override
                String load(String id) { id }
            }
        """.trimIndent()
        val uri = URI.create("file:///inheritdoc-missing-sections.groovy")
        documents.put(uri, code)
        compilation.compile(uri, code)

        val hover = assertNotNull(provider.provideHover(uri.toString(), Position(16, 13)))
        val content = hover.contents.right.value

        assertEquals(1, Regex("Loads a record by id\\.").findAll(content).count(), content)
        assertTrue(content.contains("primary key"), content)
        assertTrue(content.contains("loaded entity"), content)
        assertTrue(content.contains("when closed"), content)
    }

    @Test
    fun `does not inherit documentation from private, cross-package, dynamic, or mismatched methods`(): Unit = runTest {
        val (compilation, documents, provider) = createHoverSetup()
        val code = """
            class BaseWorker {
                /** Public documented baseline method. */
                void inherited() {}

                /** Private secret helper doc. */
                private void secret() {}

                /** Processes an integer code. */
                void process(int code) {}

                /** Dynamic def parameter doc. */
                void dyn(def value) {}
            }

            class SubWorker extends BaseWorker {
                @Override
                void inherited() {}

                void secret() {}

                void process(String name) {}

                void dyn(String text) {}
            }
        """.trimIndent()
        val uri = URI.create("file:///no-false-inheritance.groovy")
        documents.put(uri, code)
        compilation.compile(uri, code)

        // Positive control: public superclass method DOES inherit
        val inheritedHover = assertNotNull(provider.provideHover(uri.toString(), Position(16, 10)))
        assertTrue(inheritedHover.contents.right.value.contains("Public documented baseline method."))

        val secretHover = assertNotNull(provider.provideHover(uri.toString(), Position(18, 10)))
        assertFalse(secretHover.contents.right.value.contains("Private secret"), secretHover.contents.right.value)

        val processHover = assertNotNull(provider.provideHover(uri.toString(), Position(20, 10)))
        assertFalse(processHover.contents.right.value.contains("integer code"), processHover.contents.right.value)

        val dynHover = assertNotNull(provider.provideHover(uri.toString(), Position(22, 10)))
        assertFalse(dynHover.contents.right.value.contains("Dynamic def parameter"), dynHover.contents.right.value)

        // Package-private method across package boundary must not match
        val pkgBase = ClassNode("pkg.a.Base", 0, ClassHelper.OBJECT_TYPE)
        pkgBase.addMethod(
            MethodNode("pkgHelper", 0, ClassHelper.VOID_TYPE, Parameter.EMPTY_ARRAY, null, BlockStatement()),
        )
        val pkgSub = ClassNode("pkg.b.Sub", 0, pkgBase)
        val subMethod =
            MethodNode("pkgHelper", 0, ClassHelper.VOID_TYPE, Parameter.EMPTY_ARRAY, null, BlockStatement())
        pkgSub.addMethod(subMethod)
        assertTrue(overriddenMethodCandidates(subMethod).isEmpty(), "Cross-package package-private must not match")
    }

    @Test
    fun `unresolvable inheritDoc never renders literal inheritDoc or backtick placeholder`(): Unit = runTest {
        val (compilation, documents, provider) = createHoverSetup()
        val code = """
            class Standalone {
                /**
                 * Standalone method. {@inheritDoc}
                 *
                 * @param x {@inheritDoc}
                 * @return {@inheritDoc}
                 */
                String compute(String x) { x }
            }
        """.trimIndent()
        val uri = URI.create("file:///inheritdoc-unresolvable.groovy")
        documents.put(uri, code)
        compilation.compile(uri, code)

        val hover = assertNotNull(provider.provideHover(uri.toString(), Position(7, 13)))
        val content = hover.contents.right.value

        assertTrue(content.contains("Standalone method."), content)
        assertFalse(content.contains("`inheritDoc`"), content)
        assertFalse(content.contains("{@inheritDoc}"), content)
    }

    @Test
    fun `overriddenMethodCandidates terminates safely on cycles and enforces max depth 8`() {
        val nodeA = ClassNode("pkg.A", 0, null)
        val nodeB = ClassNode("pkg.B", 0, nodeA)
        nodeA.superClass = nodeB // Cycle: A -> B -> A

        val methodA = MethodNode("ping", 0, ClassHelper.VOID_TYPE, emptyArray(), null, BlockStatement())
        val methodB = MethodNode("ping", 0, ClassHelper.VOID_TYPE, emptyArray(), null, BlockStatement())
        nodeA.addMethod(methodA)
        nodeB.addMethod(methodB)

        val cyclicCandidates = overriddenMethodCandidates(methodA)
        assertEquals(listOf("pkg.B"), cyclicCandidates.map { it.owner.name })

        // Build a 12-level chain: Level12 -> Level11 -> ... -> Level0
        var parent: ClassNode? = null
        val chain = mutableListOf<ClassNode>()
        for (level in 0..12) {
            val cls = ClassNode("pkg.Level$level", 0, parent)
            cls.addMethod(MethodNode("run", 0, ClassHelper.VOID_TYPE, emptyArray(), null, BlockStatement()))
            chain += cls
            parent = cls
        }
        val leafMethod = chain.last().getDeclaredMethods("run").single()
        val bounded = overriddenMethodCandidates(leafMethod)
        assertEquals(8, bounded.size, "Traversal must stop at max depth 8")
        assertEquals("pkg.Level11", bounded.first().owner.name)
        assertEquals("pkg.Level4", bounded.last().owner.name)
    }

    @Test
    fun `cross-file workspace Groovydoc reads open buffer first and falls back to UTF-8 disk file`(): Unit = runTest {
        val (srcRoot, helperFile, callerFile) = writeCrossFileFixture()
        val documents = DocumentProvider()
        val compilation = GroovyCompilationService(documentProvider = documents)
        compilation.updateWorkspaceModel(tempDir, emptyList(), listOf(srcRoot))

        val callerUri = callerFile.toUri()
        val helperUri = helperFile.toUri()
        val callerCode = Files.readString(callerFile, Charsets.UTF_8)
        documents.put(callerUri, callerCode)
        compilation.compile(callerUri, callerCode)
        val provider = compilation.createHoverProvider()

        // 1. Helper.groovy is NOT open in DocumentProvider -> reads disk file with /// (not attached by groovyc!)
        val diskClassHover = assertNotNull(provider.provideHover(callerUri.toString(), Position(2, 20)))
        assertTrue(diskClassHover.contents.right.value.contains("Disk-only triple-slash doc for Helper."))

        val diskMethodHover = assertNotNull(provider.provideHover(callerUri.toString(), Position(4, 12)))
        assertTrue(diskMethodHover.contents.right.value.contains("Disk-only triple-slash doc for greet."))

        // 2. Open Helper.groovy in DocumentProvider with UNSAVED Groovydoc edits (without writing to disk!)
        val unsavedBufferV2 = """
            /// Live unsaved buffer doc for Helper!
            /// Extra line shifting declarations down.
            class Helper {
                /// Live unsaved buffer doc for greet!
                String greet(String target) { "Hi " + target }
            }
        """.trimIndent()
        documents.put(helperUri, unsavedBufferV2)

        val liveClassHover = assertNotNull(provider.provideHover(callerUri.toString(), Position(2, 20)))
        assertTrue(
            liveClassHover.contents.right.value.contains("Live unsaved buffer doc for Helper!"),
            liveClassHover.contents.right.value,
        )

        val liveMethodHover = assertNotNull(provider.provideHover(callerUri.toString(), Position(4, 12)))
        assertTrue(
            liveMethodHover.contents.right.value.contains("Live unsaved buffer doc for greet!"),
            liveMethodHover.contents.right.value,
        )

        // 3. Delete the doc comment in the live open buffer -> stale docs must disappear immediately
        documents.put(helperUri, "class Helper {\n    String greet(String target) { target }\n}")
        val clearedHover = assertNotNull(provider.provideHover(callerUri.toString(), Position(4, 12)))
        assertFalse(clearedHover.contents.right.value.contains("Live unsaved buffer doc"))
        assertFalse(clearedHover.contents.right.value.contains("Disk-only triple-slash doc"))
    }

    private fun writeCrossFileFixture(): Triple<Path, Path, Path> {
        val srcRoot = tempDir.resolve("src")
        Files.createDirectories(srcRoot)
        val helperFile = srcRoot.resolve("Helper.groovy")
        val callerFile = srcRoot.resolve("Caller.groovy")
        // Use /// comments which groovyc does NOT attach to ASTNode.groovydoc, proving disk fallback executes.
        Files.writeString(
            helperFile,
            """
            /// Disk-only triple-slash doc for Helper.
            class Helper {
                /// Disk-only triple-slash doc for greet.
                String greet(String target) { "Hi " + target }
            }
            """.trimIndent(),
            Charsets.UTF_8,
        )
        Files.writeString(
            callerFile,
            """
            class Caller {
                void run() {
                    def cls = Helper
                    Helper h = new Helper()
                    h.greet("world")
                }
            }
            """.trimIndent(),
            Charsets.UTF_8,
        )
        return Triple(srcRoot, helperFile, callerFile)
    }

    @Test
    fun `hovering a parameter usage inside method body shows enclosing method param documentation`(): Unit = runTest {
        val (compilation, documents, provider) = createHoverSetup()
        val code = """
            class BaseFormatter {
                /**
                 * Formats an account identifier.
                 *
                 * @param accountId the unique <b>billing</b> account identifier
                 */
                String format(String accountId) {
                    return accountId.trim()
                }
            }

            class StrictFormatter extends BaseFormatter {
                @Override
                String format(String accountId) {
                    return accountId.toUpperCase()
                }
            }
        """.trimIndent()
        val uri = URI.create("file:///param-usage-hover.groovy")
        documents.put(uri, code)
        compilation.compile(uri, code)

        // Hover on `accountId` usage on line 7 (`return accountId.trim()`)
        val directParamHover = assertNotNull(provider.provideHover(uri.toString(), Position(7, 17)))
        val directContent = directParamHover.contents.right.value
        assertTrue(
            directContent.contains("the unique **billing** account identifier"),
            "Expected @param doc on parameter usage:\n$directContent",
        )

        // Hover on `accountId` usage inside overridden method on line 14 (`return accountId.toUpperCase()`)
        val inheritedParamHover = assertNotNull(provider.provideHover(uri.toString(), Position(14, 17)))
        val inheritedContent = inheritedParamHover.contents.right.value
        assertTrue(
            inheritedContent.contains("the unique **billing** account identifier"),
            "Expected inherited @param doc on parameter usage:\n$inheritedContent",
        )
    }

    @Test
    fun `constructor and outer param docs work while closure, catch, and local vars do not leak`(): Unit = runTest {
        val (compilation, documents, provider) = createHoverSetup()
        val code = """
                class ShadowSample {
                    /**
                     * Creates sample.
                     * @param label display label for sample
                     */
                    ShadowSample(String label) {
                        println label
                    }

                    /**
                     * Handles an item.
                     * @param item outer method item doc
                     */
                    void handle(String item) {
                        println item.trim()
                        def closure = { Integer other -> other.intValue() }
                        try {
                            closure(1)
                        } catch (Exception err) {
                            println err.message
                        }
                        def localCopy = item
                        println localCopy
                    }
                }
        """.trimIndent()
        val uri = URI.create("file:///param-shadowing.groovy")
        documents.put(uri, code)
        val result = compilation.compile(uri, code)
        assertTrue(result.isSuccess, "Fixture must compile cleanly: ${result.diagnostics}")

        // Positive: constructor parameter usage on line 6 (`println label`)
        val ctorParamHover = assertNotNull(provider.provideHover(uri.toString(), Position(6, 17)))
        assertTrue(ctorParamHover.contents.right.value.contains("display label for sample"))

        // Positive: outer method parameter usage on line 14 (`println item.trim()`)
        val outerParamHover = assertNotNull(provider.provideHover(uri.toString(), Position(14, 17)))
        assertTrue(outerParamHover.contents.right.value.contains("outer method item doc"))

        // Negative: closure parameter usage on line 15 (`other.intValue()`)
        val closureParamHover = assertNotNull(provider.provideHover(uri.toString(), Position(15, 42)))
        assertFalse(closureParamHover.contents.right.value.contains("outer method item doc"))

        // Negative: catch parameter usage on line 19 (`println err.message`)
        val catchParamHover = assertNotNull(provider.provideHover(uri.toString(), Position(19, 17)))
        assertFalse(catchParamHover.contents.right.value.contains("outer method item doc"))

        // Negative: local variable usage on line 22 (`println localCopy`)
        val localVarHover = assertNotNull(provider.provideHover(uri.toString(), Position(22, 17)))
        assertFalse(localVarHover.contents.right.value.contains("outer method item doc"))
    }

    @Test
    fun `CrossFileSourceReader fails closed without roots, rejects symlinks, and enforces confinement`(): Unit =
        runTest {
            val allowedRoot = tempDir.resolve("workspace")
            val outsideRoot = tempDir.resolve("outside")
            Files.createDirectories(allowedRoot)
            Files.createDirectories(outsideRoot)

            val secretFile = outsideRoot.resolve("Secret.groovy")
            Files.writeString(secretFile, "/** Outside secret. */\nclass Secret {}", Charsets.UTF_8)
            val insideFile = allowedRoot.resolve("Inside.groovy")
            Files.writeString(insideFile, "/** Inside doc. */\nclass Inside {}", Charsets.UTF_8)

            val documents = DocumentProvider()
            // Fail closed on disk reads when allowedRoots is empty
            assertNull(
                CrossFileSourceReader.read(insideFile.toUri().toString(), documents, emptyList()),
                "Disk fallback must fail closed when allowedRoots is empty",
            )
            // Open buffer still works even without workspace roots
            documents.put(insideFile.toUri(), "/// Open buffer doc.\nclass Inside {}")
            assertNotNull(CrossFileSourceReader.read(insideFile.toUri().toString(), documents, emptyList()))
            documents.remove(insideFile.toUri())

            assertNull(CrossFileSourceReader.read(secretFile.toUri().toString(), documents, listOf(allowedRoot)))

            val symlinkFile = allowedRoot.resolve("Linked.groovy")
            val symlinkCreated = try {
                Files.createSymbolicLink(symlinkFile, secretFile)
                true
            } catch (_: UnsupportedOperationException) {
                false
            } catch (_: IOException) {
                false
            }
            Assumptions.assumeTrue(symlinkCreated, "Platform does not permit creating symlinks")
            assertNull(CrossFileSourceReader.read(symlinkFile.toUri().toString(), documents, listOf(allowedRoot)))
        }

    @Test
    fun `CrossFileSourceReader matches shifted methods by enclosing class, JVM arrays, and declines ambiguity`() {
        val multiClassBuffer = """
            class Alpha {
                /** Alpha greet doc. */
                String greet(int[] values) { "" }
            }
            class Beta {
                /** Beta greet doc. */
                String greet(int[] values) { "" }
            }
        """.trimIndent()
        val betaOnly = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = multiClassBuffer,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "greet",
                isType = false,
                isMethod = true,
                parameterCount = 1,
                parameterTypes = listOf("[I"),
                enclosingClassName = "Beta",
            ),
        )
        assertEquals("Beta greet doc", betaOnly.summary)

        val ambiguousWithoutOwner = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = multiClassBuffer,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "greet",
                isType = false,
                isMethod = true,
                parameterCount = 1,
                parameterTypes = listOf("[I"),
            ),
        )
        assertTrue(ambiguousWithoutOwner.isEmpty(), "Ambiguous shifted matches must be declined")
    }

    @Test
    fun `remaps inherited param names positionally and rejects Object or same-simple-name non-overrides`(): Unit =
        runTest {
            val (compilation, documents, provider) = createHoverSetup()
            val code = """
                class BaseService {
                    /**
                     * Loads a record by id.
                     * @param id the primary record identifier
                     */
                    String load(String id) { id }

                    /** Accepts any object. */
                    void accept(Object value) {}

                    /** Handles util date. */
                    void handle(java.util.Date d) {}
                }

                class ChildService extends BaseService {
                    @Override
                    String load(String key) {
                        return key.trim()
                    }

                    void accept(String text) {}

                    void handle(java.sql.Date d) {}
                }
            """.trimIndent()
            val uri = URI.create("file:///param-remap-override.groovy")
            documents.put(uri, code)
            compilation.compile(uri, code)

            // Inherited @param id is remapped to child's parameter name `key` on method hover & usage hover
            val methodHover = assertNotNull(provider.provideHover(uri.toString(), Position(16, 13)))
            val methodText = methodHover.contents.right.value
            assertTrue(methodText.contains("`key`"), methodText)
            assertTrue(methodText.contains("the primary record identifier"), methodText)

            val paramUsageHover = assertNotNull(provider.provideHover(uri.toString(), Position(17, 17)))
            assertTrue(paramUsageHover.contents.right.value.contains("the primary record identifier"))

            // Base.accept(Object) must NOT match Child.accept(String); util.Date must NOT match sql.Date
            val acceptHover = assertNotNull(provider.provideHover(uri.toString(), Position(20, 11)))
            assertFalse(acceptHover.contents.right.value.contains("Accepts any object"))

            val handleHover = assertNotNull(provider.provideHover(uri.toString(), Position(22, 11)))
            assertFalse(handleHover.contents.right.value.contains("Handles util date"))
        }

    @Test
    fun `shortest-depth interface BFS reaches ancestor even when deeper superclass also references it`() {
        val rootIface = ClassNode("com.example.RootIface", 0, ClassHelper.OBJECT_TYPE).apply {
            addMethod(MethodNode("ping", 0, ClassHelper.VOID_TYPE, Parameter.EMPTY_ARRAY, null, BlockStatement()))
        }
        val midIface = ClassNode("com.example.MidIface", 0, ClassHelper.OBJECT_TYPE).apply {
            interfaces = arrayOf(rootIface)
        }
        val directIface = ClassNode("com.example.DirectIface", 0, ClassHelper.OBJECT_TYPE).apply {
            interfaces = arrayOf(midIface)
        }

        // Build a 7-level superclass chain whose top class references midIface at depth 8 (would shadow depth 2)
        var superChain = ClassNode("com.example.Super7", 0, ClassHelper.OBJECT_TYPE).apply {
            interfaces = arrayOf(midIface)
        }
        for (level in 6 downTo 1) {
            superChain = ClassNode("com.example.Super$level", 0, superChain)
        }
        val leaf = ClassNode("com.example.Leaf", 0, superChain).apply {
            interfaces = arrayOf(directIface)
        }
        val leafMethod = MethodNode("ping", 0, ClassHelper.VOID_TYPE, Parameter.EMPTY_ARRAY, null, BlockStatement())
        leaf.addMethod(leafMethod)

        val candidates = overriddenMethodCandidates(leafMethod, maxDepth = 8)
        assertTrue(
            candidates.any { it.owner.name == "com.example.RootIface" },
            "Expected RootIface at shortest depth 3 to be reached, got: ${candidates.map { it.owner.name }}",
        )
    }

    @Test
    fun `named-argument constructor skips positional lookup and GDK metadata preserves qualified owner`(): Unit =
        runTest {
            val documents = DocumentProvider()
            val compilation = GroovyCompilationService(documentProvider = documents)
            try {
                val semantics = GroovySemantics(compilation.classpathService.getTypeLookup())
                val resolver = MethodCallMetadataResolver(
                    compilation.classpathService,
                    compilation.gdkProvider,
                    semantics,
                )
                val generator = HoverContentGenerator(semantics, resolver)
                val recordedCtors = mutableListOf<Pair<String, Int?>>()
                val recordingNavigator = object : SourceNavigator {
                    override suspend fun navigateToSource(
                        classpathUri: URI,
                        className: String,
                    ): SourceNavigator.SourceResult =
                        SourceNavigator.SourceResult.BinaryOnly(classpathUri, className, "x")

                    override suspend fun navigateToMethodSource(
                        classpathUri: URI,
                        className: String,
                        methodName: String,
                    ): SourceNavigator.SourceResult =
                        SourceNavigator.SourceResult.BinaryOnly(classpathUri, className, "x")

                    override suspend fun navigateToConstructorSource(
                        classpathUri: URI,
                        className: String,
                        parameterCount: Int?,
                        parameterTypes: List<String>?,
                    ): SourceNavigator.SourceResult {
                        recordedCtors += className to parameterCount
                        return SourceNavigator.SourceResult.SourceLocation(
                            URI.create("file:///Ctor.java"),
                            className,
                            1,
                            Documentation(summary = "Ctor doc for $className($parameterCount)"),
                        )
                    }
                }
                val provider = HoverProvider(compilation, documents, generator, recordingNavigator)
                val code = """
                    import java.util.HashMap
                    import java.util.Random

                    def r = new Random(seed: 1L)
                    def m = new HashMap([a: 1])
                """.trimIndent()
                val uri = URI.create("file:///named-ctor.groovy")
                documents.put(uri, code)
                compilation.compile(uri, code)

                val namedHover = assertNotNull(provider.provideHover(uri.toString(), Position(3, 14)))
                assertFalse(namedHover.contents.right.value.contains("Ctor doc for java.util.Random"))

                val mapCtorHover = assertNotNull(provider.provideHover(uri.toString(), Position(4, 14)))
                assertTrue(mapCtorHover.contents.right.value.contains("Ctor doc for java.util.HashMap(1)"))
                assertEquals(listOf<Pair<String, Int?>>("java.util.HashMap" to 1), recordedCtors)

                val gdkEach = compilation.gdkProvider.getQualifiedMethodsForType("java.util.ArrayList")
                    .firstOrNull { it.display.name == "each" }
                assertNotNull(gdkEach, "Expected GDK each method on ArrayList")
                assertTrue(gdkEach.display.qualifiedOriginClass.contains('.'))
                assertTrue(
                    gdkEach.selfType != "java.util.ArrayList",
                    "Expected declared self type, got ${gdkEach.selfType}",
                )
            } finally {
                compilation.shutdown()
            }
        }
}
