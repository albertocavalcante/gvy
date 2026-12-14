// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserSeverity
import groovy.lang.GroovyClassLoader
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilePhase
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.transform.ASTTransformation
import org.codehaus.groovy.transform.GroovyASTTransformation
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import javax.tools.ToolProvider
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Analysis must not run code from the project class path, whichever precompiled class asks the compiler to.
 *
 * Each fixture class writes a marker file when its code runs. A control compiles the same source with plain Groovy
 * and proves the fixture does run there; the analysis runs must leave no marker, at every phase from the one where
 * transforms are collected and both with and without Groovy on the project class path.
 *
 * - An annotation whose class file names a transform of the server's that runs code taken from the source. It is
 *   refused and reported ([PROJECT_TRANSFORM_REFUSED]); see [AnalysisTransformPolicy].
 * - An annotation collector with a helper class, and a trait with a helper class: guards for behaviour that
 *   already held (the collector is not expanded, a trait's helper is never initialised).
 */
class AnalysisTransformPolicyTest {
    @TempDir
    lateinit var tempDir: Path

    @AfterEach
    fun clearProperty() {
        System.clearProperty(MARKERS)
    }

    private fun groovyJar(): Path =
        Path.of(Class.forName("groovy.lang.Closure").protectionDomain.codeSource.location.toURI())

    /** A class directory with the fixtures: Groovy output first, then javac output that replaces the helpers. */
    private val classes: Path by lazy {
        val classes = Files.createDirectories(tempDir.resolve("classes"))
        val config = CompilerConfiguration().apply { targetDirectory = classes.toFile() }
        CompilationUnit(config).apply {
            GROOVY_SOURCES.forEach { (name, text) -> addSource("$name.groovy", text) }
            compile()
        }
        val sources = Files.createDirectories(tempDir.resolve("java").resolve("probe"))
        JAVA_SOURCES.forEach { (name, text) -> sources.resolve("$name.java").writeText(text) }
        val classpath = listOf(groovyJar(), classes).joinToString(java.io.File.pathSeparator)
        val arguments = listOf("-proc:none", "-cp", classpath, "-d", classes.toString()) +
            JAVA_SOURCES.keys.map { sources.resolve("$it.java").toString() }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *arguments.toTypedArray()))
        classes
    }

    private var runs = 0

    /** The markers written while [action] ran. */
    private fun <T> markersOf(action: () -> T): Pair<List<String>, T> {
        val markers = Files.createDirectories(tempDir.resolve("markers-${runs++}"))
        System.setProperty(MARKERS, markers.toString())
        val result = action()
        return markers.listDirectoryEntries().map { it.name }.sorted() to result
    }

    private fun analyse(source: String, phase: Int, classpath: List<Path>): ParseResult =
        GroovyParserFacade(ClassLoader.getPlatformClassLoader()).parse(
            ParseRequest(
                uri = URI.create("file:///A.groovy"),
                content = source,
                classpath = classpath,
                compilePhase = phase,
            ),
        )

    private fun plainCompile(source: String) {
        // The parent must own Groovy, or transforms implement a different ASTTransformation.
        GroovyClassLoader(GroovyClassLoader::class.java.classLoader).use { loader ->
            loader.addClasspath(classes.toString())
            val unit = CompilationUnit(CompilerConfiguration(), null, loader)
            unit.addSource("A.groovy", source)
            // Far enough for every fixture to run; generating classes for a closure-valued member is not needed.
            unit.compile(Phases.CANONICALIZATION)
        }
    }

    /** Every analysis of [source]: each phase that collects transforms, with and without Groovy on the class path. */
    private fun analyses(source: String): List<Triple<String, List<String>, ParseResult>> = PHASES.flatMap { phase ->
        mapOf("groovy+dir" to listOf(groovyJar(), classes), "dir only" to listOf(classes)).map { (shape, classpath) ->
            val (markers, result) = markersOf { analyse(source, phase, classpath) }
            Triple("phase $phase, $shape", markers, result)
        }
    }

    @Test
    fun `control - a plain compile runs what each fixture carries`() {
        val expected = mapOf(
            JAVA_ANNOTATION_USE to listOf("a-closure-ran"),
            GROOVY_ANNOTATION_USE to listOf("a-closure-ran"),
            GROOVY_COLLECTOR_USE to listOf("b-groovy-helper-clinit", "b-groovy-helper-value"),
            JAVA_COLLECTOR_USE to listOf("b-java-helper-clinit", "b-java-helper-value"),
        )
        for ((source, markers) in expected) {
            assertEquals(markers, markersOf { plainCompile(source) }.first, source)
        }
    }

    @Test
    fun `a Java-compiled annotation cannot make analysis run the closure of its use`() {
        assertRefused(JAVA_ANNOTATION_USE, "probe.Sneaky")
    }

    @Test
    fun `a Groovy-compiled annotation cannot make analysis run the closure of its use`() {
        assertRefused(GROOVY_ANNOTATION_USE, "probe.SneakyG")
    }

    private fun assertRefused(source: String, annotation: String) {
        for ((label, markers, result) in analyses(source)) {
            assertEquals(emptyList(), markers, label)
            assertNotNull(result.ast, label)
            val notice = result.diagnostics.single { it.code == PROJECT_TRANSFORM_REFUSED }
            assertEquals(ParserSeverity.INFORMATION, notice.severity, label)
            assertTrue(annotation in notice.message && AST_TEST in notice.message, "$label: ${notice.message}")
            assertEquals(0, notice.range.start.line, label)
            assertEquals(emptyList(), result.diagnostics.filter { it.severity == ParserSeverity.ERROR }, label)
        }
    }

    @Test
    fun `a refused transform is reported once per use, on the use`() {
        val source = "class First {}\n$JAVA_ANNOTATION_USE\n@probe.Sneaky(value = { 1 })\nclass B {}"
        val (markers, result) = markersOf { analyse(source, Phases.CANONICALIZATION, listOf(classes)) }
        assertEquals(emptyList(), markers)
        val notices = result.diagnostics.filter { it.code == PROJECT_TRANSFORM_REFUSED }
        assertEquals(listOf(1, 3), notices.map { it.range.start.line })
    }

    /** A trait's annotations are copied to a helper class the compiler creates, and run from there. */
    @Test
    fun `the annotation is refused on a trait in the source too`() {
        val source = "@probe.Sneaky(value = { $TOUCH })\ntrait Tr { String hello() { 'hi' } }\nclass A implements Tr {}"
        for ((label, markers, result) in analyses(source)) {
            assertEquals(emptyList(), markers, label)
            assertNotNull(result.ast, label)
            val notices = result.diagnostics.filter { it.code == PROJECT_TRANSFORM_REFUSED }
            assertEquals(listOf(0), notices.map { it.range.start.line }.distinct(), label)
        }
    }

    @Test
    fun `a class-file annotation cannot name a transform of the server's that is not Groovy's`() {
        ServerOnlyTransform.ran.set(false)
        val source = "@probe.Custom\nclass A {}"

        // The transform is on the server's class path, as this test is: a plain compile finds and runs it.
        plainCompile(source)
        assertTrue(ServerOnlyTransform.ran.getAndSet(false), "the control did not run the transform")

        for ((label, _, result) in analyses(source)) {
            assertFalse(ServerOnlyTransform.ran.get(), label)
            val notice = result.diagnostics.single { it.code == PROJECT_TRANSFORM_REFUSED }
            assertTrue(ServerOnlyTransform::class.java.name in notice.message, "$label: ${notice.message}")
        }
    }

    @Test
    fun `a precompiled collector's helper stays unused during analysis`() {
        for (source in listOf(GROOVY_COLLECTOR_USE, JAVA_COLLECTOR_USE)) {
            for ((label, markers, result) in analyses(source)) {
                assertEquals(emptyList(), markers, "$source, $label")
                assertEquals(1, result.diagnostics.count { it.code == PROJECT_COLLECTOR_NOT_EXPANDED }, label)
            }
        }
    }

    @Test
    fun `a precompiled trait's helper is not initialised during analysis`() {
        val uses = listOf(
            "class A implements probe.T {}",
            "class A implements probe.T {}\nclass B { def m() { new A().hello() } }",
            "@groovy.transform.CompileStatic\nclass A implements probe.T { String m() { hello() } }",
        )
        for (source in uses) {
            for ((label, markers, result) in analyses(source)) {
                assertEquals(emptyList(), markers, "$source, $label")
                assertNotNull(result.ast, label)
            }
        }
    }

    @Test
    fun `Groovy's own annotations keep their transforms when Groovy comes from the project class path`() {
        val source = "@groovy.transform.ToString\nclass A { String x }"
        for (classpath in listOf(listOf(groovyJar()), emptyList())) {
            val result = analyse(source, Phases.CANONICALIZATION, classpath)
            assertEquals(emptyList(), result.diagnostics.filter { it.code == PROJECT_TRANSFORM_REFUSED })
            val type = assertNotNull(result.ast).classes.single { it.name == "A" }
            assertTrue(type.getDeclaredMethods("toString").isNotEmpty(), "toString was generated ($classpath)")
        }
    }

    @Test
    fun `a class-file annotation may name another of Groovy's own transforms`() {
        val (markers, result) = markersOf {
            analyse("@probe.Stringy\nclass A { String x }", Phases.CANONICALIZATION, listOf(classes))
        }
        assertEquals(emptyList(), markers)
        assertEquals(emptyList(), result.diagnostics.filter { it.code == PROJECT_TRANSFORM_REFUSED })
        assertEquals(emptyList(), result.diagnostics.filter { it.severity == ParserSeverity.ERROR })
    }

    private companion object {
        const val MARKERS = "gvy.analysis.markers"
        const val TOUCH = "new File(System.getProperty('$MARKERS'), 'a-closure-ran').text = 'ran'"
        val PHASES = listOf(
            Phases.SEMANTIC_ANALYSIS,
            Phases.CANONICALIZATION,
            Phases.INSTRUCTION_SELECTION,
            Phases.CLASS_GENERATION,
        )
        const val JAVA_ANNOTATION_USE = "@probe.Sneaky(value = { $TOUCH })\nclass A {}"
        const val GROOVY_ANNOTATION_USE = "@probe.SneakyG(value = { $TOUCH })\nclass A {}"
        const val GROOVY_COLLECTOR_USE = "@probe.GColl\nclass A { String x }"
        const val JAVA_COLLECTOR_USE = "@probe.JColl\nclass A { String x }"
        const val AST_TEST = "org.codehaus.groovy.transform.ASTTestTransformation"
        const val TO_STRING = "org.codehaus.groovy.transform.ToStringASTTransformation"
        val GROOVY_SOURCES = mapOf(
            "GColl" to "package probe\nimport groovy.transform.*\n@ToString\n@AnnotationCollector\n" +
                "@interface GColl {}",
            "SneakyG" to "package probe\nimport java.lang.annotation.*\n" +
                "import org.codehaus.groovy.transform.GroovyASTTransformationClass\n" +
                "@Retention(RetentionPolicy.RUNTIME)\n@GroovyASTTransformationClass('$AST_TEST')\n" +
                "@interface SneakyG { Class value() }",
            "T" to "package probe\ntrait T { String hello() { 'hi' } }",
        )

        fun touch(name: String) = "Marker.touch(\"$name\");"

        val JAVA_SOURCES = linkedMapOf(
            "Marker" to """
                package probe;
                public final class Marker {
                    public static void touch(String name) {
                        String dir = System.getProperty("$MARKERS");
                        if (dir == null) return;
                        try {
                            java.nio.file.Files.writeString(java.nio.file.Path.of(dir, name), "ran");
                        } catch (java.io.IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }
                }
            """.trimIndent(),
            "Sneaky" to """
                package probe;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                @org.codehaus.groovy.transform.GroovyASTTransformationClass("$AST_TEST")
                public @interface Sneaky { Class value(); }
            """.trimIndent(),
            "Custom" to """
                package probe;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                @org.codehaus.groovy.transform.GroovyASTTransformationClass(
                    "com.github.albertocavalcante.groovyparser.ServerOnlyTransform")
                public @interface Custom { }
            """.trimIndent(),
            "Stringy" to """
                package probe;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                @org.codehaus.groovy.transform.GroovyASTTransformationClass("$TO_STRING")
                public @interface Stringy { }
            """.trimIndent(),
            "GColl\$CollectorHelper" to """
                package probe;
                public class GColl${'$'}CollectorHelper {
                    static { ${touch("b-groovy-helper-clinit")} }
                    public static Object[][] value() {
                        ${touch("b-groovy-helper-value")}
                        return new Object[][] {
                            { groovy.transform.ToString.class, new java.util.HashMap<String, Object>() }
                        };
                    }
                }
            """.trimIndent(),
            "JColl" to """
                package probe;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                @groovy.transform.AnnotationCollector(serializeClass = JColl.CollectorHelper.class)
                public @interface JColl {
                    class CollectorHelper {
                        static { ${touch("b-java-helper-clinit")} }
                        public static Object[][] value() {
                            ${touch("b-java-helper-value")}
                            return new Object[][] {
                                { groovy.transform.ToString.class, new java.util.HashMap<String, Object>() }
                            };
                        }
                    }
                }
            """.trimIndent(),
            "T\$Trait\$Helper" to """
                package probe;
                public abstract class T${'$'}Trait${'$'}Helper {
                    static { ${touch("c-trait-helper-clinit")} }
                    public static void ${'$'}init${'$'}(T self) { ${touch("c-trait-helper-init")} }
                    public static void ${'$'}static${'$'}init${'$'}(Class<T> type) { ${touch(
                "c-trait-helper-static-init",
            )} }
                    public static String hello(T self) { ${touch("c-trait-helper-method")} return "hi"; }
                }
            """.trimIndent(),
        )
    }
}

/**
 * A local transform that is on the server's class path without being one of Groovy's: analysis runs it for no
 * annotation read from a class file. It only records that it ran.
 */
@GroovyASTTransformation(phase = CompilePhase.SEMANTIC_ANALYSIS)
class ServerOnlyTransform : ASTTransformation {
    override fun visit(nodes: Array<out ASTNode>?, source: SourceUnit?) {
        ran.set(true)
    }

    companion object {
        val ran = AtomicBoolean(false)
    }
}
