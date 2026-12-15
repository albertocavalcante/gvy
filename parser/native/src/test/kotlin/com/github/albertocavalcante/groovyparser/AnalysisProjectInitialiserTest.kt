// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserSeverity
import groovy.lang.GroovyClassLoader
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Analysing a source runs none of the project code these fixtures hold, at any phase up to class generation (#2532).
 *
 * Every fixture class writes a marker file from the code that must not run, holding the stack that triggered it.
 * The cases cover what the compiler would otherwise read by reflection or run: the annotations of a type used as
 * an annotation in a source, a constant of a project class in an annotation member, the helper classes of a
 * precompiled trait, and a type-checking extension. The cases that name a class-valued member, a member default, a
 * constant of the annotation type or a precompiled extension class guard paths that ran nothing before either.
 */
class AnalysisProjectInitialiserTest {
    @TempDir
    lateinit var tempDir: Path

    @AfterEach
    fun clearProperty() {
        System.clearProperty(MARKERS)
    }

    private fun groovyJar(): Path =
        Path.of(Class.forName("groovy.lang.Closure").protectionDomain.codeSource.location.toURI())

    private val classes: Path by lazy {
        val classes = Files.createDirectories(tempDir.resolve("classes"))
        val sources = Files.createDirectories(tempDir.resolve("java").resolve("probe"))
        JAVA_SOURCES.forEach { (name, text) -> sources.resolve("$name.java").writeText(text) }
        val classpath = listOf(groovyJar(), classes).joinToString(File.pathSeparator)
        val arguments = listOf("-proc:none", "-cp", classpath, "-d", classes.toString()) +
            JAVA_SOURCES.keys.map { sources.resolve("$it.java").toString() }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *arguments.toTypedArray()))

        // Groovy fixtures, compiled against the javac output (no marker property is set, so nothing is written).
        GroovyClassLoader(GroovyClassLoader::class.java.classLoader).use { loader ->
            loader.addClasspath(classes.toString())
            val config = CompilerConfiguration().apply { targetDirectory = classes.toFile() }
            CompilationUnit(config, null, loader).apply {
                GROOVY_SOURCES.forEach { (name, text) -> addSource("$name.groovy", text) }
                compile()
            }
        }
        // Type-checking extension script as a resource of the class directory.
        val ext = Files.createDirectories(classes.resolve("ext"))
        ext.resolve("MarkerExt.groovy").writeText(
            "def d = System.getProperty('$MARKERS')\n" +
                "if (d) new File(d, 'ext-script-ran').text = new Throwable().stackTrace.join('\\n')\n",
        )
        classes
    }

    private var runs = 0

    /** Analyses [source] against the fixtures and fails when any fixture code ran. */
    private fun analyse(
        source: String,
        phase: Int,
        locator: ((String) -> List<Path>)? = null,
    ): ParseResult {
        val cp = listOf(groovyJar(), classes)
        val markers = Files.createDirectories(tempDir.resolve("markers-${runs++}"))
        System.setProperty(MARKERS, markers.toString())
        val request = ParseRequest(
            URI.create("file:///A.groovy"),
            source,
            cp,
            compilePhase = phase,
            workspaceClassLocator = locator,
        )
        val result = GroovyParserFacade(ClassLoader.getPlatformClassLoader()).parse(request)
        val fired = markers.listDirectoryEntries().associate { it.name to it.readText() }.toSortedMap()
        val stacks = fired.entries.joinToString("\n") { (name, text) ->
            "$name:\n" + text.lines().take(STACK_LINES).joinToString("\n")
        }
        assertEquals(emptyList(), fired.keys.toList(), "project code ran:\n$stacks")
        return result
    }

    private fun probe(label: String, source: String, phase: Int): DynamicTest =
        DynamicTest.dynamicTest(label) { assertNotNull(analyse(source, phase).ast) }

    private fun cases(group: String, sources: Map<String, String>): List<DynamicTest> = sources.flatMap { (name, src) ->
        PHASES.map { (phaseName, phase) -> probe("$group/$name/$phaseName", src, phase) }
    }

    @TestFactory
    fun `a - annotation with meta annotation`() = cases(
        "a",
        mapOf(
            "class" to "@probe.Marked\nclass A {}",
            "method" to "class A { @probe.Marked def m() {} }",
            "field" to "class A { @probe.Marked def f }",
            "param" to "class A { def m(@probe.Marked int p) {} }",
            "non-annotation" to "@probe.T2\nclass A {}",
        ),
    )

    @TestFactory
    fun `a2 - variants`() = cases(
        "a2",
        mapOf(
            "meta-enum-default" to "@probe.MarkedD\nclass A {}",
            "member-enum-default" to "@probe.MarkedE\nclass A {}",
            "member-class-default" to "@probe.MarkedC\nclass A {}",
            "member-class-explicit" to "@probe.MarkedC(k = probe.ClassMarker)\nclass A {}",
            "annotation-constant" to "@probe.MarkedF\nclass A {}",
            "member-constant-of-a-project-class" to "@SuppressWarnings(probe.K.C)\nclass A {}",
        ),
    )

    @TestFactory
    fun `d - type checking extensions`() = cases(
        "d",
        mapOf(
            "TC-script" to checked("TypeChecked", "ext/MarkerExt.groovy"),
            "CS-script" to checked("CompileStatic", "ext/MarkerExt.groovy"),
            "TC-class" to checked("TypeChecked", "probe.ExtJ"),
            "CS-class" to checked("CompileStatic", "probe.ExtJ"),
        ),
    )

    @TestFactory
    fun `e - precompiled traits`() = cases(
        "e",
        mapOf(
            "trait-with-annotated-method" to "class C implements probe.T {}",
            "trait-annotated-itself" to "class C implements probe.T2 {}",
            "trait-call" to "class C implements probe.T {}\nclass D { def x() { new C().m() } }",
        ),
    )

    @Test
    fun `a precompiled trait still gives its methods to the class that implements it`() {
        val result = analyse("class C implements probe.T {}", Phases.CANONICALIZATION)

        val c = assertNotNull(result.ast).classes.single { it.name == "C" }
        assertTrue(c.getMethods("m").isNotEmpty(), "C has no method m: ${c.methods.map { it.name }}")
        assertEquals(emptyList(), result.diagnostics.filter { it.severity == ParserSeverity.ERROR })
    }

    @Test
    fun `an extension from the class path is refused with a notice and type checking goes on`() {
        val result = analyse(checked("TypeChecked", "ext/MarkerExt.groovy"), Phases.INSTRUCTION_SELECTION)

        val notice = result.diagnostics.single { it.code == PROJECT_TRANSFORM_REFUSED }
        assertEquals(ParserSeverity.INFORMATION, notice.severity)
        assertTrue("ext/MarkerExt.groovy" in notice.message, notice.message)
        assertEquals(emptyList(), result.diagnostics.filter { it.severity == ParserSeverity.ERROR })
    }

    @Test
    fun `type checking still reports errors when an extension is refused`() {
        val source = "@groovy.transform.TypeChecked(extensions = 'ext/MarkerExt.groovy')\n" +
            "class A { def m() { int x = 'text' } }"

        val result = analyse(source, Phases.INSTRUCTION_SELECTION)

        val errors = result.diagnostics.filter { it.severity == ParserSeverity.ERROR }
        assertTrue(errors.any { "Cannot assign" in it.message }, "no type error in $errors")
    }

    @Test
    fun `a trait without field helpers is not looked for in workspace sources`() {
        val asked = mutableListOf<String>()

        val result = analyse("class C implements probe.T3 {}", Phases.CANONICALIZATION) { name ->
            asked += name
            emptyList()
        }

        assertTrue(assertNotNull(result.ast).classes.single { it.name == "C" }.getMethods("m").isNotEmpty())
        assertEquals(emptyList(), asked.filter { it.startsWith("probe.") })
    }

    private companion object {
        const val MARKERS = "gvy.analysis.markers"
        const val STACK_LINES = 40
        val PHASES = listOf(
            "CONVERSION" to Phases.CONVERSION,
            "SEMANTIC_ANALYSIS" to Phases.SEMANTIC_ANALYSIS,
            "CANONICALIZATION" to Phases.CANONICALIZATION,
            "INSTRUCTION_SELECTION" to Phases.INSTRUCTION_SELECTION,
            "CLASS_GENERATION" to Phases.CLASS_GENERATION,
        )

        fun checked(annotation: String, extension: String) =
            "@groovy.transform.$annotation(extensions = '$extension')\nclass A { def m() { 1 } }"

        fun touch(name: String) = "Marker.touch(\"$name\");"

        val GROOVY_SOURCES = mapOf(
            "T" to "package probe\ntrait T {\n  static Object S = Marker.touch('trait-clinit')\n" +
                "  Object f = Marker.touch('trait-field-init')\n  @Level(Mode.X) def m() { 1 }\n}",
            "T3" to "package probe\ntrait T3 {\n  def m() { 1 }\n}",
            "T2" to "package probe\n@Level(Mode.X)\ntrait T2 {\n  static Object S = Marker.touch('trait2-clinit')\n" +
                "  def m() { 1 }\n}",
        )

        val JAVA_SOURCES = linkedMapOf(
            "Marker" to """
                package probe;
                public final class Marker {
                    public static Object touch(String name) {
                        String dir = System.getProperty("$MARKERS");
                        if (dir == null) return null;
                        try {
                            java.io.StringWriter sw = new java.io.StringWriter();
                            new Throwable().printStackTrace(new java.io.PrintWriter(sw));
                            java.nio.file.Files.writeString(java.nio.file.Path.of(dir, name), sw.toString());
                        } catch (java.io.IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                        return null;
                    }
                }
            """.trimIndent(),
            "Mode" to "package probe;\npublic enum Mode { X; static { ${touch("enum-clinit")} } }",
            "ClassMarker" to "package probe;\npublic class ClassMarker { static { ${touch("class-clinit")} } }",
            "Level" to """
                package probe;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface Level { Mode value(); }
            """.trimIndent(),
            "LevelD" to """
                package probe;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface LevelD { Mode value() default Mode.X; }
            """.trimIndent(),
            "Marked" to """
                package probe;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                @Level(Mode.X)
                public @interface Marked { }
            """.trimIndent(),
            "MarkedD" to """
                package probe;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                @LevelD
                public @interface MarkedD { }
            """.trimIndent(),
            "MarkedE" to """
                package probe;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface MarkedE { Mode m() default Mode.X; }
            """.trimIndent(),
            "MarkedC" to """
                package probe;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface MarkedC { Class<?> k() default ClassMarker.class; }
            """.trimIndent(),
            "MarkedF" to """
                package probe;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface MarkedF { Object C = Marker.touch("annotation-clinit"); }
            """.trimIndent(),
            "K" to "package probe;\npublic interface K {\n" +
                "  String C = String.valueOf(Marker.touch(\"constant-clinit\"));\n}",
            "ExtJ" to """
                package probe;
                public class ExtJ extends org.codehaus.groovy.transform.stc.AbstractTypeCheckingExtension {
                    static { ${touch("ext-class-clinit")} }
                    public ExtJ(org.codehaus.groovy.transform.stc.StaticTypeCheckingVisitor v) {
                        super(v);
                        ${touch("ext-class-ctor")}
                    }
                    @Override public void setup() { ${touch("ext-class-setup")} }
                    public void run() { ${touch("ext-class-run")} }
                }
            """.trimIndent(),
        )
    }
}
