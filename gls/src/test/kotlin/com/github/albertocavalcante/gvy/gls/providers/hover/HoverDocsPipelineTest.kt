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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
    fun `does not inherit documentation from private superclass methods or mismatched overload types`(): Unit =
        runTest {
            val (compilation, documents, provider) = createHoverSetup()
            val code = """
            class BaseWorker {
                /** Private secret helper doc. */
                private void secret() {}

                /** Processes an integer code. */
                void process(int code) {}
            }

            class SubWorker extends BaseWorker {
                void secret() {}

                void process(String name) {}
            }
            """.trimIndent()
            val uri = URI.create("file:///no-false-inheritance.groovy")
            documents.put(uri, code)
            compilation.compile(uri, code)

            val secretHover = assertNotNull(provider.provideHover(uri.toString(), Position(9, 10)))
            assertFalse(secretHover.contents.right.value.contains("Private secret"), secretHover.contents.right.value)

            val processHover = assertNotNull(provider.provideHover(uri.toString(), Position(11, 10)))
            assertFalse(processHover.contents.right.value.contains("integer code"), processHover.contents.right.value)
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

        // 1. Helper.groovy is NOT open in DocumentProvider -> reads disk file in UTF-8
        val diskClassHover = assertNotNull(provider.provideHover(callerUri.toString(), Position(2, 20)))
        assertTrue(diskClassHover.contents.right.value.contains("Disk version of Helper class."))

        val diskMethodHover = assertNotNull(provider.provideHover(callerUri.toString(), Position(4, 12)))
        assertTrue(diskMethodHover.contents.right.value.contains("Disk version of greet method."))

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
    }

    private fun writeCrossFileFixture(): Triple<Path, Path, Path> {
        val srcRoot = tempDir.resolve("src")
        Files.createDirectories(srcRoot)
        val helperFile = srcRoot.resolve("Helper.groovy")
        val callerFile = srcRoot.resolve("Caller.groovy")
        Files.writeString(
            helperFile,
            """
            /**
             * Disk version of Helper class.
             */
            class Helper {
                /**
                 * Disk version of greet method.
                 */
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
    fun `constructor param doc works while closure, catch, and local shadowing do not leak outer param doc`(): Unit =
        runTest {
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
                        def closure = { Integer item -> item.intValue() }
                        try {
                            closure(1)
                        } catch (Exception item) {
                            println item.message
                        }
                    }
                }
            """.trimIndent()
            val uri = URI.create("file:///param-shadowing.groovy")
            documents.put(uri, code)
            compilation.compile(uri, code)

            // Constructor parameter usage on line 6 (`println label`)
            val ctorParamHover = assertNotNull(provider.provideHover(uri.toString(), Position(6, 17)))
            assertTrue(ctorParamHover.contents.right.value.contains("display label for sample"))

            // Closure parameter usage on line 14 (`item.intValue()`) must NOT leak outer @param doc
            val closureParamHover = assertNotNull(provider.provideHover(uri.toString(), Position(14, 41)))
            assertFalse(
                closureParamHover.contents.right.value.contains("outer method item doc"),
                closureParamHover.contents.right.value,
            )

            // Catch parameter usage on line 18 (`println item.message`) must NOT leak outer @param doc
            val catchParamHover = assertNotNull(provider.provideHover(uri.toString(), Position(18, 21)))
            assertFalse(
                catchParamHover.contents.right.value.contains("outer method item doc"),
                catchParamHover.contents.right.value,
            )
        }

    @Test
    fun `CrossFileSourceReader rejects symlinks, enforces root confinement, and skips deleted declarations`(): Unit =
        runTest {
            val allowedRoot = tempDir.resolve("workspace")
            val outsideRoot = tempDir.resolve("outside")
            Files.createDirectories(allowedRoot)
            Files.createDirectories(outsideRoot)

            val secretFile = outsideRoot.resolve("Secret.groovy")
            Files.writeString(secretFile, "/** Outside secret. */\nclass Secret {}", Charsets.UTF_8)
            val symlinkFile = allowedRoot.resolve("Linked.groovy")
            Files.createSymbolicLink(symlinkFile, secretFile)

            val documents = DocumentProvider()
            assertEquals(
                null,
                CrossFileSourceReader.read(secretFile.toUri().toString(), documents, listOf(allowedRoot)),
                "Files outside allowed workspace roots must be rejected",
            )
            assertEquals(
                null,
                CrossFileSourceReader.read(symlinkFile.toUri().toString(), documents, listOf(allowedRoot)),
                "Symlinked files must be rejected by NOFOLLOW_LINKS",
            )

            // Renamed/deleted declaration must return EMPTY instead of reading stale comment at old line
            val editedBuffer = """
                /** Unrelated doc on line 1. */
                void otherMethod() {
                    obj.oldMethod("call site")
                }
            """.trimIndent()
            val extracted = CrossFileSourceReader.extractAtLineOrShifted(
                sourceText = editedBuffer,
                lineNumber = 2,
                columnNumber = 1,
                descriptor = DeclarationLookupDescriptor("oldMethod", isType = false, isMethod = true),
            )
            assertTrue(extracted.isEmpty(), "Expected EMPTY when declaration was removed, got: $extracted")

            // Shifted overload must match by parameter count/type rather than hijacking an earlier overload
            val overloadedBuffer = """
                /** Numeric overload doc. */
                String greet(int count) { count.toString() }

                // inserted comment shifting lines

                /** String overload doc. */
                String greet(String name) { name }
            """.trimIndent()
            val shifted = CrossFileSourceReader.extractAtLineOrShifted(
                sourceText = overloadedBuffer,
                lineNumber = 4,
                columnNumber = 1,
                descriptor = DeclarationLookupDescriptor(
                    simpleName = "greet",
                    isType = false,
                    isMethod = true,
                    parameterCount = 1,
                    parameterTypes = listOf("String"),
                ),
            )
            assertEquals("String overload doc", shifted.summary)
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
                var ctorLookupCalled = false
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
                        ctorLookupCalled = true
                        return SourceNavigator.SourceResult.SourceLocation(
                            URI.create("file:///Random.java"),
                            className,
                            1,
                            Documentation(summary = "WRONG positional Random(long) doc"),
                        )
                    }
                }
                val provider = HoverProvider(compilation, documents, generator, recordingNavigator)
                val code = """
                    import java.util.Random

                    def r = new Random(seed: 1L)
                """.trimIndent()
                val uri = URI.create("file:///named-ctor.groovy")
                documents.put(uri, code)
                compilation.compile(uri, code)

                val ctorHover = assertNotNull(provider.provideHover(uri.toString(), Position(2, 14)))
                assertFalse(ctorLookupCalled, "Named-argument constructor must not trigger positional source lookup")
                assertFalse(ctorHover.contents.right.value.contains("WRONG positional"))

                val gdkEach = compilation.gdkProvider.getMethodsForType("java.util.List")
                    .firstOrNull { it.name == "each" }
                assertNotNull(gdkEach, "Expected GDK each method on List")
                assertTrue(
                    gdkEach.qualifiedOriginClass.contains('.'),
                    "Expected FQN origin class, got: ${gdkEach.qualifiedOriginClass}",
                )
            } finally {
                compilation.shutdown()
            }
        }
}
