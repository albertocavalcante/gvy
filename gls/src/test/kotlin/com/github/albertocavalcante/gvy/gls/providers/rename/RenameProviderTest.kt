// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path

class RenameProviderTest {

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var documentProvider: DocumentProvider
    private lateinit var renameProvider: RenameProvider
    private lateinit var workspaceRoot: Path

    @BeforeEach
    fun setUp() {
        workspaceRoot = Files.createTempDirectory("groovy-lsp-rename-test")
        compilationService = GroovyCompilationService()
        compilationService.workspaceManager.initializeWorkspace(workspaceRoot)
        documentProvider = DocumentProvider()
        renameProvider = RenameProvider(compilationService) { documentProvider.get(it) }
    }

    @Test
    fun `rename local variable updates all references`(): Unit = runBlocking {
        val content = """
            def localVar = 42
            println localVar
            localVar = 100
            return localVar
        """.trimIndent()

        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        // Rename at declaration
        val workspaceEdit = renameProvider.provideRename(uri, Position(0, 8), "newVar")

        assertNotNull(workspaceEdit)
        assertNotNull(workspaceEdit.documentChanges)
        assertTrue(workspaceEdit.documentChanges.isNotEmpty())

        // Check that all edits are for the new name
        val textEdits = workspaceEdit.documentChanges
            .filter { it.isLeft }
            .flatMap { it.left.edits }

        assertTrue(textEdits.all { it.newText == "newVar" })
        assertTrue(textEdits.size >= 4, "Should rename declaration and all usages")
    }

