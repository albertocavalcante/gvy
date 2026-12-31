// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.services.ClasspathIndex
import com.github.albertocavalcante.gvy.gls.services.ClasspathService
import com.github.albertocavalcante.gvy.gls.services.GroovyGdkProvider
import com.github.albertocavalcante.gvy.gls.services.IndexedClass
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import io.mockk.every
import io.mockk.mockk
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ArgumentListExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.control.SourceUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Hover reads the hierarchy of project classes to rank overloads. It must do so without running project code: the
 * fixture's enum, named by annotation members and an annotation default, writes a marker file when it initialises.
 */
class MethodCallMetadataInitialiserTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var markers: Path
    private lateinit var classpath: ClasspathService

    @BeforeEach
    fun setUp() {
        markers = Files.createDirectories(tempDir.resolve("markers"))
        System.setProperty(MARKERS, markers.toString())
        val classes = Files.createDirectories(tempDir.resolve("classes"))
        val sources = Files.createDirectories(tempDir.resolve("java").resolve("fixture"))
        SOURCES.forEach { (name, text) -> sources.resolve("$name.java").writeText(text) }
        val arguments = listOf("-proc:none", "-parameters", "-d", classes.toString()) +
            SOURCES.keys.map { sources.resolve("$it.java").toString() }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *arguments.toTypedArray()))
        // A class path may register global AST transforms; reading a class for hover must not go looking for them.
        Files.createDirectories(classes.resolve("META-INF/services"))
            .resolve("org.codehaus.groovy.transform.ASTTransformation").writeText("fixture.Subject\n")
        classpath = ClasspathService(
            object : ClasspathIndex {
                override fun index(classpathEntries: List<String>) = emptyList<IndexedClass>()
            },
        )
        classpath.updateClasspath(listOf(classes))
    }

    @AfterEach
    fun tearDown() {
        System.clearProperty(MARKERS)
        classpath.close()
    }

    @Test
    fun `inherited annotated project method is resolved without initialising its annotation enums`() {
        val gdk = mockk<GroovyGdkProvider> {
            every { getQualifiedMethodsForType(any()) } returns emptyList()
        }
        val semantic = mockk<GroovySemantics> {
            every { resolveType(any(), any()) } returns SemanticType.Known("fixture.Child")
        }
        val resolver = MethodCallMetadataResolver(classpath, gdk, semantic)
        val call = MethodCallExpression(
            VariableExpression("child"),
            "tagged",
            ArgumentListExpression(listOf(ConstantExpression("text"))),
        ).apply { isImplicitThis = false }

        val module = ModuleNode(SourceUnit.create("Child.groovy", ""))
        val metadata = assertNotNull(resolver.resolveMethodCall(call, module))

        assertEquals("fixture.Subject", metadata.declaringClass)
        assertEquals("void tagged(String arg)", metadata.signature)
        val fired = markers.listDirectoryEntries().map { it.name }
        assertEquals(emptyList(), fired, "project code ran while hover read the class: $fired")
    }

    private companion object {
        const val MARKERS = "gvy.test.method-call-metadata.markers"

        val SOURCES = linkedMapOf(
            "Mode" to """
                package fixture;
                public enum Mode {
                    A, B;
                    static {
                        try {
                            java.nio.file.Files.writeString(
                                java.nio.file.Path.of(System.getProperty("$MARKERS"), "enum-clinit"), "ran");
                        } catch (java.io.IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }
                }
            """.trimIndent(),
            "Tag" to """
                package fixture;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                public @interface Tag {
                    Mode value() default Mode.A;
                }
            """.trimIndent(),
            "Marked" to """
                package fixture;
                @Tag(Mode.B)
                public interface Marked {
                    void run();
                }
            """.trimIndent(),
            "Subject" to """
                package fixture;
                @Tag(Mode.B)
                public class Subject implements Marked {
                    @Tag(Mode.B) public String annotatedField;
                    public Subject() {}
                    @Tag(Mode.B) public Subject(@Tag(Mode.B) String first) {}
                    @Tag(Mode.B) public void tagged(@Tag(Mode.B) String arg) {}
                    public void tagged(Object arg) {}
                    public void run() {}
                }
            """.trimIndent(),
            "Child" to """
                package fixture;
                public class Child extends Subject {
                    public Child() {}
                }
            """.trimIndent(),
        )
    }
}
