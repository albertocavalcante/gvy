// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserPosition
import com.github.albertocavalcante.nativeapi.ParserRange
import com.github.albertocavalcante.nativeapi.ParserSeverity
import groovy.lang.GroovyClassLoader
import groovy.lang.GroovyShell
import groovy.transform.AnnotationCollector
import groovy.transform.AnnotationCollectorMode
import groovy.transform.EqualsAndHashCode
import groovy.transform.ToString
import groovy.transform.TupleConstructor
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile
import org.codehaus.groovy.ast.decompiled.DecompiledClassNode
import org.codehaus.groovy.control.ClassNodeResolver
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.transform.AnnotationCollectorTransform
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.reflect.Proxy
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An annotation collector that arrives precompiled in a jar makes the compiler act on the jar's behalf when a use of
 * it is expanded: it loads the data class (`serializeClass`, or the collector itself) through the compile class
 * loader, which sees project jars, and invokes its static `value()`; it adds every annotation listed in `value`,
 * `@ASTTest` included; and it loads and constructs the class named by `processor`. Analysis must do none of that for
 * a project's collector. The probes below only write a marker file named by a system property, or record their
 * initialisation; the control proves the scenario can run them.
 *
 * A collector the server's own Groovy ships keeps expanding, declared as the server's copy declares it.
 */
class PrecompiledCollectorPolicyTest {
    @TempDir
    lateinit var tempDir: Path

    @AfterEach
    fun clearProperty() {
        System.clearProperty(MARKER_PROPERTY)
    }

    private fun groovyJar(): Path =
        Path.of(Class.forName("groovy.lang.Closure").protectionDomain.codeSource.location.toURI())

