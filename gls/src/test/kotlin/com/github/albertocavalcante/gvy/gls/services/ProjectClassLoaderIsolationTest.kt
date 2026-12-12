// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import groovy.lang.Closure
import org.codehaus.groovy.runtime.DefaultGroovyMethods
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.streams.asSequence
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The project classpath loader shares only the JDK, and the Groovy runtime when the project has none, with the server
 * (#2596). The jars are compiled here from source, so the test needs no network and no published artifact.
 */
class ProjectClassLoaderIsolationTest {
    @TempDir
    lateinit var tempDir: Path

    private val services = mutableListOf<ClasspathService>()

    @AfterEach
    fun closeServices() {
        services.forEach(ClasspathService::close)
    }

    @Test
    fun `a project's copy of a library the server bundles wins over the server's copy`() {
        val serverCopy = serverLoader.loadClass(BUNDLED_CLASS)
        assertTrue(serverCopy.methods.any { it.name == "getLogger" }, "precondition: the server bundles SLF4J")
        val projectJar = jar(
            "slf4j-project",
            BUNDLED_CLASS to """
                package org.slf4j;
                public final class LoggerFactory {
                    public static String projectVersionMarker() { return "project"; }
                }
            """,
        )
        val service = service(projectJar)

        val methodNames = service.getMethods(BUNDLED_CLASS).map { it.name }

        assertTrue("projectVersionMarker" in methodNames, "the project's member is offered: $methodNames")
        assertTrue("getLogger" !in methodNames, "the server's member is not offered: $methodNames")
        assertNotSame(serverCopy, service.loadClass(BUNDLED_CLASS))
    }

    @Test
    fun `a library the server bundles does not resolve for a project without it`() {
        val unrelated = jar("unrelated", "com.example.Unrelated" to "package com.example; public class Unrelated {}")
        val service = service(unrelated)

        assertNotNull(service.loadClass("com.example.Unrelated"))
        assertNull(service.loadClass(BUNDLED_CLASS))
        assertEquals(emptyList(), service.getMethods(BUNDLED_CLASS))
        assertNull(service.loadClass("org.eclipse.lsp4j.Position"))
        assertSame(String::class.java, service.loadClass("java.lang.String"), "the JDK is shared")
    }

    @Test
    fun `with no project classpath only the JDK and the Groovy runtime resolve`() {
        val service = ClasspathService().also(services::add)

        assertNull(service.loadClass(BUNDLED_CLASS))
        assertNull(service.loadClass("org.eclipse.lsp4j.Position"))
        assertSame(String::class.java, service.loadClass("java.lang.String"))
        assertSame(DefaultGroovyMethods::class.java, service.loadClass(DefaultGroovyMethods::class.java.name))
    }

    @Test
    fun `a project without Groovy resolves the Groovy runtime from the server`() {
        val service = service(jar("no-groovy", "com.example.Plain" to "package com.example; public class Plain {}"))

        assertSame(Closure::class.java, service.loadClass(Closure::class.java.name))
        assertSame(DefaultGroovyMethods::class.java, service.loadClass(DefaultGroovyMethods::class.java.name))
    }

    @Test
    fun `a project that carries Groovy sees only its own Groovy`() {
        val projectGroovy = jar(
            "groovy-project",
            "groovy.lang.GroovyObject" to """
                package groovy.lang;
                public interface GroovyObject {
                    String projectGroovyMarker();
                }
            """,
        )
        val service = service(projectGroovy)

        val methodNames = service.getMethods("groovy.lang.GroovyObject").map { it.name }

        assertEquals(listOf("projectGroovyMarker"), methodNames)
        assertNull(service.loadClass(Closure::class.java.name), "the server's Groovy must not fill in the project's")
    }

    @Test
    fun `a project class that fails to link degrades to no class instead of failing the request`() {
        val classes = compile(
            "linked",
            "com.example.Base" to "package com.example; public class Base {}",
            "com.example.Sub" to "package com.example; public class Sub extends Base {}",
        )
        // The dependency changed incompatibly after Sub was compiled: Base is now an interface.
        val changed = compile("changed", "com.example.Base" to "package com.example; public interface Base {}")
        val projectJar = writeJar(
            "incompatible",
            mapOf(
                "com/example/Sub.class" to classes.resolve("com/example/Sub.class"),
                "com/example/Base.class" to changed.resolve("com/example/Base.class"),
            ),
        )
        val service = service(projectJar)

        assertNull(service.loadClass("com.example.Sub"))
        assertEquals(emptyList(), service.getMethods("com.example.Sub"))
        assertEquals(emptyList(), service.getFields("com.example.Sub"))
    }

    private fun service(vararg classpath: Path): ClasspathService =
        ClasspathService().also(services::add).apply { updateClasspath(classpath.toList()) }

    /** A jar named [name] holding the classes compiled from [sources] (fully qualified name to Java source). */
    private fun jar(name: String, vararg sources: Pair<String, String>): Path {
        val classes = compile(name, *sources)
        val entries = Files.walk(classes).use { paths ->
            paths.asSequence()
                .filter { it.toString().endsWith(".class") }
                .associateBy { classes.relativize(it).joinToString("/") }
        }
        return writeJar(name, entries)
    }

    private fun compile(name: String, vararg sources: Pair<String, String>): Path {
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "A JDK compiler is required" }
        val sourceRoot = Files.createDirectories(tempDir.resolve("$name/src"))
        val classes = Files.createDirectories(tempDir.resolve("$name/classes"))
        val files = sources.map { (className, source) ->
            val file = sourceRoot.resolve(className.replace('.', '/') + ".java")
            Files.createDirectories(file.parent)
            Files.writeString(file, source.trimIndent())
        }
        val arguments = listOf("-d", classes.toString()) + files.map { it.toString() }
        check(compiler.run(null, null, null, *arguments.toTypedArray()) == 0) { "Failed to compile $name" }
        return classes
    }

    private fun writeJar(name: String, entries: Map<String, Path>): Path {
        val jar = tempDir.resolve("$name.jar")
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            entries.forEach { (entryName, file) ->
                out.putNextEntry(JarEntry(entryName))
                Files.copy(file, out)
                out.closeEntry()
            }
        }
        return jar
    }

    private companion object {
        /** A class the server bundles (SLF4J, through Logback) that a project may also depend on in another version. */
        const val BUNDLED_CLASS = "org.slf4j.LoggerFactory"

        val serverLoader: ClassLoader = ClasspathService::class.java.classLoader
    }
}