    private suspend fun renameAndApply(content: String, position: Position, newName: String): String {
        val uri = workspaceRoot.resolve("Rename.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)
        val edits = renameProvider.provideRename(uri, position, newName).documentChanges
            .filter { it.isLeft && it.left.textDocument.uri == uri }
            .flatMap { it.left.edits }
        return applyTextEdits(content, edits)
    }

    @Test
    fun `renaming a method from its declaration changes only the name and its calls`(): Unit = runBlocking {
        val content = """
            class Service {
                void performAction() {
                    println "Action"
                }
                void run() {
                    performAction()
                }
            }
        """.trimIndent()

        val result = renameAndApply(content, Position(1, 12), "doSomething")

        assertEquals(content.replace("performAction", "doSomething"), result)
    }

    @Test
    fun `renaming a method leaves same-named calls on other types alone`(): Unit = runBlocking {
        val content = """
            class Service {
                void size() {}
                void run() {
                    size()
                    [1, 2].size()
                    "abc".size()
                }
            }
        """.trimIndent()

        val result = renameAndApply(content, Position(1, 10), "count")

        assertEquals(
            content.replaceFirst("void size()", "void count()").replaceFirst("        size()", "        count()"),
            result,
        )
    }

    @Test
    fun `renaming a field leaves the same word in its annotation string alone`(): Unit = runBlocking {
        val content = """
            class Dto {
                @SuppressWarnings("id") Long id
                Long next() { return id }
            }
        """.trimIndent()

        val result = renameAndApply(content, Position(1, 33), "key")

        assertEquals(
            content.replace("Long id", "Long key").replace("return id", "return key"),
            result,
        )
    }

    @Test
    fun `renaming a method leaves the same word in its annotation argument alone`(): Unit = runBlocking {
        val content = """
            class A {
                @Deprecated(since = "foo") void foo() {}
                void run() { foo() }
            }
        """.trimIndent()

        val result = renameAndApply(content, Position(1, 37), "bar")

        assertEquals(content.replace("void foo()", "void bar()").replace("{ foo() }", "{ bar() }"), result)
    }

    @Test
    fun `renaming a class named like an ordinary annotation on it leaves the annotation alone`(): Unit = runBlocking {
        val content = """
                @java.lang.Deprecated class Deprecated {
                    String name
                }
                def s = new Deprecated()
        """.trimIndent()

        val result = renameAndApply(content, Position(0, 30), "Legacy")

        assertEquals(
            content.replace("class Deprecated", "class Legacy").replace("new Deprecated", "new Legacy"),
            result,
        )
    }

    @Test
    fun `renaming a class named like a collector annotation on it leaves the annotation alone`(): Unit = runBlocking {
        // The compiler replaces `@Canonical` by the annotations it collects, so the AST has no use site for it.
        val content = """
                @groovy.transform.Canonical class Canonical {
                    String name
                }
                def s = new Canonical()
        """.trimIndent()

        val result = renameAndApply(content, Position(0, 37), "Person")

        assertEquals(
            content.replace("class Canonical", "class Person").replace("new Canonical", "new Person"),
            result,
        )
    }

    @Test
    fun `a rename never edits only part of the uses of a name written after an at sign`(): Unit = runBlocking {
        // Each source uses the renamed class itself after `@`, in a way the AST may not record. The rename must
        // take every use or refuse; `complete` is the text with every use renamed.
        suspend fun outcome(content: String, position: Position, newName: String, complete: String): String {
            val result = runCatching { renameAndApply(content, position, newName) }
            val refusal = (result.exceptionOrNull() as? ResponseErrorException)?.responseError?.message
            if (refusal != null) return if (refusal.startsWith("Cannot rename '")) "refused" else "ERROR: $refusal"
            return if (result.getOrThrow() == complete) "complete" else "PARTIAL: ${result.getOrThrow()}"
        }
        val collector = """
            @groovy.transform.AnnotationCollector([groovy.transform.ToString])
            @interface Shown {}

            @Shown class Thing {
                String name
            }
        """.trimIndent()
        val classCollector = """
            @groovy.transform.AnnotationCollector([groovy.transform.ToString])
            class Alias {}

            @Alias class Thing {
                String name
            }
        """.trimIndent()
        val nested = """
            class Config {
                @interface Option {}
            }
            @Config.Option class Thing {}
        """.trimIndent()
        val aliased = """
            import Outer as O

            class Outer {
                @groovy.transform.AnnotationCollector([groovy.transform.ToString])
                @interface Shown {}
            }
            @O.Shown class Thing {
                String name
            }
        """.trimIndent()

        val outcomes = listOf(
            outcome(collector, Position(1, 13), "Printed", collector.replace("Shown", "Printed")),
            outcome(classCollector, Position(1, 8), "Renamed", classCollector.replace("Alias", "Renamed")),
            outcome(nested, Position(0, 8), "Settings", nested.replace("Config", "Settings")),
            outcome(aliased, Position(4, 16), "Printed", aliased.replace("Shown", "Printed")),
        )

        assertTrue(outcomes.all { it == "refused" || it == "complete" }, outcomes.joinToString("\n"))
    }

    @Test
    fun `renaming a class from its declaration changes only the name and its uses`(): Unit = runBlocking {
        val content = """
            class Service {
                String name
            }
            def s = new Service()
        """.trimIndent()

        val result = renameAndApply(content, Position(0, 7), "Worker")

        assertEquals(content.replace("Service", "Worker"), result)
    }

    @Test
    fun `renaming a field changes only the name and its uses`(): Unit = runBlocking {
        val content = """
            class Holder {
                String label
                String show() { return label }
            }
        """.trimIndent()

        val result = renameAndApply(content, Position(1, 12), "title")

        assertEquals(content.replace("label", "title"), result)
    }

    @Test
    fun `rename with keyword should fail`(): Unit = runBlocking {
        val content = """
            def myVar = 42
            println myVar
        """.trimIndent()

        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        val exception = assertThrows<ResponseErrorException> {
            renameProvider.provideRename(uri, Position(0, 8), "class")
        }

        assertTrue(exception.responseError.message.contains("keyword"))
    }

    @Test
    fun `rename with same name should fail`(): Unit = runBlocking {
        val content = """
            def myVar = 42
            println myVar
        """.trimIndent()

        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        val exception = assertThrows<ResponseErrorException> {
            renameProvider.provideRename(uri, Position(0, 8), "myVar")
        }

        assertTrue(exception.responseError.message.contains("same as the current name"))
    }

    @Test
    fun `rename with empty name should fail`(): Unit = runBlocking {
        val content = """
            def myVar = 42
            println myVar
        """.trimIndent()

        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        val exception = assertThrows<ResponseErrorException> {
            renameProvider.provideRename(uri, Position(0, 8), "")
        }

        assertTrue(exception.responseError.message.contains("empty"))
    }

    @Test
    fun `rename with invalid identifier should fail`(): Unit = runBlocking {
        val content = """
            def myVar = 42
            println myVar
        """.trimIndent()

        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        val exception = assertThrows<ResponseErrorException> {
            renameProvider.provideRename(uri, Position(0, 8), "123invalid")
        }

        assertTrue(exception.responseError.message.contains("not a valid identifier"))
    }

    @Test
    fun `rename to boolean literal should fail`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        val content = "def myVar = 42\nprintln myVar"
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        listOf("true", "false", "null").forEach { name ->
            val exception = assertThrows<ResponseErrorException> {
                renameProvider.provideRename(uri, Position(0, 8), name)
            }
            assertTrue(exception.responseError.message.contains("keyword"), name)
        }
    }

