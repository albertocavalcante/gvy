// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.ast.types.Position
import com.github.albertocavalcante.groovyparser.ast.visitor.RecursiveAstVisitor
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParserSeverity
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GroovyParserFacadeTest {

    private val parser = GroovyParserFacade()

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `parse valid groovy snippet`() {
        val code = """
            class Greeting {
                String message() { "hi" }
            }
        """.trimIndent()

        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///Greeting.groovy"),
                content = code,
            ),
        )

        assertTrue(result.isSuccessful)
        assertNotNull(result.ast)
        assertEquals(0, result.diagnostics.size)
    }

    @Test
    fun `parse invalid groovy snippet emits diagnostics`() {
        val code = """
            class Broken {
                void brokenMethod( {
            }
        """.trimIndent()

        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///Broken.groovy"),
                content = code,
            ),
        )

        assertTrue(result.diagnostics.isNotEmpty())
        assertTrue(result.diagnostics.any { it.severity == ParserSeverity.ERROR })
    }

    @Test
    fun `parse retries at conversion when compilation fails without diagnostics`() {
        val code = """
            import com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest

            class BaseTest extends DeclarativePipelineTest {
            }
        """.trimIndent()

        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///BaseTest.groovy"),
                content = code,
            ),
        )

        assertNotNull(result.ast)
        assertTrue(
            result.diagnostics.none { it.message.startsWith("Compilation failed:") },
            "Expected retry to avoid generic compilation failure diagnostics",
        )
        assertTrue(result.ast.classes.any { it.nameWithoutPackage == "BaseTest" })
    }

    @Test
    fun `workspace sources are added to compilation unit`() {
        val extraSource = tempDir.resolve("Extra.groovy").toFile()
        extraSource.writeText(
            """
            class ExtraSource {
                String value = "ok"
            }
            """.trimIndent(),
        )

        val code = """
            class UsesExtra {
                ExtraSource ref = new ExtraSource()
            }
        """.trimIndent()

        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///UsesExtra.groovy"),
                content = code,
                workspaceSources = listOf(extraSource.toPath()),
            ),
        )

        assertTrue(result.isSuccessful)
        assertNotNull(result.ast)
        assertEquals(0, result.diagnostics.size)
    }

    @Test
    fun `open sources let a file use classes from another unsaved file`() {
        val request = ParseRequest(
            uri = URI.create("file:///w/UsesBuffer.groovy"),
            content = """
                class UsesBuffer {
                    OnlyInBuffer ref = new OnlyInBuffer()
                }
            """.trimIndent(),
            compilePhase = Phases.CANONICALIZATION,
        )
        val withoutBuffer = parser.parse(request)
        assertTrue(
            withoutBuffer.diagnostics.any { it.message.contains("OnlyInBuffer") },
            "Without the buffer the class should be unresolved: ${withoutBuffer.diagnostics}",
        )

        val result = parser.parse(
            request.copy(openSources = mapOf(URI.create("file:///w/OnlyInBuffer.groovy") to "class OnlyInBuffer {}")),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
        assertEquals(request.sourceUnitName, result.ast?.context?.name)
    }

    @Test
    fun `an open buffer replaces its on-disk copy instead of declaring its classes twice`() {
        val onDisk = tempDir.resolve("Shared.groovy")
        onDisk.toFile().writeText("class Shared { String saved }")
        val request = ParseRequest(
            uri = URI.create("file:///w/UsesShared.groovy"),
            content = "class UsesShared { Shared ref }",
            workspaceSources = listOf(onDisk),
            compilePhase = Phases.CANONICALIZATION,
        )
        assertEquals(emptyList(), parser.parse(request).diagnostics.map { it.message })

        val result = parser.parse(
            request.copy(openSources = mapOf(onDisk.toUri() to "class Shared { String unsaved }")),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
    }

    @Test
    fun `an open buffer with a syntax error does not cost this file its AST or show its error`() {
        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///w/Healthy.groovy"),
                content = "class Healthy { String name }",
                openSources = mapOf(URI.create("file:///w/MidEdit.groovy") to "class MidEdit { void foo( {"),
                compilePhase = Phases.CANONICALIZATION,
            ),
        )

        assertNotNull(result.ast)
        assertTrue(result.ast.classes.any { it.nameWithoutPackage == "Healthy" })
        assertEquals(emptyList(), result.diagnostics.map { it.message })
    }

    @Test
    fun `a failing open buffer is dropped while healthy buffers still resolve`() {
        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///w/UsesHelper.groovy"),
                content = "class UsesHelper { Helper ref = new Helper() }",
                openSources = mapOf(
                    URI.create("file:///w/Helper.groovy") to "class Helper {}",
                    URI.create("file:///w/Typing.groovy") to "class Typing { NoSuchTypeYet field }",
                ),
                compilePhase = Phases.CANONICALIZATION,
            ),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
        // Type resolution survived: compiled past CONVERSION, so the field type is the resolved class.
        val field = result.ast?.classes?.single { it.nameWithoutPackage == "UsesHelper" }?.getField("ref")
        assertEquals("Helper", field?.type?.name)
        assertTrue(
            field?.type?.redirect()?.isPrimaryClassNode == true,
            "Helper should resolve to the buffer's class, not stay a CONVERSION placeholder",
        )
    }

    @Test
    fun `a buffer replaces its disk copy even when the editor encodes the URI differently`() {
        // VS Code percent-encodes parentheses; Path.toUri() leaves them as they are.
        val dir = Files.createDirectories(tempDir.resolve("Proj (2)"))
        val onDisk = dir.resolve("Shared.groovy")
        onDisk.toFile().writeText("class Shared { String saved }")
        val editorUri = URI.create(onDisk.toUri().toString().replace("(", "%28").replace(")", "%29"))
        assertTrue(editorUri != onDisk.toUri())

        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///w/UsesShared.groovy"),
                content = "class UsesShared { Shared ref }",
                workspaceSources = listOf(onDisk),
                openSources = mapOf(editorUri to "class Shared { String unsaved }"),
                compilePhase = Phases.CANONICALIZATION,
            ),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
    }

    @Test
    fun `requested target replaces its own disk copy even when the editor encodes the URI differently`() {
        // VS Code percent-encodes parentheses; Path.toUri() leaves them as they are.
        val dir = Files.createDirectories(tempDir.resolve("Proj (2)"))
        val onDisk = dir.resolve("Target.groovy")
        onDisk.toFile().writeText("class Target { String saved }")
        val editorUri = URI.create(onDisk.toUri().toString().replace("(", "%28").replace(")", "%29"))
        assertTrue(editorUri != onDisk.toUri())

        val result = parser.parse(
            ParseRequest(
                uri = editorUri,
                content = "class Target { String unsaved }",
                workspaceSources = listOf(onDisk),
                openSources = mapOf(editorUri to "class Target { String unsaved }"),
                compilePhase = Phases.CANONICALIZATION,
            ),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
        val fields = result.ast?.classes?.single { it.nameWithoutPackage == "Target" }?.fields?.map { it.name }
        assertEquals(listOf("unsaved"), fields)
    }

    @Test
    fun `open buffers that are not groovy sources are not compiled`() {
        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///w/Plain.groovy"),
                content = "class Plain {}",
                openSources = mapOf(
                    URI.create("file:///w/Jenkinsfile") to "pipeline { this is not valid groovy (",
                    URI.create("file:///w/build.gradle") to "plugins { id 'java' ",
                ),
                compilePhase = Phases.CANONICALIZATION,
            ),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
    }

    @Test
    fun `a broken workspace file does not cost other files their type resolution`() {
        // A workspace file extending a class that is not on the classpath fails the whole unit, which
        // used to send every file back to CONVERSION, where no type is resolved.
        val broken = tempDir.resolve("Broken.groovy").also {
            it.toFile().writeText("class Broken extends com.missing.Base {}")
        }
        val helper = tempDir.resolve("Helper.groovy").also { it.toFile().writeText("class Helper {}") }

        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///w/Uses.groovy"),
                content = "class Uses { Helper ref = new Helper() }",
                workspaceSources = listOf(broken, helper),
                compilePhase = Phases.CANONICALIZATION,
            ),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
        val field = result.ast?.classes?.single { it.nameWithoutPackage == "Uses" }?.getField("ref")
        assertTrue(
            field?.type?.redirect()?.isPrimaryClassNode == true,
            "Helper should resolve to its source class, not stay a CONVERSION placeholder",
        )
    }

    @Test
    fun `an excluded broken file is not pulled back in through the source roots`() {
        // Production also puts the workspace source dirs on the class loader. A remaining source that
        // names the broken class made Groovy load the broken file from there again, under a file: URL
        // name, failing the unit once more.
        val broken = tempDir.resolve("Broken.groovy").also {
            it.toFile().writeText("class Broken extends com.missing.Base {}")
        }
        val other = tempDir.resolve("Other.groovy").also { it.toFile().writeText("class Other { Broken b }") }
        val helper = tempDir.resolve("Helper.groovy").also { it.toFile().writeText("class Helper {}") }

        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///w/Uses.groovy"),
                content = "class Uses { Helper ref = new Helper() }",
                sourceRoots = listOf(tempDir),
                workspaceSources = listOf(broken, other, helper),
                compilePhase = Phases.CANONICALIZATION,
            ),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
        val field = result.ast?.classes?.single { it.nameWithoutPackage == "Uses" }?.getField("ref")
        assertTrue(field?.type?.redirect()?.isPrimaryClassNode == true, "Helper should resolve to its source class")
    }

    @Test
    fun `parse returns ast for requested source when workspace sources are present`() {
        val extraSource = tempDir.resolve("Aardvark.groovy").toFile()
        extraSource.writeText(
            """
            class Aardvark {
            }
            """.trimIndent(),
        )

        val request = ParseRequest(
            uri = URI.create("file:///Zebra.groovy"),
            content = """
                class Zebra {
                }
            """.trimIndent(),
            workspaceSources = listOf(extraSource.toPath()),
        )

        val result = parser.parse(request)

        assertTrue(result.isSuccessful)
        val module = result.ast
        assertNotNull(module)
        assertEquals(request.sourceUnitName, module.context?.name)
        assertTrue(module.classes.any { it.nameWithoutPackage == "Zebra" })
    }

    @Test
    fun `parse with MINIMAL mode skips workspace sources`() {
        // Create an extra source that would normally be included in WORKSPACE mode
        val extraSource = tempDir.resolve("Dependency.groovy").toFile()
        extraSource.writeText(
            """
            class Dependency {
                String value = "from dependency"
            }
            """.trimIndent(),
        )

        // Code that references the Dependency class
        val code = """
            class Consumer {
                Dependency dep = new Dependency()
            }
        """.trimIndent()

        // Parse in MINIMAL mode - workspace sources should be skipped
        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///Consumer.groovy"),
                content = code,
                workspaceSources = listOf(extraSource.toPath()),
                parseMode = ParseMode.MINIMAL,
            ),
        )

        // Parse succeeds but may have unresolved type error since Dependency is not included
        assertNotNull(result.ast, "AST should be populated even in MINIMAL mode")

        // Verify only Consumer class is in the AST (Dependency was not added)
        val userClasses = result.ast.classes.filter { !it.name.contains("$") }
        assertTrue(
            userClasses.all { it.nameWithoutPackage == "Consumer" },
            "Only Consumer class should be in AST when workspace sources are skipped",
        )
    }

    @Test
    fun `parse with WORKSPACE mode includes workspace sources`() {
        // Create an extra source
        val extraSource = tempDir.resolve("Helper.groovy").toFile()
        extraSource.writeText(
            """
            class Helper {
                static String help() { "helped" }
            }
            """.trimIndent(),
        )

        val code = """
            class Main {
                String result = Helper.help()
            }
        """.trimIndent()

        // Parse in WORKSPACE mode (explicit) - workspace sources should be included
        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///Main.groovy"),
                content = code,
                workspaceSources = listOf(extraSource.toPath()),
                parseMode = ParseMode.WORKSPACE,
            ),
        )

        assertTrue(result.isSuccessful, "Parse should succeed with workspace sources included")
        assertNotNull(result.ast)
        assertEquals(0, result.diagnostics.size, "No diagnostics expected when Helper is available")
    }

    @Test
    fun `parse populates recursive ast model by default`() {
        val code = """
            class Sample {
                def method(int x) {
                    if (x > 0) {
                        println x
                    }
                }
            }
        """.trimIndent()

        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///Sample.groovy"),
                content = code,
            ),
        )

        assertTrue(result.isSuccessful)
        assertTrue(result.astModel is RecursiveAstVisitor, "AST model should be RecursiveAstVisitor")
        val recursiveNodes = result.astModel.getAllNodes()
        assertTrue(recursiveNodes.isNotEmpty(), "AST model should collect nodes")
        val classCount = recursiveNodes.count { it is ClassNode }
        assertTrue(classCount >= 1, "Recursive visitor should track class nodes")
    }

    @Test
    fun `astModel provides nodes at common positions`() {
        val code = """
            class Sample {
              def method(int x) {
                if (x > 0) {
                  println x
                }
              }
            }
        """.trimIndent()
        val uri = URI.create("file:///Sample.groovy")

        val result = parser.parse(
            ParseRequest(
                uri = uri,
                content = code,
            ),
        )

        val positions = listOf(
            Position(0, 6) to "class name",
            Position(1, 6) to "method name",
            Position(1, 17) to "parameter",
            Position(2, 8) to "if condition variable",
            Position(3, 14) to "println argument",
        )

        positions.forEach { (pos, label) ->
            val node = result.astModel.getNodeAt(uri, pos)
            assertNotNull(node, "AST model missing $label at $pos")
        }
    }

    @Test
    fun `parse succeeds when classpath contains AST transformation service files`() {
        // Create a directory structure mimicking a project with AST transformations
        val classpathDir = tempDir.resolve("classpath-with-transforms")
        Files.createDirectories(classpathDir)

        // Create META-INF/services directory
        val servicesDir = classpathDir.resolve("META-INF/services")
        Files.createDirectories(servicesDir)

        // Create the AST transformation service file with fake transformation names
        // These are class names that DON'T exist - previously this would cause NoClassDefFoundError
        val serviceFile = servicesDir.resolve("org.codehaus.groovy.transform.ASTTransformation")
        Files.writeString(
            serviceFile,
            """
            # This is a comment - should be ignored
            com.example.fake.NonExistentTransform
            com.example.another.FakeAstTransformation
            """.trimIndent(),
        )

        val code = """
            class SimpleClass {
                String name = "test"
            }
        """.trimIndent()

        // Parse with the fake transformation classpath
        // Before the fix, this would throw NoClassDefFoundError
        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///SimpleClass.groovy"),
                content = code,
                classpath = listOf(classpathDir),
            ),
        )

        // Parsing should succeed - the transformations are disabled, not loaded
        assertTrue(result.isSuccessful, "Parse should succeed with transformation service files on classpath")
        assertNotNull(result.ast, "AST should be populated")
        assertEquals(0, result.diagnostics.size, "No diagnostics expected")
    }

    @Test
    fun `parse succeeds when classpath contains JAR with AST transformation service file`() {
        // Create a JAR file containing AST transformation service file
        val jarPath = tempDir.resolve("transforms.jar")

        JarOutputStream(Files.newOutputStream(jarPath)).use { jos ->
            // Add the service file entry
            val entry = JarEntry("META-INF/services/org.codehaus.groovy.transform.ASTTransformation")
            jos.putNextEntry(entry)
            jos.write("com.example.fake.JarTransform\n".toByteArray())
            jos.closeEntry()
        }

        val code = """
            class JarTestClass {
                int value = 42
            }
        """.trimIndent()

        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///JarTestClass.groovy"),
                content = code,
                classpath = listOf(jarPath),
            ),
        )

        assertTrue(result.isSuccessful, "Parse should succeed with JAR containing transformation service file")
        assertNotNull(result.ast, "AST should be populated")
        assertEquals(0, result.diagnostics.size, "No diagnostics expected")
    }

    @Test
    fun `parse succeeds for class extending custom superclass with AST transforms on classpath`() {
        // This test simulates the Spock scenario:
        // - Class extends a superclass that may not be on the classpath (e.g., spock.lang.Specification)
        // - Classpath contains AST transformation service files
        // Previously this would cause NoClassDefFoundError when Groovy tried to load transformations

        // Create a classpath directory with AST transformation service file
        val classpathDir = tempDir.resolve("spock-like-classpath")
        Files.createDirectories(classpathDir)

        val servicesDir = classpathDir.resolve("META-INF/services")
        Files.createDirectories(servicesDir)

        val serviceFile = servicesDir.resolve("org.codehaus.groovy.transform.ASTTransformation")
        Files.writeString(
            serviceFile,
            """
            # Fake Spock-like transform
            org.spockframework.compiler.SpockTransform
            """.trimIndent(),
        )

        // Code that extends a superclass (like Spock's Specification)
        val code = """
            class MySpecTest extends spock.lang.Specification {
                def "should work"() {
                    expect:
                    true
                }
            }
        """.trimIndent()

        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///MySpecTest.groovy"),
                content = code,
                classpath = listOf(classpathDir),
            ),
        )

        // The parser should succeed without NoClassDefFoundError
        // Note: the class may have diagnostics about unresolved superclass, but the parser shouldn't crash
        assertNotNull(result.ast, "AST should not be null even with unresolved superclass")
    }

    @Test
    fun `parse succeeds with multiple JARs containing different AST transformation service files`() {
        // Test that multiple JARs with transformation services don't cause issues

        val jar1Path = tempDir.resolve("transform1.jar")
        JarOutputStream(Files.newOutputStream(jar1Path)).use { jos ->
            val entry = JarEntry("META-INF/services/org.codehaus.groovy.transform.ASTTransformation")
            jos.putNextEntry(entry)
            jos.write("com.example.Transform1\ncom.example.Transform2\n".toByteArray())
            jos.closeEntry()
        }

        val jar2Path = tempDir.resolve("transform2.jar")
        JarOutputStream(Files.newOutputStream(jar2Path)).use { jos ->
            val entry = JarEntry("META-INF/services/org.codehaus.groovy.transform.ASTTransformation")
            jos.putNextEntry(entry)
            jos.write("org.another.Transform3\n".toByteArray())
            jos.closeEntry()
        }

        val code = """
            class MultiJarTest {
                String name = "test"
                def method() { println name }
            }
        """.trimIndent()

        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///MultiJarTest.groovy"),
                content = code,
                classpath = listOf(jar1Path, jar2Path),
            ),
        )

        assertTrue(result.isSuccessful, "Parse should succeed with multiple JARs containing transformation services")
        assertNotNull(result.ast, "AST should be populated")
        assertEquals(0, result.diagnostics.size, "No diagnostics expected")
    }

    @Test
    fun `parse succeeds with unresolved superclass`() {
        val code = """
            import com.unknown.UnresolvedClass

            class MyTest extends UnresolvedClass {
                void testMethod() {
                    println "hello"
                }
            }
        """.trimIndent()

        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///Test.groovy"),
                content = code,
            ),
        )

        assertTrue(result.isSuccessful, "Parsing should succeed even with unresolved imports")
        assertNotNull(result.ast, "AST should be present")

        val classNode = result.ast.classes.find { it.nameWithoutPackage == "MyTest" }
        assertNotNull(classNode, "MyTest class should be in AST")
        assertEquals("UnresolvedClass", classNode.superClass?.nameWithoutPackage)
    }

    @Test
    fun `parse maintains AST structure when transforms are filtered`() {
        // Verify that filtering AST transformations doesn't break the AST structure
        val classpathDir = tempDir.resolve("struct-test-classpath")
        Files.createDirectories(classpathDir)

        val servicesDir = classpathDir.resolve("META-INF/services")
        Files.createDirectories(servicesDir)

        val serviceFile = servicesDir.resolve("org.codehaus.groovy.transform.ASTTransformation")
        Files.writeString(serviceFile, "com.fake.Transform\n")

        val code = """
            class Person {
                String name
                int age
                
                def greet(String greeting) {
                    return greeting + ", " + name
                }
                
                static void main(String[] args) {
                    def p = new Person(name: "Alice", age: 30)
                    println p.greet("Hello")
                }
            }
        """.trimIndent()

        val result = parser.parse(
            ParseRequest(
                uri = URI.create("file:///Person.groovy"),
                content = code,
                classpath = listOf(classpathDir),
            ),
        )

        assertTrue(result.isSuccessful)
        assertNotNull(result.ast)

        // Verify AST structure
        val classes = result.ast.classes
        assertTrue(classes.any { it.nameWithoutPackage == "Person" }, "Should find Person class")

        val personClass = classes.first { it.nameWithoutPackage == "Person" }
        val fields = personClass.fields.map { it.name }
        assertTrue(fields.contains("name"), "Should find 'name' field")
        assertTrue(fields.contains("age"), "Should find 'age' field")

        val methods = personClass.methods.map { it.name }
        assertTrue(methods.contains("greet"), "Should find 'greet' method")
        assertTrue(methods.contains("main"), "Should find 'main' method")
    }
}
