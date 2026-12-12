// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import com.github.albertocavalcante.groovyparser.TrustedGroovyCore
import groovy.lang.Closure
import groovy.lang.GroovyObject
import org.codehaus.groovy.runtime.DefaultGroovyMethods
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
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
 * The project classpath loader shares only the JDK, and the server's Groovy core when the project has no Groovy, with
 * the server (#2596). The jars are compiled here from source, or are the server's own Groovy jar, so the test needs no
 * network and no published artifact.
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

    @Test
    fun `a project class extending a Groovy core type reflects through the server's core when the project has none`() {
        val projectJar = jar(
            "script-project",
            "com.example.ProjectScript" to """
                package com.example;
                public class ProjectScript extends groovy.lang.Script {
                    @Override
                    public Object run() { return null; }
                }
            """,
            classpath = listOf(serverGroovyJar),
        )
        val service = service(projectJar)

        val methodNames = service.getMethods("com.example.ProjectScript").map { it.name }

        assertTrue("run" in methodNames, "the project's own member: $methodNames")
        assertTrue("getBinding" in methodNames, "a member inherited from the server's Groovy core: $methodNames")
    }

    @Test
    fun `a project's class in a Groovy module package wins over the server's copy`() {
        val serverCopy = serverLoader.loadClass(GROOVY_MODULE_CLASS)
        val projectJar = jar(
            "groovydoc-project",
            GROOVY_MODULE_CLASS to """
                package org.codehaus.groovy.tools.groovydoc;
                public class GroovyDocTool {
                    public static String projectModuleMarker() { return "project"; }
                }
            """,
        )
        val service = service(projectJar)

        val methodNames = service.getMethods(GROOVY_MODULE_CLASS).map { it.name }

        assertTrue("projectModuleMarker" in methodNames, "the project's member is offered: $methodNames")
        assertNotSame(serverCopy, service.loadClass(GROOVY_MODULE_CLASS))
    }

    @Test
    fun `the server's Groovy modules outside core do not resolve for a project without Groovy`() {
        val plain = jar("module-free", "com.example.Plain" to "package com.example; public class Plain {}")
        val service = service(plain)

        assertNotNull(serverLoader.loadClass(GROOVY_MODULE_CLASS), "precondition: the server bundles groovy-groovydoc")
        assertNull(service.loadClass(GROOVY_MODULE_CLASS))
    }

    @Test
    fun `the server's Groovy core comes from the trusted index when the server packages one`() {
        assertTrue(TrustedGroovyCore.isAvailable, "precondition: the test runtime's Groovy jar is a trusted core")
        assertSame(Closure::class.java, serverGroovyCoreClass(Closure::class.java.name))
        assertNull(serverGroovyCoreClass(GROOVY_MODULE_CLASS), "a Groovy module outside core is not in the index")
    }

    @Test
    fun `without a trusted core index the server's own Groovy loader supplies Groovy classes`() {
        val closure = serverGroovyCoreClass(Closure::class.java.name, trustedCoreAvailable = false)

        assertSame(Closure::class.java, closure)
        assertNull(serverGroovyCoreClass("groovy.lang.NoSuchType", trustedCoreAvailable = false))
    }

    @Test
    fun `the GDK index reads the project's own Groovy jar`() {
        val service = service(serverGroovyJar)

        val projectGdk = assertNotNull(service.loadClass(DefaultGroovyMethods::class.java.name))
        assertNotSame(DefaultGroovyMethods::class.java, projectGdk, "the GDK class comes from the project's jar")

        val provider = GroovyGdkProvider(service)
        provider.initialize()
        val stringExtensions = provider.getMethodsForType("java.lang.String")
        assertTrue(
            stringExtensions.any { it.originClass == "StringGroovyMethods" },
            "the index holds the project's GDK: ${stringExtensions.take(5)}",
        )
    }

    private fun service(vararg classpath: Path): ClasspathService =
        ClasspathService().also(services::add).apply { updateClasspath(classpath.toList()) }

    /**
     * A jar named [name] holding the classes compiled from [sources] (fully qualified name to Java source) against
     * [classpath].
     */
    private fun jar(name: String, vararg sources: Pair<String, String>, classpath: List<Path> = emptyList()): Path {
        val classes = compile(name, *sources, classpath = classpath)
        val entries = Files.walk(classes).use { paths ->
            paths.asSequence()
                .filter { it.toString().endsWith(".class") }
                .associateBy { classes.relativize(it).joinToString("/") }
        }
        return writeJar(name, entries)
    }

    private fun compile(name: String, vararg sources: Pair<String, String>, classpath: List<Path> = emptyList()): Path {
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "A JDK compiler is required" }
        val sourceRoot = Files.createDirectories(tempDir.resolve("$name/src"))
        val classes = Files.createDirectories(tempDir.resolve("$name/classes"))
        val files = sources.map { (className, source) ->
            val file = sourceRoot.resolve(className.replace('.', '/') + ".java")
            Files.createDirectories(file.parent)
            Files.writeString(file, source.trimIndent())
        }
        val classpathArguments = when {
            classpath.isEmpty() -> emptyList()
            else -> listOf("-cp", classpath.joinToString(File.pathSeparator))
        }
        val arguments = listOf("-d", classes.toString()) + classpathArguments + files.map { it.toString() }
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

        /** A class of a Groovy module outside core (groovy-groovydoc) that the server bundles. */
        const val GROOVY_MODULE_CLASS = "org.codehaus.groovy.tools.groovydoc.GroovyDocTool"

        val serverLoader: ClassLoader = ClasspathService::class.java.classLoader

        /** The server's own Groovy jar: a real Groovy SDK a project could carry, available offline. */
        val serverGroovyJar: Path = Path.of(GroovyObject::class.java.protectionDomain.codeSource.location.toURI())
            .also { check(Files.isRegularFile(it)) { "Groovy is expected to load from a jar: $it" } }
    }
}