    @Test
    fun `renaming a variable also renames its GString interpolations`(): Unit = runBlocking {
        val content = "class G {\n" +
            "    String run(int count, String who) {\n" +
            "        def text = 'abc'\n" +
            "        return \"\$text \${text} \$who.length() \$count\" + text\n" +
            "    }\n" +
            "}\n"

        assertEquals(
            content.replace("text", "label"),
            renameAndApply(content, Position(2, 12), "label"),
            "local",
        )
        assertEquals(
            content.replace("count", "total"),
            renameAndApply(content, Position(1, 19), "total"),
            "parameter",
        )
        assertEquals(
            content.replace("who", "name"),
            renameAndApply(content, Position(1, 33), "name"),
            "parameter with a property path",
        )
    }

    @Test
    fun `rename is refused at a position that does not name a symbol`(): Unit = runBlocking {
        val content = """
            class Service {
                void run() {
                    println 'x'
                    // run
                    return
                }
                Service() {
                    println 'new'
                }
                private int count = 0
                String label
            }
        """.trimIndent()
        val offName = "No name to rename at the cursor"
        // What each caret is on, and why rename refuses it.
        val refused = listOf(
            Triple("indentation in a method", Position(2, 2), offName),
            Triple("the method's name in a comment", Position(3, 12), offName),
            Triple("a keyword", Position(4, 10), offName),
            Triple("a method's closing brace", Position(5, 4), offName),
            Triple("indentation in a constructor", Position(7, 2), offName),
            Triple("the class keyword", Position(0, 2), offName),
            Triple("a field's modifier", Position(9, 6), offName),
            Triple("a call the file does not declare", Position(2, 10), "Cannot prove implicit method call binding"),
            Triple("a string literal", Position(2, 17), "Could not resolve symbol to definition"),
        )

        for ((what, position, reason) in refused) {
            val refusal = runCatching { renameAndApply(content, position, "renamed") }.exceptionOrNull()

            assertEquals(reason, (refusal as? ResponseErrorException)?.responseError?.message, what)
            assertNull(prepare(content, position), "prepare offers nothing on $what")
        }
        assertEquals(content.replace("void run", "void renamed"), renameAndApply(content, Position(1, 10), "renamed"))
        assertEquals(
            content.replace("void run", "void renamed"),
            renameAndApply(content, Position(1, 12), "renamed"),
            "a caret directly after the name",
        )
        assertEquals(
            content.replace("Service", "Renamed"),
            renameAndApply(content, Position(6, 10), "Renamed"),
            "a constructor's name still renames the class",
        )
        assertEquals(content.replace("count", "total"), renameAndApply(content, Position(9, 18), "total"), "a field")
        assertEquals(
            content.replace("label", "title"),
            renameAndApply(content, Position(10, 13), "title"),
            "a property",
        )
    }

    @Test
    fun `a field whose type spells its name is renamed from its name`(): Unit = runBlocking {
        val content = "class Holder {\n    java.util.List list = [list: 1].keySet().toList()\n}\n"

        val renamed = renameAndApply(content, Position(1, 20), "items")

        assertEquals("class Holder {\n    java.util.List items = [list: 1].keySet().toList()\n}\n", renamed)
        assertNull(prepare(content, Position(1, 10)), "the package segment `util` is not the field")
    }