    /** A jar with the Java-compiled collectors of [JAVA_SOURCES] and the Groovy-compiled ones of [GROOVY_SOURCES]. */
    private fun collectorJar(): Path {
        val classes = Files.createDirectories(tempDir.resolve("classes"))
        val sources = Files.createDirectories(tempDir.resolve("java").resolve("probe"))
        JAVA_SOURCES.forEach { (name, text) -> sources.resolve("$name.java").writeText(text) }
        val arguments = listOf("-proc:none", "-cp", groovyJar().toString(), "-d", classes.toString()) +
            JAVA_SOURCES.keys.map { sources.resolve("$it.java").toString() }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *arguments.toTypedArray()))
        val config = CompilerConfiguration().apply { targetDirectory = classes.toFile() }
        CompilationUnit(config).apply {
            GROOVY_SOURCES.forEach { (name, text) -> addSource("$name.groovy", text) }
            compile()
        }
        val jar = tempDir.resolve("collectors.jar")
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            Files.walk(classes).use { files ->
                files.filter { Files.isRegularFile(it) }.forEach { file ->
                    out.putNextEntry(JarEntry(classes.relativize(file).joinToString("/")))
                    out.write(Files.readAllBytes(file))
                    out.closeEntry()
                }
            }
        }
        return jar
    }

    private fun parse(
        source: String,
        phase: Int,
        classpath: List<Path>,
        facade: GroovyParserFacade = GroovyParserFacade(),
        customise: (ParseRequest) -> ParseRequest = { it },
    ): ParseResult = facade.parse(
        customise(
            ParseRequest(
                uri = URI.create("file:///A.groovy"),
                content = source,
                classpath = classpath,
                compilePhase = phase,
            ),
        ),
    )

    private fun errorsOf(result: ParseResult): List<String> =
        result.diagnostics.filter { it.severity == ParserSeverity.ERROR }.map { it.message }

    private fun methodsOfA(result: ParseResult): Set<String> =
        result.ast!!.classes.first { it.name == "A" }.methods.mapTo(HashSet()) { it.name }

    /** Names of the classes the JVM defined while [action] ran. */
    private fun classesDefinedDuring(action: () -> Unit): List<String> {
        val file = Files.createTempFile(tempDir, "defined", ".jfr")
        Recording().use { recording ->
            recording.enable("jdk.ClassDefine")
            recording.start()
            action()
            recording.stop()
            recording.dump(file)
        }
        return RecordingFile.readAllEvents(file).mapNotNull { it.getClass("definedClass")?.name }
    }

    @Test
    fun `control - a plain compile that sees the jar does run the collector's code`() {
        val jar = collectorJar()
        val ran = mutableListOf<String>()
        for ((name, use) in listOf("data class" to DATA_COLLECTOR_USE, "collected @ASTTest" to GROOVY_AST_TEST_USE)) {
            val marker = tempDir.resolve("control-marker-${ran.size}")
            System.setProperty(MARKER_PROPERTY, marker.toString())
            val loader = GroovyClassLoader(GroovyClassLoader::class.java.classLoader)
            loader.addClasspath(jar.toString())

            val failure = runCatching { GroovyShell(loader).evaluate(use) }.exceptionOrNull()

            assertTrue(marker.exists(), "control: the scenario must be able to run the $name ($failure)")
            ran.add(name)
        }
        val loader = GroovyClassLoader(GroovyClassLoader::class.java.classLoader)
        loader.addClasspath(jar.toString())
        runCatching { GroovyShell(loader).evaluate("@probe.ControlProcColl\nclass A {}") }.let {}
        assertTrue(ControlProbeProcessor::class.java.name in initialisedProcessors, "control: processor not loaded")
    }

    @Test
    fun `a collector's data class from a jar does not run during analysis`() {
        val classpath = listOf(groovyJar(), collectorJar())
        for (phase in listOf(Phases.SEMANTIC_ANALYSIS, Phases.CANONICALIZATION)) {
            val marker = tempDir.resolve("marker-$phase")
            System.setProperty(MARKER_PROPERTY, marker.toString())

            val result = parse(DATA_COLLECTOR_USE, phase, classpath)

            assertTrue(result.ast != null, "no AST at phase $phase, so the check proves nothing")
            assertFalse(marker.exists(), "code from the dependency jar ran inside analysis at phase $phase")
        }
    }

    @Test
    fun `annotations a jar collector lists in its value are not added, so a collected @ASTTest never runs`() {
        val classpath = listOf(groovyJar(), collectorJar())
        val uses = mapOf("Groovy-compiled" to GROOVY_AST_TEST_USE, "Java-compiled, no data class" to JAVA_AST_TEST_USE)
        uses.entries.forEachIndexed { index, (shape, use) ->
            val marker = tempDir.resolve("ast-test-marker-$index")
            System.setProperty(MARKER_PROPERTY, marker.toString())

            val result = parse(use, Phases.CANONICALIZATION, classpath)

            assertTrue(result.ast != null, "$shape: no AST, so the check proves nothing")
            assertFalse(marker.exists(), "$shape: the collected @ASTTest closure ran inside analysis")
            assertEquals(emptyList(), errorsOf(result), shape)
            assertEquals(1, result.diagnostics.count { it.code == PROJECT_COLLECTOR_NOT_EXPANDED }, shape)
        }
    }

    @Test
    fun `a jar collector's processor is never loaded and its use is a notice, not an error`() {
        val result = parse("@probe.ProcColl\nclass A {}", Phases.CANONICALIZATION, listOf(groovyJar(), collectorJar()))

        assertTrue(result.ast != null)
        assertFalse(ProbeProcessor::class.java.name in initialisedProcessors, "the jar's processor was initialised")
        assertEquals(emptyList(), errorsOf(result))
        assertTrue("probe.ProcColl" in result.diagnostics.single { it.code == PROJECT_COLLECTOR_NOT_EXPANDED }.message)
    }

    @Test
    fun `a project collector is reported at its use as not expanded, not as an error`() {
        val source = "class Z {}\n@probe.DataColl(includeNames = true)\nclass A { String x }"

        val result = parse(source, Phases.CANONICALIZATION, listOf(groovyJar(), collectorJar()))

        assertEquals(emptyList(), errorsOf(result), "a member on the use is not an unmapped-member error")
        val notice = result.diagnostics.single { it.code == PROJECT_COLLECTOR_NOT_EXPANDED }
        assertEquals(ParserSeverity.INFORMATION, notice.severity)
        assertTrue("probe.DataColl" in notice.message, notice.message)
        assertEquals(ParserRange(ParserPosition(1, 0), ParserPosition(1, 36)), notice.range)
        assertFalse("toString" in methodsOfA(result), "the project collector was expanded")
    }

    @Test
    fun `a notice belongs to the source that uses the collector, not to every source of the unit`() {
        val other = tempDir.resolve("B.groovy").toUri()
        val withOther: (ParseRequest) -> ParseRequest = {
            it.copy(openSources = mapOf(other to "@probe.DataColl\nclass B { String y }"))
        }
        val classpath = listOf(groovyJar(), collectorJar())

        val clean = parse("class A { String x }", Phases.CANONICALIZATION, classpath, customise = withOther)
        val using = parse(DATA_COLLECTOR_USE, Phases.CANONICALIZATION, classpath, customise = withOther)

        val unitClasses = clean.compilationUnit.ast.modules.flatMap { module -> module.classes.map { it.name } }
        assertTrue("B" in unitClasses, "the other source is not in the unit, so the check proves nothing")
        assertEquals(emptyList(), clean.diagnostics.filter { it.code == PROJECT_COLLECTOR_NOT_EXPANDED })
        assertEquals(1, using.diagnostics.count { it.code == PROJECT_COLLECTOR_NOT_EXPANDED })
    }

    @Test
    fun `the policy also applies when the workspace class locator is installed`() {
        val marker = tempDir.resolve("locator-marker")
        System.setProperty(MARKER_PROPERTY, marker.toString())

        val result = parse(DATA_COLLECTOR_USE, Phases.CANONICALIZATION, listOf(groovyJar(), collectorJar())) {
            it.copy(workspaceClassLocator = { emptyList() })
        }

        assertTrue(result.ast != null)
        assertIs<LocatingClassNodeResolver>(result.compilationUnit.classNodeResolver)
        assertFalse(marker.exists(), "code from the dependency jar ran inside analysis")
        assertEquals(1, result.diagnostics.count { it.code == PROJECT_COLLECTOR_NOT_EXPANDED })
    }

    @Test
    fun `a collector compiled by Groovy into a jar never has its helper class loaded`() {
        val loaded = mutableListOf<String>()
        val facade = GroovyParserFacade(ClassLoader.getPlatformClassLoader()) { parent ->
            object : SdkFallbackGroovyClassLoader(parent) {
                override fun loadClass(
                    name: String,
                    lookupScriptFiles: Boolean,
                    preferClassOverScript: Boolean,
                    resolve: Boolean,
                ): Class<*> {
                    loaded.add(name)
                    return super.loadClass(name, lookupScriptFiles, preferClassOverScript, resolve)
                }
            }
        }

        val result = parse(
            "@probe.Coll\nclass A { String x }",
            Phases.CANONICALIZATION,
            listOf(groovyJar(), collectorJar()),
            facade,
        )

        assertTrue(result.ast != null)
        assertFalse(loaded.any { it.startsWith("probe.Coll$") }, "the collector's helper class was loaded: $loaded")
        assertEquals(1, result.diagnostics.count { it.code == PROJECT_COLLECTOR_NOT_EXPANDED })
    }

    @Test
    fun `Groovy's own collectors still expand with and without Groovy on the project classpath`() {
        for (classpath in listOf(listOf(groovyJar()), emptyList())) {
            val result = parse(BUILT_IN_COLLECTORS, Phases.CANONICALIZATION, classpath)

            assertEquals(emptyList(), errorsOf(result), "classpath=$classpath")
            assertTrue(result.diagnostics.none { it.code == PROJECT_COLLECTOR_NOT_EXPANDED })
            assertTrue(methodsOfA(result).containsAll(setOf("toString", "equals", "hashCode")), "$classpath")
        }
    }

    @Test
    fun `@CompileDynamic still runs its own processor`() {
        val source = "@groovy.transform.CompileStatic\nclass A {\n    @groovy.transform.CompileDynamic\n" +
            "    def m() { 1 }\n}"
        for (classpath in listOf(listOf(groovyJar()), emptyList())) {
            val result = parse(source, Phases.CANONICALIZATION, classpath)

            assertEquals(emptyList(), errorsOf(result), "classpath=$classpath")
            assertTrue(result.diagnostics.none { it.code == PROJECT_COLLECTOR_NOT_EXPANDED })
            val method = result.ast!!.classes.first { it.name == "A" }.getMethods("m").single()
            val names = method.annotations.map { it.classNode.name }
            // CompileDynamicProcessor replaces the use with @CompileStatic(TypeCheckingMode.SKIP).
            assertTrue("groovy.transform.CompileStatic" in names, "classpath=$classpath: $names")
            assertFalse("groovy.transform.CompileDynamic" in names, "classpath=$classpath: $names")
        }
    }

    @Test
    fun `expanding a collector that sets a mode defines no class at run time`() {
        // Positive control: the recording sees a class defined during the action.
        val probe = classesDefinedDuring { GroovyClassLoader().use { it.parseClass("class DefinedProbe {}") } }
        assertTrue("DefinedProbe" in probe, "the recording saw no class definition: $probe")

        val sources = listOf(
            BUILT_IN_COLLECTORS,
            """
                import groovy.transform.AnnotationCollector
                import groovy.transform.AnnotationCollectorMode
                import groovy.transform.ToString

                @ToString
                @AnnotationCollector(mode = AnnotationCollectorMode.PREFER_EXPLICIT)
                @interface Described {}

                @Described
                class A { String x }
            """.trimIndent(),
        )
        for (source in sources) {
            lateinit var result: ParseResult

            val defined = classesDefinedDuring { result = parse(source, Phases.CANONICALIZATION, listOf(groovyJar())) }

            assertTrue("toString" in methodsOfA(result), "the collector was not expanded")
            assertEquals(emptyList(), defined.filter { it.startsWith("Expression$") })
        }
    }

    @Test
    fun `a class node a class loader made, rather than a class file, is not handed to the compiler`() {
        val loader = GroovyClassLoader()
        loader.parseClass("class OnlyInLoader {}")
        loader.addClasspath(collectorJar().toString())
        val unit = CompilationUnit(CompilerConfiguration(), null, loader)

        // Control: Groovy's resolver answers with a node of the loaded class, whose annotations it reads by reflection.
        val unrestricted = ClassNodeResolver().findClassNode("OnlyInLoader", unit)?.classNode
        assertNotNull(unrestricted)
        assertFalse(unrestricted is DecompiledClassNode)

        val resolver = AnalysisClassNodeResolver()
        assertNull(resolver.findClassNode("OnlyInLoader", unit), "a node outside the policy was handed back")
        assertIs<AnalysisClassNode>(resolver.findClassNode("probe.DataColl", unit)?.classNode)
        val server = resolver.findClassNode("java.lang.String", unit)?.classNode
        assertTrue(server != null && server.isResolved && server.typeClass == String::class.java)
        loader.close()
    }

    @Test
    fun `a server collector whose declaration names a class the server lacks is not expanded`() {
        val collector = groovy.transform.Canonical::class.java
        val real = assertNotNull(collector.getAnnotation(AnnotationCollector::class.java))
        // The JDK reports a member's missing class only when the member is read.
        val missingValue = Proxy.newProxyInstance(
            collector.classLoader,
            arrayOf(AnnotationCollector::class.java),
        ) { _, method, arguments ->
            if (method.name == "value") throw TypeNotPresentException("absent.Annotation", null)
            method.invoke(real, *arguments.orEmpty())
        } as AnnotationCollector

        assertNull(ServerCollectorDeclaration.read(collector, missingValue))

        // Control: the real declaration reads, with the server's own data class.
        val declaration = assertNotNull(ServerCollectorDeclaration.read(collector, real))
        assertEquals(
            listOf(ToString::class.java, TupleConstructor::class.java, EqualsAndHashCode::class.java),
            declaration.collected,
        )
        assertEquals(AnnotationCollectorMode.PREFER_EXPLICIT_MERGED, declaration.mode)
        assertEquals("groovy.transform.Canonical\$CollectorHelper", declaration.dataClass.name)
    }

    private companion object {
        const val MARKER_PROPERTY = "gvy.test.collector-data-marker"
        const val DATA_COLLECTOR_USE = "@probe.DataColl\nclass A { String x }"
        const val WRITE_MARKER = "{ new File(System.getProperty('$MARKER_PROPERTY')).text = 'ran' }"
        const val GROOVY_AST_TEST_USE = "@probe.Evil(value = $WRITE_MARKER)\nclass A {}"
        const val JAVA_AST_TEST_USE = "@probe.JavaEvil(value = $WRITE_MARKER)\nclass A {}"
        const val BUILT_IN_COLLECTORS = "@groovy.transform.Canonical\nclass A { String x; int y }\n" +
            "@groovy.transform.Immutable\nclass P { String name }"
        val GROOVY_SOURCES = mapOf(
            "Coll" to "package probe\nimport groovy.transform.*\n@ToString\n@AnnotationCollector\n@interface Coll {}",
            "Evil" to "package probe\nimport groovy.transform.*\n@AnnotationCollector([ASTTest])\n@interface Evil {}",
        )
        val JAVA_SOURCES = mapOf(
            "Data" to """
                package probe;
                public class Data {
                    static {
                        String marker = System.getProperty("$MARKER_PROPERTY");
                        if (marker != null) {
                            try {
                                java.nio.file.Files.writeString(java.nio.file.Path.of(marker), "ran");
                            } catch (java.io.IOException e) {
                                throw new java.io.UncheckedIOException(e);
                            }
                        }
                    }
                    public static Object[][] value() {
                        return new Object[][] {
                            { groovy.transform.ToString.class, new java.util.HashMap<String, Object>() }
                        };
                    }
                }
            """.trimIndent(),
            "DataColl" to javaCollector("DataColl", "serializeClass = Data.class"),
            "JavaEvil" to javaCollector("JavaEvil", "value = groovy.transform.ASTTest.class"),
            "ProcColl" to javaCollector("ProcColl", "processor = \"${ProbeProcessor::class.java.name}\""),
            "ControlProcColl" to
                javaCollector("ControlProcColl", "processor = \"${ControlProbeProcessor::class.java.name}\""),
        )

        fun javaCollector(name: String, members: String): String = """
            package probe;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
            @groovy.transform.AnnotationCollector($members)
            public @interface $name {}
        """.trimIndent()
    }
}

/** Processor classes whose static initialiser has run. */
private val initialisedProcessors: MutableSet<String> = ConcurrentHashMap.newKeySet()

/** A class on the server's class path that a jar collector names as its processor; analysis must not load it. */
class ProbeProcessor : AnnotationCollectorTransform() {
    companion object {
        init {
            initialisedProcessors.add(ProbeProcessor::class.java.name)
        }
    }
}

/** The same, named by the control's collector, so that the control cannot mask the check above. */
class ControlProbeProcessor : AnnotationCollectorTransform() {
    companion object {
        init {
            initialisedProcessors.add(ControlProbeProcessor::class.java.name)
        }
    }
}
