// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import com.github.albertocavalcante.gvy.build.SourceArtifactResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JavaSourceInspectorMemberDocTest {

    @TempDir
    lateinit var tempDir: Path

    private val inspector = JavaSourceInspector()

    @Test
    fun `selects overloaded method by exact erased parameter types including generics and varargs`() {
        val stringMatch = assertNotNull(
            inspector.inspectMethodFromContent(
                OVERLOADED_JAVA_SOURCE,
                "com.example.Overloaded",
                "format",
                parameterCount = 1,
                parameterTypes = listOf("java.lang.String"),
            ),
        )
        assertTrue(stringMatch.documentation.summary.contains("single string value"))
        assertEquals("text input", stringMatch.documentation.params["value"])

        val intMatch = assertNotNull(
            inspector.inspectMethodFromContent(
                OVERLOADED_JAVA_SOURCE,
                "com.example.Overloaded",
                "format",
                parameterCount = 1,
                parameterTypes = listOf("int"),
            ),
        )
        assertTrue(intMatch.documentation.summary.contains("numeric count"))
        assertEquals("numeric input", intMatch.documentation.params["count"])

        val varargsMatch = assertNotNull(
            inspector.inspectMethodFromContent(
                OVERLOADED_JAVA_SOURCE,
                "com.example.Overloaded",
                "format",
                parameterCount = 2,
                parameterTypes = listOf("java.util.List<Integer>", "java.lang.Object[]"),
            ),
        )
        assertTrue(varargsMatch.documentation.summary.contains("varargs suffixes"))
        assertEquals("optional suffixes", varargsMatch.documentation.params["suffixes"])
    }

    @Test
    fun `falls back to unique parameter count when types are omitted and rejects ambiguous arity`() {
        val source = """
            package com.example;

            public class AritySample {
                /** Zero-arg connect. */
                public void connect() {}

                /** One-arg host connect. */
                public void connect(String host) {}

                /** One-arg port connect. */
                public void connect(int port) {}

                /** Two-arg connect. */
                public void connect(String host, int port) {}
            }
        """.trimIndent()

        val zeroArg = assertNotNull(
            inspector.inspectMethodFromContent(source, "com.example.AritySample", "connect", parameterCount = 0),
        )
        assertTrue(zeroArg.documentation.summary.contains("Zero-arg"))

        val twoArg = assertNotNull(
            inspector.inspectMethodFromContent(source, "com.example.AritySample", "connect", parameterCount = 2),
        )
        assertTrue(twoArg.documentation.summary.contains("Two-arg"))

        assertNull(
            inspector.inspectMethodFromContent(source, "com.example.AritySample", "connect", parameterCount = 1),
            "Two 1-arg overloads without types must remain ambiguous",
        )
    }

    @Test
    fun `inspects constructors by arity and parameter types`() {
        val source = """
            package com.example;

            public class Widget {
                /** Creates a default widget. */
                public Widget() {}

                /**
                 * Creates a named widget.
                 * @param name display label
                 */
                public Widget(String name) {}

                /**
                 * Creates a sized widget.
                 * @param size initial capacity
                 */
                public Widget(int size) {}
            }
        """.trimIndent()

        val defaultCtor = assertNotNull(
            inspector.inspectConstructorFromContent(source, "com.example.Widget", parameterCount = 0),
        )
        assertTrue(defaultCtor.documentation.summary.contains("default widget"))

        val namedCtor = assertNotNull(
            inspector.inspectConstructorFromContent(
                source,
                "com.example.Widget",
                parameterCount = 1,
                parameterTypes = listOf("java.lang.String"),
            ),
        )
        assertTrue(namedCtor.documentation.summary.contains("named widget"))
        assertEquals("display label", namedCtor.documentation.params["name"])

        val sizedCtor = assertNotNull(
            inspector.inspectConstructorFromContent(
                source,
                "com.example.Widget",
                parameterCount = 1,
                parameterTypes = listOf("int"),
            ),
        )
        assertTrue(sizedCtor.documentation.summary.contains("sized widget"))
        assertEquals("initial capacity", sizedCtor.documentation.params["size"])
    }

    @Test
    fun `inspects fields and enum constants with Javadoc`() {
        val classSource = """
            package com.example;

            public class Config {
                /** Default request timeout in milliseconds. */
                public static final long DEFAULT_TIMEOUT_MS = 5000L;
            }
        """.trimIndent()

        val fieldResult = assertNotNull(
            inspector.inspectFieldFromContent(classSource, "com.example.Config", "DEFAULT_TIMEOUT_MS"),
        )
        assertTrue(fieldResult.documentation.summary.contains("Default request timeout"))

        val enumSource = """
            package com.example;

            public enum BuildStatus {
                /** The build succeeded cleanly. */
                SUCCESS,
                /** The build failed during verification. */
                FAILURE
            }
        """.trimIndent()

        val enumResult = assertNotNull(
            inspector.inspectFieldFromContent(enumSource, "com.example.BuildStatus", "FAILURE"),
        )
        assertTrue(enumResult.documentation.summary.contains("failed during verification"))
    }

    @Test
    fun `inspects annotation members in annotation declarations`() {
        val source = """
            package com.example;

            /** Marks a pipeline step. */
            public @interface StepMarker {
                /** Primary step name. */
                String value();

                /** Whether the step runs asynchronously. */
                boolean async() default false;
            }
        """.trimIndent()

        val valueMember = assertNotNull(
            inspector.inspectAnnotationMemberFromContent(source, "com.example.StepMarker", "value"),
        )
        assertTrue(valueMember.documentation.summary.contains("Primary step name"))

        val asyncMember = assertNotNull(
            inspector.inspectAnnotationMemberFromContent(source, "com.example.StepMarker", "async"),
        )
        assertTrue(asyncMember.documentation.summary.contains("asynchronously"))
    }

    @Test
    fun `matches constructors and overloaded methods using JVM array descriptors`() {
        val source = """
            package com.example;

            public class ArrayMembers {
                /** Constructs from raw bytes. */
                public ArrayMembers(byte[] bytes) {}

                /** Constructs from character buffer. */
                public ArrayMembers(char[] chars) {}

                /** Formats primitive int array. */
                public static String toString(int[] values) { return ""; }

                /** Formats object array. */
                public static String toString(Object[] values) { return ""; }

                /** Formats 2D string matrix. */
                public static String toString(String[][] matrix) { return ""; }
            }
        """.trimIndent()

        val byteCtor = assertNotNull(
            inspector.inspectConstructorFromContent(source, "com.example.ArrayMembers", 1, listOf("[B")),
        )
        assertTrue(byteCtor.documentation.summary.contains("raw bytes"))

        val charCtor = assertNotNull(
            inspector.inspectConstructorFromContent(source, "com.example.ArrayMembers", 1, listOf("[C")),
        )
        assertTrue(charCtor.documentation.summary.contains("character buffer"))

        val intArr = assertNotNull(
            inspector.inspectMethodFromContent(source, "com.example.ArrayMembers", "toString", 1, listOf("[I")),
        )
        assertTrue(intArr.documentation.summary.contains("primitive int array"))

        val objArr = assertNotNull(
            inspector.inspectMethodFromContent(
                source,
                "com.example.ArrayMembers",
                "toString",
                1,
                listOf("[Ljava.lang.Object;"),
            ),
        )
        assertTrue(objArr.documentation.summary.contains("object array"))

        val matrixArr = assertNotNull(
            inspector.inspectMethodFromContent(
                source,
                "com.example.ArrayMembers",
                "toString",
                1,
                listOf("[[Ljava.lang.String;"),
            ),
        )
        assertTrue(matrixArr.documentation.summary.contains("2D string matrix"))
    }

    @Test
    fun `file-based inspection handles constructors, fields, enum constants, and annotation members`() {
        val sampleFile = tempDir.resolve("com/example/FileMembers.java")
        Files.createDirectories(sampleFile.parent)
        Files.writeString(sampleFile, FILE_MEMBERS_SOURCE, Charsets.UTF_8)

        val ctor = assertNotNull(inspector.inspectConstructor(sampleFile, "com.example.FileMembers", 1))
        assertTrue(ctor.documentation.summary.contains("Builds from label"))

        val field = assertNotNull(inspector.inspectField(sampleFile, "com.example.FileMembers", "VERSION"))
        assertTrue(field.documentation.summary.contains("Schema version"))

        val enumFile = tempDir.resolve("com/example/State.java")
        Files.writeString(enumFile, "package com.example;\npublic enum State { /** Active state. */ ACTIVE }\n")
        val enumConst = assertNotNull(inspector.inspectField(enumFile, "com.example.State", "ACTIVE"))
        assertTrue(enumConst.documentation.summary.contains("Active state"))

        val annoFile = tempDir.resolve("com/example/Tag.java")
        Files.writeString(annoFile, "package com.example;\npublic @interface Tag { /** Tag key. */ String key(); }\n")
        val annoMember = assertNotNull(inspector.inspectAnnotationMember(annoFile, "com.example.Tag", "key"))
        assertTrue(annoMember.documentation.summary.contains("Tag key"))
    }

    @Test
    fun `SourceNavigationService extracts real Groovydoc from Groovy source JARs and Java member docs`(): Unit =
        runBlocking {
            val binaryJar = createDemoSourceJarFixture()
            val service = SourceNavigationService(sourceExtractor = SourceJarExtractor(tempDir.resolve("extracted")))

            val groovyClassUri = URI.create("jar:${binaryJar.toUri()}!/com/example/GroovyHelper.class")
            val groovyClassResult = service.navigateToSource(groovyClassUri, "com.example.GroovyHelper")
            assertTrue(groovyClassResult is SourceNavigator.SourceResult.SourceLocation)
            val classDoc = assertNotNull(groovyClassResult.documentation)
            assertTrue(classDoc.summary.contains("Groovy helper class"))

            val groovyMethodResult = service.navigateToMethodSource(
                groovyClassUri,
                "com.example.GroovyHelper",
                "format",
                parameterCount = 1,
                parameterTypes = listOf("java.lang.String"),
            )
            assertTrue(groovyMethodResult is SourceNavigator.SourceResult.SourceLocation)
            val methodDoc = assertNotNull(groovyMethodResult.documentation)
            assertTrue(methodDoc.summary.contains("Formats the given label"))
            assertEquals("raw text", methodDoc.params["label"])

            val javaClassUri = URI.create("jar:${binaryJar.toUri()}!/com/example/JavaHelper.class")
            val fieldResult = service.navigateToFieldSource(javaClassUri, "com.example.JavaHelper", "MAX_RETRIES")
            assertTrue(fieldResult is SourceNavigator.SourceResult.SourceLocation)
            assertTrue(assertNotNull(fieldResult.documentation).summary.contains("Maximum retries"))

            val ctorResult = service.navigateToConstructorSource(
                javaClassUri,
                "com.example.JavaHelper",
                parameterCount = 1,
                parameterTypes = listOf("java.lang.String"),
            )
            assertTrue(ctorResult is SourceNavigator.SourceResult.SourceLocation)
            assertTrue(assertNotNull(ctorResult.documentation).summary.contains("custom prefix"))
        }

    @Test
    fun `erases class and method generic type parameters with lexical scoping`() {
        val addMatch = assertNotNull(
            inspector.inspectMethodFromContent(
                GENERIC_BOX_JAVA_SOURCE,
                "com.example.GenericBox",
                "add",
                parameterCount = 1,
                parameterTypes = listOf("java.lang.Number"),
            ),
        )
        assertTrue(addMatch.documentation.summary.contains("bounded numeric element"))

        val toArrayMatch = assertNotNull(
            inspector.inspectMethodFromContent(
                GENERIC_BOX_JAVA_SOURCE,
                "com.example.GenericBox",
                "toArray",
                parameterCount = 1,
                parameterTypes = listOf("[Ljava.lang.Object;"),
            ),
        )
        assertTrue(toArrayMatch.documentation.summary.contains("provided typed array"))

        val mixMatch = assertNotNull(
            inspector.inspectMethodFromContent(
                GENERIC_BOX_JAVA_SOURCE,
                "com.example.GenericBox",
                "mix",
                parameterCount = 2,
                parameterTypes = listOf("java.lang.Number", "java.lang.CharSequence"),
            ),
        )
        assertTrue(mixMatch.documentation.summary.contains("Method-level T shadows"))
    }

    @Test
    fun `prefers applicable varargs over incompatible fixed-arity overload and rejects type mismatch`() {
        // Varargs String... must beat incompatible fixed-arity log(int)
        val logVarargs = assertNotNull(
            inspector.inspectMethodFromContent(
                GENERIC_BOX_JAVA_SOURCE,
                "com.example.GenericBox",
                "log",
                parameterCount = 1,
                parameterTypes = listOf("java.lang.String"),
            ),
        )
        assertTrue(logVarargs.documentation.summary.contains("varargs messages"))

        // Supplied incompatible type must not fall back to fixed-arity onlyInt(int)
        assertNull(
            inspector.inspectMethodFromContent(
                GENERIC_BOX_JAVA_SOURCE,
                "com.example.GenericBox",
                "onlyInt",
                parameterCount = 1,
                parameterTypes = listOf("java.lang.String"),
            ),
        )

        // Sole varargs constructor must match at exact arity 1 without duplicating itself as ambiguous
        val varargsCtorSource = """
            package com.example;
            public class VarargsBox {
                /** Builds a box from varargs tags. */
                public VarargsBox(String... tags) {}
            }
        """.trimIndent()
        val varargsCtor = assertNotNull(
            inspector.inspectConstructorFromContent(varargsCtorSource, "com.example.VarargsBox", parameterCount = 1),
        )
        assertTrue(varargsCtor.documentation.summary.contains("varargs tags"))
    }

    @Test
    fun `propagates cancellation after parser entry and preserves JVM binary overloads`() {
        val sampleFile = tempDir.resolve("com/example/CancelMe.java")
        Files.createDirectories(sampleFile.parent)
        Files.writeString(sampleFile, FILE_MEMBERS_SOURCE, Charsets.UTF_8)

        // Cancel only after pre-file and post-read checks (inside CancellableSourceReader / AST walk)
        val ticks = AtomicInteger(0)
        assertFailsWith<CancellationException> {
            inspector.inspectField(sampleFile, "com.example.FileMembers", "VERSION") {
                if (ticks.incrementAndGet() >= 3) throw CancellationException("cancelled inside parser")
            }
        }
        assertTrue(ticks.get() >= 3, "Expected cancellation after entering parser, ticks=${ticks.get()}")

        // Binary-compatible JVM overloads must exist via reflection
        assertNotNull(JavaSourceInspector::class.java.getMethod("inspectClass", Path::class.java, String::class.java))
        assertNotNull(
            JavaSourceInspector::class.java.getMethod(
                "inspectMethod",
                Path::class.java,
                String::class.java,
                String::class.java,
            ),
        )
    }

    @Test
    fun `Groovy source matcher ignores local vars and strings, handles multi-decl lines and nested chains`() {
        val groovy = """
            package com.example

            class Other {
                static class Inner {
                    /** Wrong sibling inner class. */
                    static final int VALUE = 99
                }
            }

            class Outer {
                String fake = "class Inner { static final int VALUE = 0 }"

                void run() { int VALUE = 123 }

                void setValue(int VALUE) {}

                static class Inner { /** First overload. */ String m(int x) { "" }; /** Second overload. */ String m(String s) { s }
                    /** True inner field. */
                    static final int VALUE = 42
                }
            }
        """.trimIndent()

        // Method-body local `int VALUE = 123` and setter param `setValue(int VALUE)` must NOT match Outer.VALUE
        assertNull(findGroovyFieldMatchInContent(groovy, "com.example.Outer", "VALUE"))

        // Full nested chain Outer$Inner matches Outer's Inner, not Other's Inner
        val innerClassMatch = assertNotNull(findGroovyClassMatchInContent(groovy, "com.example.Outer\$Inner"))
        assertEquals(17, innerClassMatch.lineNumber)

        val innerField = assertNotNull(findGroovyFieldMatchInContent(groovy, "com.example.Outer\$Inner", "VALUE"))
        assertEquals(19, innerField.lineNumber)

        // Multiple declarations on the same line: second overload matches with its own column
        val secondOverload = assertNotNull(
            findGroovyMethodMatchInContent(groovy, "com.example.Outer\$Inner", "m", 1, listOf("java.lang.String")),
        )
        assertEquals(17, secondOverload.lineNumber)
        assertTrue(
            secondOverload.columnNumber > 60,
            "Expected column of second overload, got ${secondOverload.columnNumber}",
        )

        // Post-brace member doc on class declaration line must not be attributed as class documentation
        val classDoc = com.github.albertocavalcante.gvy.gls.documentation.DocExtractor.extractDocumentationAtLine(
            groovy,
            innerClassMatch.lineNumber,
            innerClassMatch.columnNumber,
        )
        assertTrue(classDoc.isEmpty(), "Inline member doc after `{` must not attach to class: $classDoc")
    }

    @Test
    fun `Groovy source matcher finds opts with bracketed defaults and after following slashy strings`() {
        val groovy = """
            package com.example

            class PatternHolder {
                def regexes(String s) {
                    def a = s =~ /\{(\w+)/
                    def b = s =~ /foo}/
                    def c = $/\{(\w+)/$
                    def d = $/foo}/$
                    [a, b, c, d]
                }

                /** Options method with list, map, and closure defaults. */
                void opts(String a, List b = [1, 2], Map m = [k: 1, v: 2], Closure fn = { x, y -> x }) {}

                /** Method after slashy strings and opts. */
                void after() {}
            }
        """.trimIndent()

        val optsMatch = assertNotNull(
            findGroovyMethodMatchInContent(
                content = groovy,
                className = "com.example.PatternHolder",
                methodName = "opts",
                parameterCount = 4,
                parameterTypes = listOf("java.lang.String", "java.util.List", "java.util.Map", "groovy.lang.Closure"),
            ),
        )
        assertEquals(13, optsMatch.lineNumber)

        val afterMatch = assertNotNull(
            findGroovyMethodMatchInContent(
                content = groovy,
                className = "com.example.PatternHolder",
                methodName = "after",
                parameterCount = 0,
                parameterTypes = emptyList(),
            ),
        )
        assertEquals(16, afterMatch.lineNumber)
    }

    @Test
    fun `Groovy source matcher handles angle operators in defaults and parameterized param annotations`() {
        val groovy = """
            package com.example

            class EdgeParams {
                void compare(boolean ok = a < b, String name) {}
                void shift(int mask = 1 << 4, String name) {}
                void spaceship(int cmp = a <=> b, String name) {}
                void annotated(@RequestParam(value = "id") String id) {}
            }
        """.trimIndent()

        fun assertMethodLine(methodName: String, parameterTypes: List<String>, expectedLine: Int) {
            val match = assertNotNull(
                findGroovyMethodMatchInContent(
                    groovy,
                    "com.example.EdgeParams",
                    methodName,
                    parameterTypes.size,
                    parameterTypes,
                ),
            )
            assertEquals(expectedLine, match.lineNumber)
        }

        assertMethodLine("compare", listOf("boolean", "java.lang.String"), 4)
        assertMethodLine("shift", listOf("int", "java.lang.String"), 5)
        assertMethodLine("spaceship", listOf("int", "java.lang.String"), 6)
        assertMethodLine("annotated", listOf("java.lang.String"), 7)
    }

    @Test
    fun `Groovy source JAR member lookup handles overloads, same-line docs, class scoping, and fallback lines`(): Unit =
        runBlocking {
            val binaryJar = createDemoSourceJarFixture()
            val service = SourceNavigationService(sourceExtractor = SourceJarExtractor(tempDir.resolve("extracted-g")))
            val groovyUri = URI.create("jar:${binaryJar.toUri()}!/com/example/GroovyHelper.class")

            // Overload filtering + same-line /** ... */ Groovydoc extraction
            val intOverload = service.navigateToMethodSource(
                groovyUri,
                "com.example.GroovyHelper",
                "format",
                parameterCount = 1,
                parameterTypes = listOf("int"),
            )
            assertTrue(intOverload is SourceNavigator.SourceResult.SourceLocation)
            assertTrue(assertNotNull(intOverload.documentation).summary.contains("numeric count"))

            // Inner-class field scoping: Outer.OUTER_ONLY must NOT match Outer$Inner.OUTER_ONLY
            val innerUri = URI.create("jar:${binaryJar.toUri()}!/com/example/GroovyHelper\$Inner.class")
            val innerField = service.navigateToFieldSource(innerUri, "com.example.GroovyHelper\$Inner", "VALUE")
            assertTrue(innerField is SourceNavigator.SourceResult.SourceLocation)
            assertTrue(assertNotNull(innerField.documentation).summary.contains("Inner constant"))

            val leakedOuter = service.navigateToFieldSource(innerUri, "com.example.GroovyHelper\$Inner", "OUTER_ONLY")
            assertTrue(leakedOuter is SourceNavigator.SourceResult.SourceLocation)
            assertNull(leakedOuter.documentation, "Outer field must not match inner class lookup")
            assertNotNull(leakedOuter.lineNumber, "Class-level fallback must preserve declaration line number")
        }

    @Test
    fun `switching artifact versions does not reuse stale extracted source from older JAR`(): Unit = runBlocking {
        val libDir = Files.createDirectories(tempDir.resolve("versioned-libs"))
        val jarV1 = libDir.resolve("demo-1.0.jar")
        val srcV1 = libDir.resolve("demo-1.0-sources.jar")
        val jarV2 = libDir.resolve("demo-2.0.jar")
        val srcV2 = libDir.resolve("demo-2.0-sources.jar")

        writeDemoJar(jarV1, emptyMap())
        writeDemoJar(
            srcV1,
            mapOf(
                "com/example/Api.java" to
                    "package com.example;\npublic class Api { /** V1 token. */ public static final int TOKEN = 1; }\n",
            ),
        )
        writeDemoJar(jarV2, emptyMap())
        writeDemoJar(
            srcV2,
            mapOf(
                "com/example/Api.java" to
                    "package com.example;\npublic class Api { /** V2 token. */ public static final int TOKEN = 2; }\n",
            ),
        )

        val noopResolver = object : SourceArtifactResolver {
            override val cacheDir: Path = tempDir
            override suspend fun resolveSourceJar(groupId: String, artifactId: String, version: String): Path? = null
            override fun isSourcesCached(groupId: String, artifactId: String, version: String): Boolean = false
        }
        val service = SourceNavigationService(
            sourceResolver = noopResolver,
            sourceExtractor = SourceJarExtractor(tempDir.resolve("extracted-ver")),
        )
        val r1 = service.navigateToFieldSource(
            URI.create("jar:${jarV1.toUri()}!/com/example/Api.class"),
            "com.example.Api",
            "TOKEN",
        )
        val r2 = service.navigateToFieldSource(
            URI.create("jar:${jarV2.toUri()}!/com/example/Api.class"),
            "com.example.Api",
            "TOKEN",
        )
        assertTrue(r1 is SourceNavigator.SourceResult.SourceLocation)
        assertTrue(r2 is SourceNavigator.SourceResult.SourceLocation)
        assertTrue(assertNotNull(r1.documentation).summary.contains("V1 token"))
        assertTrue(assertNotNull(r2.documentation).summary.contains("V2 token"))
    }

    private fun writeDemoJar(path: Path, entries: Map<String, String>) {
        JarOutputStream(Files.newOutputStream(path)).use { jar ->
            jar.putNextEntry(JarEntry("META-INF/MANIFEST.MF"))
            jar.write("Manifest-Version: 1.0\n".toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            for ((name, content) in entries) {
                jar.putNextEntry(JarEntry(name))
                jar.write(content.toByteArray(Charsets.UTF_8))
                jar.closeEntry()
            }
        }
    }

    private fun createDemoSourceJarFixture(): Path {
        val libDir = tempDir.resolve("libs")
        Files.createDirectories(libDir)
        val binaryJar = libDir.resolve("demo.jar")
        val sourceJar = libDir.resolve("demo-sources.jar")

        JarOutputStream(Files.newOutputStream(binaryJar)).use { jar ->
            jar.putNextEntry(JarEntry("META-INF/MANIFEST.MF"))
            jar.write("Manifest-Version: 1.0\n".toByteArray(Charsets.UTF_8))
            jar.closeEntry()
        }
        JarOutputStream(Files.newOutputStream(sourceJar)).use { jar ->
            jar.putNextEntry(JarEntry("com/example/GroovyHelper.groovy"))
            jar.write(GROOVY_HELPER_SOURCE.toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            jar.putNextEntry(JarEntry("com/example/JavaHelper.java"))
            jar.write(JAVA_HELPER_SOURCE.toByteArray(Charsets.UTF_8))
            jar.closeEntry()
        }
        return binaryJar
    }

    private companion object {
        val OVERLOADED_JAVA_SOURCE = """
            package com.example;

            import java.util.List;

            public class Overloaded {
                /**
                 * Formats a single string value.
                 * @param value text input
                 */
                public String format(String value) { return value; }

                /**
                 * Formats a numeric count.
                 * @param count numeric input
                 */
                public String format(int count) { return Integer.toString(count); }

                /**
                 * Formats a list of items with varargs suffixes.
                 * @param items list items
                 * @param suffixes optional suffixes
                 */
                public String format(List<String> items, Object... suffixes) { return ""; }
            }
        """.trimIndent()

        val GROOVY_HELPER_SOURCE = """
            package com.example

            /**
             * Groovy helper class from a source JAR.
             */
            class GroovyHelper {
                /** Outer-only constant. */
                static final int OUTER_ONLY = 1

                /// Formats the given label.
                /// @param label raw text
                String format(String label) { label }

                /** Formats a numeric count. */ String format(int count) { count.toString() }

                static class Inner {
                    /** Inner constant. */
                    static final int VALUE = 42
                }
            }
        """.trimIndent()

        val JAVA_HELPER_SOURCE = """
            package com.example;

            public class JavaHelper {
                /** Maximum retries. */
                public static final int MAX_RETRIES = 3;

                /** Creates a helper with a custom prefix. */
                public JavaHelper(String prefix) {}
            }
        """.trimIndent()

        val FILE_MEMBERS_SOURCE = """
            package com.example;

            public class FileMembers {
                /** Schema version constant. */
                public static final int VERSION = 2;

                /** Builds from label. */
                public FileMembers(String label) {}
            }
        """.trimIndent()

        val GENERIC_BOX_JAVA_SOURCE = """
            package com.example;

            public class GenericBox<T extends Number, U extends T> {
                /** Adds a bounded numeric element. */
                public void add(T value) {}

                /** Adds a string element. */
                public void add(String value) {}

                /** Copies elements into the provided typed array. */
                public <E> E[] toArray(E[] target) { return target; }

                /** Copies elements into an integer array. */
                public int[] toArray(int[] target) { return target; }

                /** Method-level T shadows class T without altering class-level U bound (Number). */
                public <T extends CharSequence> void mix(U first, T second) {}

                /** Competing overload with two CharSequence parameters. */
                public void mix(CharSequence first, CharSequence second) {}

                /** Logs an integer code. */
                public void log(int code) {}

                /** Logs varargs messages. */
                public void log(String... messages) {}

                /** Accepts only an integer. */
                public void onlyInt(int value) {}
            }
        """.trimIndent()
    }
}
