// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Reflecting over a project jar through [ClasspathService] must not run the jar's static initialisers: neither the
 * class's own, nor that of an enum named by one of its annotations. Each initialiser of the fixture writes a marker
 * file; the fixture class has a varargs method, whose display once asked the class for an annotation.
 */
class ClasspathServiceInitialiserTest {
    @TempDir
    lateinit var tempDir: Path

    @AfterEach
    fun clearProperty() {
        System.clearProperty(MARKERS)
    }

    private fun fixtureJar(): Path {
        val classes = Files.createDirectories(tempDir.resolve("classes"))
        val sources = Files.createDirectories(tempDir.resolve("java").resolve("probe"))
        SOURCES.forEach { (name, text) -> sources.resolve("$name.java").writeText(text) }
        val arguments = listOf("-proc:none", "-d", classes.toString()) +
            SOURCES.keys.map { sources.resolve("$it.java").toString() }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *arguments.toTypedArray()))
        val jar = tempDir.resolve("probe.jar")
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

    @Test
    fun `loading a class and listing its members runs no static initialiser of the jar`() {
        val markers = Files.createDirectories(tempDir.resolve("markers"))
        System.setProperty(MARKERS, markers.toString())
        val service = ClasspathService(
            object : ClasspathIndex {
                override fun index(classpathEntries: List<String>) = emptyList<IndexedClass>()
            },
        )
        try {
            service.updateClasspath(listOf(fixtureJar()))

            for (type in listOf("probe.Plain", "probe.Level")) {
                assertNotNull(service.loadClass(type), type)
                service.getFields(type)
                assertEquals(emptyList(), markers.listDirectoryEntries().map { it.name }, "after getFields($type)")
                val methods = service.getMethods(type)
                assertEquals(emptyList(), markers.listDirectoryEntries().map { it.name }, "after getMethods($type)")
                assertEquals(true, methods.isNotEmpty(), type)
            }
        } finally {
            // Releases the jar, which the temporary directory cannot delete on Windows while it is open.
            service.close()
        }
    }

    private companion object {
        const val MARKERS = "gvy.test.classpath-service.markers"
        val SOURCES = linkedMapOf(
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
            "Level" to """
                package probe;
                public enum Level {
                    LOW, HIGH;
                    static { Marker.touch("enum-clinit"); }
                }
            """.trimIndent(),
            "Tag" to """
                package probe;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface Tag { Level value(); }
            """.trimIndent(),
            "Plain" to """
                package probe;
                @Tag(Level.HIGH)
                public class Plain {
                    public static final String NAME = Marker.class.getName();
                    static { Marker.touch("class-clinit"); }
                    public Plain() {}
                    public void varargs(String... values) {}
                    public static int count() { return 1; }
                }
            """.trimIndent(),
        )
    }
}