    @Test
    fun `a field is renamed from its name when its initial value or a sibling repeats it`(): Unit = runBlocking {
        val content = "class Sizes {\n    def other = [size: 1]\n    int size = other.size\n    int a = 1, b = a\n}\n"

        assertEquals(
            content.replace("int size", "int length"),
            renameAndApply(content, Position(2, 9), "length"),
            "the declared name, not its use in the initial value",
        )
        assertEquals(
            content.replace(", b = a", ", second = a"),
            renameAndApply(content, Position(3, 15), "second"),
            "the second field of one declaration",
        )
    }

    private suspend fun prepare(content: String, position: Position): Any? {
        val uri = workspaceRoot.resolve("Rename.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)
        return renameProvider.providePrepareRename(uri, position)
    }

    @Test
    fun `rename accepts dollar and unicode identifiers`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        val content = "def myVar = 42\nprintln myVar"
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        listOf("\$x", "caf\u00e9", "\uD835\uDC00x").forEach { name ->
            assertNotNull(renameProvider.provideRename(uri, Position(0, 8), name), name)
        }
    }

    @Test
    fun `rename rejects control characters in names`(): Unit = runBlocking {
        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        val content = "def myVar = 42\nprintln myVar"
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        val exception = assertThrows<ResponseErrorException> {
            renameProvider.provideRename(uri, Position(0, 8), "a\u0000")
        }
        assertTrue(exception.responseError.message.contains("not a valid identifier"))
    }

    @Test
    fun `rename works in a workspace folder other than the first`(): Unit = runBlocking {
        val second = Files.createTempDirectory("groovy-lsp-rename-second")
        val file = second.resolve("Other.groovy")
        val content = "def myVar = 42\nprintln myVar"
        Files.writeString(file, content)
        val javaUri = file.toUri()
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)
        val provider = RenameProvider(compilationService, documentProvider, extraRoots = { listOf(second) })

