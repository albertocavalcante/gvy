// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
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

            val groovyClassUri = URI.create("jar:file://${binaryJar.toAbsolutePath()}!/com/example/GroovyHelper.class")
            val groovyClassResult = service.navigateToSource(groovyClassUri, "com.example.GroovyHelper")
            assertTrue(groovyClassResult is SourceNavigator.SourceResult.SourceLocation)
            assertTrue(groovyClassResult.documentation?.summary?.contains("Groovy helper class") == true)

            val groovyMethodResult = service.navigateToMethodSource(
                groovyClassUri,
                "com.example.GroovyHelper",
                "format",
            )
            assertTrue(groovyMethodResult is SourceNavigator.SourceResult.SourceLocation)
            assertTrue(groovyMethodResult.documentation?.summary?.contains("Formats the given label") == true)
            assertEquals("raw text", groovyMethodResult.documentation?.params?.get("label"))

            val javaClassUri = URI.create("jar:file://${binaryJar.toAbsolutePath()}!/com/example/JavaHelper.class")
            val fieldResult = service.navigateToFieldSource(javaClassUri, "com.example.JavaHelper", "MAX_RETRIES")
            assertTrue(fieldResult is SourceNavigator.SourceResult.SourceLocation)
            assertTrue(fieldResult.documentation?.summary?.contains("Maximum retries") == true)

            val ctorResult = service.navigateToConstructorSource(
                javaClassUri,
                "com.example.JavaHelper",
                parameterCount = 1,
                parameterTypes = listOf("java.lang.String"),
            )
            assertTrue(ctorResult is SourceNavigator.SourceResult.SourceLocation)
            assertTrue(ctorResult.documentation?.summary?.contains("custom prefix") == true)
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
                /// Formats the given label.
                /// @param label raw text
                String format(String label) { label }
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
    }
}
