// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Hostile or odd user-classpath classes must not break varargs display (#1418). */
class ClasspathVarargsRobustnessTest {
    /** A class with `static void run(<param>)`, flagged ACC_VARARGS whatever [param] is. */
    private fun classBytes(name: String, param: String): ByteArray = ClassWriter(0).apply {
        visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
        visitSource("Fixture.java", null)
        visitMethod(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_VARARGS,
            "run",
            "($param)V",
            null,
            null,
        ).apply {
            visitCode()
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 1)
            visitEnd()
        }
        visitEnd()
    }.toByteArray()

    /** Defines [name] from [bytes] but serves [resource] bytes when something reads the class file back. */
    private class FixtureLoader(
        private val name: String,
        private val bytes: ByteArray,
        private val resource: ByteArray,
    ) : ClassLoader(ClasspathVarargsRobustnessTest::class.java.classLoader) {
        override fun findClass(className: String): Class<*> =
            if (className == name) defineClass(className, bytes, 0, bytes.size) else super.findClass(className)

        override fun getResourceAsStream(resourceName: String): InputStream? =
            if (resourceName == name.replace('.', '/') + ".class") ByteArrayInputStream(resource) else null
    }

    @Test
    fun `malformed class bytes read as not Groovy instead of throwing`() {
        val bytes = classBytes("Malformed", "[Ljava/lang/String;")
        // Valid header and constant pool, corrupted member tables: ASM fails with a runtime exception that is
        // neither an IOException nor an IllegalArgumentException.
        val truncated = bytes.copyOf().also { corrupt ->
            (corrupt.size - 40 until corrupt.size).forEach {
                corrupt[it] =
                    0x7F
            }
        }
        val type = FixtureLoader("Malformed", bytes, truncated).loadClass("Malformed")
        val run = type.getMethod("run", Array<String>::class.java)

        assertEquals(listOf("String..."), run.displayParameterTypes())
        assertEquals(listOf("String..."), run.displayParameterTypes(), "the answer is cached and stable")
    }

    @Test
    fun `a varargs flag on a non-array last parameter does not throw`() {
        val bytes = classBytes("NotAnArray", "Ljava/lang/String;")
        val type = FixtureLoader("NotAnArray", bytes, bytes).loadClass("NotAnArray")
        val run = type.getMethod("run", String::class.java)

        assertEquals(listOf("String"), run.displayParameterTypes())
    }

    /** An interface carrying `@Trait` and no `SourceFile` attribute, with an abstract varargs `run(String[])`. */
    private fun traitBytes(name: String): ByteArray = ClassWriter(0).apply {
        val access = Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT
        visit(Opcodes.V17, access, name, null, "java/lang/Object", null)
        visitAnnotation("Lgroovy/transform/Trait;", true).visitEnd()
        visitMethod(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT or Opcodes.ACC_VARARGS,
            "run",
            "([Ljava/lang/String;)V",
            null,
            null,
        ).visitEnd()
        visitEnd()
    }.toByteArray()

    @Test
    fun `a trait is recognised as Groovy-compiled from its class file`() {
        val bytes = traitBytes("SomeTrait")
        val type = FixtureLoader("SomeTrait", bytes, bytes).loadClass("SomeTrait")
        val run = type.getMethod("run", Array<String>::class.java)

        assertEquals(listOf("String[]"), run.displayParameterTypes())
    }

    /**
     * Listing a varargs method of a user class must not run that class path's code. Asking the declaring class for
     * an annotation makes the JDK build all of its annotations, which initialises the enums their members name.
     */
    @Test
    fun `displaying a varargs method does not initialise an enum named by the class's annotations`(
        @TempDir directory: Path,
    ) {
        val sources = Files.createDirectories(directory.resolve("src").resolve("fixture"))
        val classes = Files.createDirectories(directory.resolve("classes"))
        ENUM_FIXTURE.forEach { (name, text) -> sources.resolve("$name.java").writeText(text) }
        val arguments = listOf("-proc:none", "-d", classes.toString()) +
            ENUM_FIXTURE.keys.map { sources.resolve("$it.java").toString() }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *arguments.toTypedArray()))

        System.clearProperty(ENUM_INITIALISED)
        try {
            URLClassLoader(arrayOf(classes.toUri().toURL()), javaClass.classLoader).use { loader ->
                val varargs = loader.loadClass("fixture.Tagged").getMethod("varargs", Array<String>::class.java)

                assertEquals(listOf("String..."), varargs.displayParameterTypes())
                assertNull(System.getProperty(ENUM_INITIALISED), "the enum's static initialiser ran")
            }
        } finally {
            System.clearProperty(ENUM_INITIALISED)
        }
    }

    private companion object {
        const val ENUM_INITIALISED = "gvy.test.varargs.enum-initialised"
        val ENUM_FIXTURE = mapOf(
            "Level" to """
                package fixture;
                public enum Level {
                    LOW, HIGH;
                    static { System.setProperty("$ENUM_INITIALISED", "true"); }
                }
            """.trimIndent(),
            "Tag" to """
                package fixture;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface Tag { Level value(); }
            """.trimIndent(),
            "Tagged" to """
                package fixture;
                @Tag(Level.HIGH)
                public class Tagged {
                    public void varargs(String... values) {}
                }
            """.trimIndent(),
        )
    }
}