        assertNotNull(provider.provideRename(javaUri.toString(), Position(0, 8), "renamed"))
    }

    @Test
    fun `rename works in single-file mode without a workspace`(): Unit = runBlocking {
        val service = GroovyCompilationService()
        val file = Files.createTempDirectory("groovy-lsp-rename-single").resolve("Lone.groovy")
        val content = "def myVar = 42\nprintln myVar"
        val javaUri = file.toUri()
        service.compile(javaUri, content)
        val provider = RenameProvider(service) { if (it == javaUri) content else null }

        assertNotNull(provider.provideRename(javaUri.toString(), Position(0, 8), "renamed"))
    }

    @Test
    fun `rename method updates all calls`(): Unit = runBlocking {
        val content = """
            def oldMethod() {
                return 42
            }
            
            def caller() {
                oldMethod()
                return oldMethod()
            }
        """.trimIndent()

        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        // Rename at method declaration
        val workspaceEdit = renameProvider.provideRename(uri, Position(0, 8), "newMethod")

        assertNotNull(workspaceEdit)
        val textEdits = workspaceEdit.documentChanges
            .filter { it.isLeft }
            .flatMap { it.left.edits }

        assertTrue(textEdits.all { it.newText == "newMethod" })
        assertTrue(textEdits.size >= 3, "Should rename declaration and all calls")
    }

    @Test
    fun `rename class property updates all accesses`(): Unit = runBlocking {
        val content = """
            class MyClass {
                String oldProp = "value"
                
                def useIt() {
                    println oldProp
                    this.oldProp = "new"
                }
            }
        """.trimIndent()

        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        // Rename at property declaration
        val workspaceEdit = renameProvider.provideRename(uri, Position(1, 15), "newProp")

        assertNotNull(workspaceEdit)
        val textEdits = workspaceEdit.documentChanges
            .filter { it.isLeft }
            .flatMap { it.left.edits }

        assertTrue(textEdits.all { it.newText == "newProp" })
        assertTrue(textEdits.isNotEmpty(), "Should rename property declaration and accesses")
    }

    @Test
    fun `rename top-level class includes file rename`(): Unit = runBlocking {
        val content = """
            class MyOldClass {
                def myMethod() {
                    return 42
                }
            }
        """.trimIndent()

        // Create a file with the same name as the class
        val fileName = "MyOldClass.groovy"
        val filePath = workspaceRoot.resolve(fileName)
        Files.writeString(filePath, content)

        val uri = filePath.toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        // Rename at class name
        val workspaceEdit = renameProvider.provideRename(uri, Position(0, 10), "MyNewClass")

        assertNotNull(workspaceEdit)
        assertNotNull(workspaceEdit.documentChanges)

        // Check for text edits
        val textEditChanges = workspaceEdit.documentChanges.filter { it.isLeft }
        assertTrue(textEditChanges.isNotEmpty(), "Should have text edits")

        // Check for file rename operation
        val resourceOperations = workspaceEdit.documentChanges.filter { it.isRight }
        assertEquals(1, resourceOperations.size, "Should have exactly one file rename operation")

        val renameFileOp = resourceOperations.first().right as org.eclipse.lsp4j.RenameFile
        assertTrue(renameFileOp.oldUri.endsWith("MyOldClass.groovy"))
        assertTrue(renameFileOp.newUri.endsWith("MyNewClass.groovy"))
    }

    @Test
    fun `rename parameter in method signature and body`(): Unit = runBlocking {
        val content = """
            def myMethod(String param1, int param2) {
                println param1
                param2 = param2 + 1
                return param1 + param2
            }
        """.trimIndent()

        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        // Rename param1
        val workspaceEdit = renameProvider.provideRename(uri, Position(0, 24), "newParam")

        assertNotNull(workspaceEdit)
        val textEdits = workspaceEdit.documentChanges
            .filter { it.isLeft }
            .flatMap { it.left.edits }

        assertTrue(textEdits.all { it.newText == "newParam" })
        assertTrue(textEdits.size >= 3, "Should rename parameter in signature and all usages in body")
    }

    @Test
    fun `rename at position with no symbol should fail`(): Unit = runBlocking {
        val content = """
            // This is just a comment
            def myVar = 42
        """.trimIndent()

        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        // Try to rename at the comment position (line 0, position in comment)
        val exception = assertThrows<ResponseErrorException> {
            renameProvider.provideRename(uri, Position(0, 5), "newName")
        }

        assertTrue(
            exception.responseError.message.contains("No symbol") ||
                exception.responseError.message.contains("Could not resolve"),
        )
    }

    @Test
    fun `rename class in file with different name should not include file rename`(): Unit = runBlocking {
        val content = """
            class SomeClass {
                def method() { return 1 }
            }
        """.trimIndent()

        // File name does NOT match class name
        val fileName = "DifferentFileName.groovy"
        val filePath = workspaceRoot.resolve(fileName)
        Files.writeString(filePath, content)

        val uri = filePath.toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        // Rename the class
        val workspaceEdit = renameProvider.provideRename(uri, Position(0, 10), "RenamedClass")

        assertNotNull(workspaceEdit)
        assertNotNull(workspaceEdit.documentChanges)

        // Check that text edits exist
        val textEditChanges = workspaceEdit.documentChanges.filter { it.isLeft }
        assertTrue(textEditChanges.isNotEmpty(), "Should have text edits for class rename")

        // Verify NO file rename operation when file name doesn't match class name
        val resourceOperations = workspaceEdit.documentChanges.filter { it.isRight }
        assertTrue(
            resourceOperations.isEmpty(),
            "Class rename should NOT include file rename when file name doesn't match class name",
        )
    }

    @Test
    fun `rename with whitespace-only name should fail`(): Unit = runBlocking {
        val content = """
            def myVar = 42
            println myVar
        """.trimIndent()

        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        val exception = assertThrows<ResponseErrorException> {
            renameProvider.provideRename(uri, Position(0, 8), "   ")
        }

        assertTrue(
            exception.responseError.message.contains("empty") || exception.responseError.message.contains("blank"),
        )
    }

    @Test
    fun `rename with special characters should fail`(): Unit = runBlocking {
        val content = """
            def myVar = 42
            println myVar
        """.trimIndent()

        val uri = workspaceRoot.resolve("test.groovy").toUri().toString()
        val javaUri = java.net.URI.create(uri)
        documentProvider.put(javaUri, content)
        compilationService.compile(javaUri, content)

        val exception = assertThrows<ResponseErrorException> {
            renameProvider.provideRename(uri, Position(0, 8), "my-var")
        }

        assertTrue(exception.responseError.message.contains("not a valid identifier"))
    }
}
