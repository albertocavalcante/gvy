// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.gvy.gls.providers.completion.strategy.reflectedInstanceMethods
import com.github.albertocavalcante.gvy.semantics.native.displayParameterTypes
import groovy.lang.GroovyClassLoader
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.reflect.Modifier
import java.net.URLClassLoader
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
 * Probe: which readers of a project class (the [ClasspathService] methods and the callers that consume the loaded
 * `Class`) run a static initialiser. Each initialiser of the fixture writes a marker file and a stack dump; every
 * test asserts that no marker exists after one reader ran. The control test shows the markers do fire when
 * annotations are read.
 */
class ClasspathCallersInitialiserProbeTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var markers: Path
    private lateinit var stacks: Path
    private lateinit var service: ClasspathService
    private lateinit var loader: URLClassLoader

    @BeforeEach
    fun setUp() {
        markers = Files.createDirectories(tempDir.resolve("markers"))
        stacks = Files.createDirectories(tempDir.resolve("stacks"))
        System.setProperty(MARKERS, markers.toString())
        System.setProperty(STACKS, stacks.toString())
        val classes = Files.createDirectories(tempDir.resolve("classes"))
        val sources = Files.createDirectories(tempDir.resolve("java").resolve("probe"))
        SOURCES.forEach { (name, text) -> sources.resolve("$name.java").writeText(text) }
        val arguments = listOf("-proc:none", "-parameters", "-d", classes.toString()) +
            SOURCES.keys.map { sources.resolve("$it.java").toString() }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *arguments.toTypedArray()))
        service = ClasspathService(
            object : ClasspathIndex {
                override fun index(classpathEntries: List<String>) = emptyList<IndexedClass>()
            },
        )
        service.updateClasspath(listOf(classes))
        loader = URLClassLoader(arrayOf(classes.toUri().toURL()), ClassLoader.getSystemClassLoader())
    }

    @AfterEach
    fun tearDown() {
        System.clearProperty(MARKERS)
        System.clearProperty(STACKS)
        service.close()
        loader.close()
    }

    private fun assertNothingRan(after: String) {
        val fired = markers.listDirectoryEntries().map { it.name }.sorted()
        if (fired.isNotEmpty()) {
            val dumps = stacks.listDirectoryEntries().sortedBy { it.name }.joinToString("\n") { dump ->
                "== ${dump.name}\n" + dump.readText().lines().take(FRAMES).joinToString("\n")
            }
            throw AssertionError("initialiser ran after $after: $fired\n$dumps")
        }
    }

    private fun loaded(name: String): Class<*> = assertNotNull(service.loadClass(name), name)

    // ---- ClasspathService / ClasspathReflection

    @Test
    fun `ClasspathService loadClass`() {
        TYPES.forEach { assertNotNull(service.loadClass(it), it) }
        assertNothingRan("loadClass")
    }

    @Test
    fun `ClasspathService getMethods`() {
        TYPES.forEach { assertTrue(service.getMethods(it).isNotEmpty() || it == "probe.Tag", it) }
        assertNothingRan("getMethods")
    }

    @Test
    fun `ClasspathService getFields`() {
        TYPES.forEach { service.getFields(it) }
        assertNothingRan("getFields")
    }

    // ---- completion: MemberAccessCompletionStrategy.addQualifiedClasspathMethods / reflectedInstanceMethods

    @Test
    fun `completion reads reflectedInstanceMethods and display parameters`() {
        TYPES.forEach { type ->
            reflectedInstanceMethods(loaded(type)).forEach { method ->
                method.returnType.simpleName
                method.parameterTypes.zip(method.displayParameterTypes()) { t, shown -> t.typeName to shown }
                method.declaringClass.simpleName
                method.isBridge
            }
        }
        assertNothingRan("completion member reads")
    }

    // ---- inlay hints / signature help: classpathConstructorSignatures, getMethods

    @Test
    fun `inlay hints classpathConstructorSignatures`() {
        TYPES.forEach { type ->
            com.github.albertocavalcante.gvy.gls.providers.inlayhints.InlayHintsCandidates
                .classpathConstructorSignatures(loaded(type), 1)
        }
        assertNothingRan("classpathConstructorSignatures")
    }

    // ---- GroovyGdkProvider.indexGdkClass / collectHierarchyTypes reads (private: same calls made directly)

    @Test
    fun `GDK index style reads of methods parameters and hierarchy`() {
        TYPES.forEach { type ->
            val clazz = loaded(type)
            clazz.methods.filter { Modifier.isPublic(it.modifiers) && Modifier.isStatic(it.modifiers) }.forEach {
                it.parameterTypes.map { p -> p.simpleName }
                it.parameters.map { p -> p.name }
                it.returnType.simpleName
                it.displayParameterTypes()
            }
            clazz.simpleName
            val pending = ArrayDeque(listOf(clazz))
            while (pending.isNotEmpty()) {
                val current = pending.removeFirst()
                pending += current.interfaces
                current.superclass?.let(pending::addLast)
            }
        }
        assertNothingRan("GDK style reads")
    }

    // ---- MethodCallMetadataResolver.metadataType: ClassHelper.make(loadedClass).plainNodeReference

    @Test
    fun `hover ClassHelper make of a loaded class and its class node reads`() {
        TYPES.forEach { type ->
            val node = ClassHelper.make(loaded(type)).plainNodeReference
            node.redirect().isResolved
            node.name
            node.superClass
            node.interfaces
            node.allInterfaces
            node.isDerivedFrom(ClassHelper.OBJECT_TYPE)
        }
        assertNothingRan("ClassHelper.make + hierarchy")
    }

    @Test
    fun `hover class node members of a loaded class`() {
        TYPES.forEach { type ->
            val node = ClassHelper.make(loaded(type)).plainNodeReference
            node.methods
            node.declaredConstructors
            node.fields
        }
        assertNothingRan("ClassNode members")
    }

    @Test
    fun `hover class node annotations of a loaded class`() {
        TYPES.forEach { ClassHelper.make(loaded(it)).plainNodeReference.annotations }
        assertNothingRan("ClassNode annotations")
    }

    // ---- type solver facade (definition, native hover, native engine, text document service)

    @Test
    fun `type solver facade declarations read members and ancestors`() {
        val solver = service.getTypeSolver()
        TYPES.forEach { type ->
            val declaration = solver.tryToSolveType(type).getDeclarationOrNull() ?: return@forEach
            declaration.getDeclaredMethods().forEach { it.toString() }
            declaration.getDeclaredFields().forEach { it.toString() }
            declaration.getDeclaredConstructors().forEach { it.toString() }
            declaration.getAncestors()
            declaration.getTypeParameters()
        }
        assertNothingRan("type solver declarations")
    }

    @Test
    fun `type solver enum declaration getEnumConstants (no production caller found)`() {
        val declaration = service.getTypeSolver().tryToSolveType("probe.Mode").getDeclarationOrNull()
        assertNotNull(declaration).asEnum().getEnumConstants()
        assertNothingRan("ReflectionEnumDeclaration.getEnumConstants")
    }

    // ---- compilation: Groovy resolves a project class by name while compiling source that mentions it

    @Test
    fun `Groovy compilation of source that uses a project class`() {
        val config = CompilerConfiguration()
        val groovyLoader = GroovyClassLoader(loader, config)
        val unit = CompilationUnit(config, null, groovyLoader)
        unit.addSource(
            SourceUnit.create(
                "T.groovy",
                "import probe.*\nclass T { Subject s; void f(Subject x) { x.tagged('a'); x.varargs('a','b'); Mode.A } }",
            ),
        )
        unit.compile(Phases.CANONICALIZATION)
        assertNothingRan("Groovy compile to CANONICALIZATION")
    }

    // ---- controls

    @Test
    fun `control reading an annotation fires the enum initialiser`() {
        loaded("probe.Subject").annotations
        val fired = markers.listDirectoryEntries().map { it.name }
        assertTrue("enum-clinit" in fired, "annotation read should initialise the enum, fired=$fired")
    }

    @Test
    fun `control Class forName with initialisation fires the class initialiser`() {
        Class.forName("probe.Subject", true, loader)
        assertTrue("class-clinit" in markers.listDirectoryEntries().map { it.name })
    }

    private companion object {
        const val MARKERS = "gvy.test.callers-probe.markers"
        const val STACKS = "gvy.test.callers-probe.stacks"
        const val FRAMES = 16
        val TYPES = listOf("probe.Subject", "probe.Child", "probe.Mode", "probe.Tag", "probe.Marked")

        val SOURCES = linkedMapOf(
            "Marker" to """
                package probe;
                public final class Marker {
                    public static Object touch(String name) {
                        String dir = System.getProperty("$MARKERS");
                        String stacks = System.getProperty("$STACKS");
                        if (dir == null) return null;
                        try {
                            java.nio.file.Files.writeString(java.nio.file.Path.of(dir, name), "ran");
                            java.io.StringWriter text = new java.io.StringWriter();
                            new Throwable().printStackTrace(new java.io.PrintWriter(text));
                            java.nio.file.Files.writeString(java.nio.file.Path.of(stacks, name), text.toString());
                        } catch (java.io.IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                        return name;
                    }
                }
            """.trimIndent(),
            "Mode" to """
                package probe;
                public enum Mode {
                    A, B;
                    static { Marker.touch("enum-clinit"); }
                }
            """.trimIndent(),
            "Tag" to """
                package probe;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface Tag {
                    Mode value() default Mode.A;
                    String[] names() default {};
                }
            """.trimIndent(),
            "Marked" to """
                package probe;
                @Tag(Mode.B)
                public interface Marked {
                    Object TOKEN = Marker.touch("iface-clinit");
                    void run();
                }
            """.trimIndent(),
            "Subject" to """
                package probe;
                @Tag(Mode.B)
                public class Subject implements Marked {
                    public static final int CONST = 1;
                    public static final String NAME = "x";
                    public static final Object LOCK = new Object();
                    public static final Mode MODE_FIELD = Mode.A;
                    @Tag(Mode.B) public String annotatedField;
                    public int plain;
                    static { Marker.touch("class-clinit"); }
                    public Subject() {}
                    @Tag(Mode.B) public Subject(@Tag(Mode.B) String a) {}
                    @Tag(Mode.B) public void tagged(@Tag(Mode.B) String arg) {}
                    public void varargs(String... values) {}
                    public static int count(int... numbers) { return 1; }
                    public static <T extends Comparable<T>> T max(java.util.List<T> items) { return null; }
                    public void run() {}
                }
            """.trimIndent(),
            "Child" to """
                package probe;
                public class Child extends Subject {
                    static { Marker.touch("child-clinit"); }
                    public Child() {}
                    public Child(String a) { super(a); }
                }
            """.trimIndent(),
        )
    }
}
