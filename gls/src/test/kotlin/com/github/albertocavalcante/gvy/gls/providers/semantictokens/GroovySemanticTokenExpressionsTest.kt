// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.semantictokens

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * TDD tests for GroovySemanticTokenProvider covering closures, method calls, generics, annotations, and expressions.
 */
class GroovySemanticTokenExpressionsTest {

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var tempWorkspace: java.nio.file.Path

    @BeforeEach
    fun setup(): Unit = runBlocking {
        compilationService = GroovyCompilationService()
        tempWorkspace = Files.createTempDirectory("groovy-lsp-semantic-test")
        compilationService.workspaceManager.initializeWorkspace(tempWorkspace)
    }

    @AfterEach
    fun tearDown() {
        tempWorkspace.toFile().deleteRecursively()
    }

    @Test
    fun `should handle closure implicit it parameter`(): Unit = runBlocking {
        val code = """
            def list = [1, 2, 3]
            list.each {
                println it
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("Test.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // The implicit 'it' parameter reference should be tokenized as PARAMETER
        val paramOrVarTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.PARAMETER ||
                it.tokenType == GroovySemanticTokenProvider.TokenTypes.VARIABLE
        }
        val (itLine, _) = findPosition(code, "it")!!
        val itToken = paramOrVarTokens.findByLineAndLength(itLine, "it".length)
        assertTrue(itToken != null, "Should have token for implicit 'it' parameter on line $itLine")
    }

    @Test
    fun `should handle static field with modifier`(): Unit = runBlocking {
        val code = """
            class Config {
                static String VERSION = "1.0"
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("Config.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Static field should have STATIC modifier
        val propertyTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.PROPERTY
        }
        val hasStaticProperty = propertyTokens.any {
            (it.tokenModifiers and GroovySemanticTokenProvider.TokenModifiers.STATIC) != 0
        }
        assertTrue(hasStaticProperty, "Static field should have STATIC modifier")
    }

    @Test
    fun `should handle typed method parameters`(): Unit = runBlocking {
        val code = """
            class Calculator {
                int add(int a, int b) {
                    return a + b
                }
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("Calculator.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have PARAMETER tokens for both parameters
        val paramTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.PARAMETER
        }
        assertTrue(paramTokens.size >= 2, "Should have PARAMETER tokens for both parameters a and b")
    }

    @Test
    fun `should handle interface method declarations`(): Unit = runBlocking {
        val code = """
            interface Service {
                def start()
                def stop()
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("Service.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Interface methods should be tokenized
        val methodTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.METHOD
        }
        assertTrue(methodTokens.size >= 2, "Should have METHOD tokens for interface methods")
    }

    @Test
    fun `should handle script with no explicit class`(): Unit = runBlocking {
        val code = """
            def greeting = "Hello"
            println greeting
        """.trimIndent()

        val uri = tempWorkspace.resolve("script.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have at least a VARIABLE token for greeting
        val varTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.VARIABLE
        }
        val (greetingLine, _) = findPosition(code, "greeting")!!
        val greetingToken = varTokens.findByLineAndLength(greetingLine, "greeting".length)
        assertTrue(greetingToken != null, "Should have VARIABLE token for greeting on line $greetingLine")
    }

    // ==================== Method Call Expression Tests ====================

    @Test
    fun `should tokenize method call as METHOD`(): Unit = runBlocking {
        val code = """
            class MyClass {
                def caller() {
                    process()
                }
                def process() {}
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("MyClass.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have METHOD tokens for both declaration and call
        val methodTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.METHOD
        }

        // We should have 3 METHOD tokens:
        // 1. caller declaration
        // 2. process() call
        // 3. process declaration
        val processTokens = methodTokens.filter { it.length == "process".length }
        assertTrue(
            processTokens.size >= 2,
            "Should have METHOD tokens for both process declaration and call, got ${processTokens.size}",
        )
    }

    @Test
    fun `should tokenize chained method calls`(): Unit = runBlocking {
        val code = """
            def result = "hello".toUpperCase().trim()
        """.trimIndent()

        val uri = tempWorkspace.resolve("Test.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have METHOD tokens for both method calls
        val methodTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.METHOD
        }

        val (toUpperLine, _) = findPosition(code, "toUpperCase")!!
        val (trimLine, _) = findPosition(code, "trim")!!
        val toUpperCaseToken = methodTokens.findByLineAndLength(toUpperLine, "toUpperCase".length)
        val trimToken = methodTokens.findByLineAndLength(trimLine, "trim".length)

        assertTrue(toUpperCaseToken != null, "Should have METHOD token for toUpperCase() on line $toUpperLine")
        assertTrue(trimToken != null, "Should have METHOD token for trim() on line $trimLine")
    }

    @Test
    fun `should tokenize method call on object`(): Unit = runBlocking {
        val code = """
            class MyClass {
                def test() {
                    def list = []
                    list.add("item")
                }
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("MyClass.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have METHOD token for add()
        val methodTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.METHOD
        }

        val (addLine, _) = findPosition(code, "add")!!
        val addToken = methodTokens.findByLineAndLength(addLine, "add".length)
        assertTrue(addToken != null, "Should have METHOD token for add() call on line $addLine")
    }

    @Test
    fun `should tokenize static method call`(): Unit = runBlocking {
        val code = """
            class Utility {
                static def helper() { }
            }
            Utility.helper()
        """.trimIndent()

        val uri = tempWorkspace.resolve("Test.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have METHOD tokens for helper (declaration and call)
        val methodTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.METHOD
        }

        val helperTokens = methodTokens.filter { it.length == "helper".length }
        assertTrue(
            helperTokens.size >= 2,
            "Should have METHOD tokens for helper declaration and static call, got ${helperTokens.size}",
        )

        // Verify static method call position points to method name, not class name
        // Line 3: "Utility.helper()" - "helper" starts at column 8
        val staticCallToken = assertNotNull(
            helperTokens.find { it.line == 3 },
            "Should have METHOD token on line 3 for static call",
        )
        assertEquals(8, staticCallToken.startChar, "Static method call token should start at column 8 (method name)")

        // Verify method declaration position points to method name
        // Line 1: "    static def helper() { }" - "helper" starts at column 15
        val declToken = assertNotNull(
            helperTokens.find { it.line == 1 },
            "Should have METHOD token on line 1 for declaration",
        )
        assertEquals(15, declToken.startChar, "Method declaration token should start at column 15 (method name)")
    }

    @Test
    fun `should tokenize constructor call as METHOD`(): Unit = runBlocking {
        val code = """
            class Person {
                String name
            }
            def p = new Person()
        """.trimIndent()

        val uri = tempWorkspace.resolve("Test.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Constructor call should be tokenized (either as CLASS or METHOD depending on implementation)
        // At minimum, we should not crash on ConstructorCallExpression
        assertTrue(tokens.isNotEmpty(), "Should produce tokens without crashing on constructor call")
    }

    @Test
    fun `should tokenize method call with closure argument`(): Unit = runBlocking {
        val code = """
            def list = [1, 2, 3]
            list.each { println it }
        """.trimIndent()

        val uri = tempWorkspace.resolve("Test.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have METHOD token for 'each' method call
        val methodTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.METHOD
        }

        val (eachLine, _) = findPosition(code, "each")!!
        val eachToken = methodTokens.findByLineAndLength(eachLine, "each".length)
        assertTrue(eachToken != null, "Should have METHOD token for each() on line $eachLine")
    }

    @Test
    fun `should handle generic return types in method declarations`(): Unit = runBlocking {
        val code = """
            class MyClass {
                List<String> getItems() { [] }
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("MyClass.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have METHOD token for getItems
        val methodTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.METHOD
        }

        val getItemsToken = assertNotNull(
            methodTokens.find { it.length == "getItems".length },
            "Should have METHOD token for getItems",
        )

        // Line 1: "    List<String> getItems() { [] }"
        // "getItems" starts at column 17 (after "    List<String> ")
        // 4 spaces + "List<String>" (12) + 1 space = 17
        assertEquals(1, getItemsToken.line, "getItems should be on line 1")
        assertEquals(17, getItemsToken.startChar, "getItems should start at column 17")
    }

    @Test
    fun `should handle annotated method declarations`(): Unit = runBlocking {
        val code = """
            class MyClass {
                @Override
                def myMethod() { }
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("MyClass.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have METHOD token for myMethod
        val methodTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.METHOD
        }

        val myMethodToken = assertNotNull(
            methodTokens.find { it.length == "myMethod".length },
            "Should have METHOD token for myMethod",
        )

        // Line 2: "    def myMethod() { }" - "myMethod" starts at column 8
        // 4 spaces + "def" (3) + 1 space = 8
        assertEquals(2, myMethodToken.line, "myMethod should be on line 2")
        assertEquals(8, myMethodToken.startChar, "myMethod should start at column 8 (after 'def ')")
    }

    @Test
    fun `should tokenize receiver in method call expression`(): Unit = runBlocking {
        val code = """
            class MyClass {
                def test() {
                    def binding = [:]
                    binding.setVariable('key', 'value')
                }
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("ReceiverTest.groovy").toUri()
        compilationService.compile(uri, code)
        val astModel = compilationService.getAstModel(uri)!!
        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have VARIABLE token for 'binding' on line 3 (the method call line)
        val variableTokens = tokens.filter { it.tokenType == GroovySemanticTokenProvider.TokenTypes.VARIABLE }
        val bindingTokenOnCallLine = variableTokens.filter { it.line == 3 && it.length == "binding".length }
        assertTrue(
            bindingTokenOnCallLine.isNotEmpty(),
            "Should have VARIABLE token for receiver 'binding' on call line",
        )

        // Should have METHOD token for 'setVariable'
        val methodTokens = tokens.filter { it.tokenType == GroovySemanticTokenProvider.TokenTypes.METHOD }
        val setVariableToken = methodTokens.find { it.length == "setVariable".length }
        assertTrue(setVariableToken != null, "Should have METHOD token for 'setVariable'")
    }

    @Test
    fun `should tokenize class literal expression`(): Unit = runBlocking {
        val code = """
            def cls = String.class
        """.trimIndent()

        val uri = tempWorkspace.resolve("ClassLiteralTest.groovy").toUri()
        compilationService.compile(uri, code)
        val astModel = compilationService.getAstModel(uri)!!
        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have CLASS token for 'String'
        val classTokens = tokens.filter { it.tokenType == GroovySemanticTokenProvider.TokenTypes.CLASS }
        val stringToken = classTokens.find { it.length == "String".length && it.line == 0 }
        assertTrue(stringToken != null, "Should have CLASS token for 'String' in String.class")

        // Should have KEYWORD token for 'class' (not PROPERTY)
        val keywordTokens = tokens.filter { it.tokenType == GroovySemanticTokenProvider.TokenTypes.KEYWORD }
        val classKeywordToken = keywordTokens.find { it.length == "class".length && it.line == 0 }
        assertTrue(classKeywordToken != null, "Should have KEYWORD token for '.class' suffix")
    }

    @Test
    fun `should tokenize receiver in property expression`(): Unit = runBlocking {
        val code = """
            class Person { String name }
            class MyClass {
                def test() {
                    def person = new Person()
                    println person.name
                }
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("PropertyReceiverTest.groovy").toUri()
        compilationService.compile(uri, code)
        val astModel = compilationService.getAstModel(uri)!!
        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have VARIABLE token for 'person' on line 4 (the property access line)
        val variableTokens = tokens.filter { it.tokenType == GroovySemanticTokenProvider.TokenTypes.VARIABLE }
        val personTokenOnAccessLine = variableTokens.filter { it.line == 4 && it.length == "person".length }
        assertTrue(personTokenOnAccessLine.isNotEmpty(), "Should have VARIABLE token for receiver 'person'")

        // Should have PROPERTY token for 'name'
        val propertyTokens = tokens.filter { it.tokenType == GroovySemanticTokenProvider.TokenTypes.PROPERTY }
        val nameToken = propertyTokens.find { it.length == "name".length && it.line == 4 }
        assertTrue(nameToken != null, "Should have PROPERTY token for 'name'")
    }

    @Test
    fun `should tokenize multiple class literals correctly`(): Unit = runBlocking {
        val code = """
            def types = [String.class, Map.class, List.class]
        """.trimIndent()

        val uri = tempWorkspace.resolve("MultiClassLiteralTest.groovy").toUri()
        compilationService.compile(uri, code)
        val astModel = compilationService.getAstModel(uri)!!
        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have CLASS tokens for String, Map, List
        val classTokens = tokens.filter { it.tokenType == GroovySemanticTokenProvider.TokenTypes.CLASS }
        assertTrue(classTokens.any { it.length == "String".length }, "Should have CLASS token for String")
        assertTrue(classTokens.any { it.length == "Map".length }, "Should have CLASS token for Map")
        assertTrue(classTokens.any { it.length == "List".length }, "Should have CLASS token for List")

        // Should have KEYWORD tokens for 'class' (3 occurrences)
        val classKeywords = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.KEYWORD && it.length == "class".length
        }
        assertEquals(3, classKeywords.size, "Should have 3 KEYWORD tokens for '.class'")
    }

    @Test
    fun `should tokenize method annotations as DECORATOR`(): Unit = runBlocking {
        val code = """
            class MyClass {
                @Override
                String toString() { "test" }
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("AnnotationTest.groovy").toUri()
        compilationService.compile(uri, code)
        val astModel = compilationService.getAstModel(uri)!!
        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri)

        // Should have DECORATOR token for @Override
        val decoratorTokens = tokens.filter { it.tokenType == GroovySemanticTokenProvider.TokenTypes.DECORATOR }
        assertTrue(decoratorTokens.isNotEmpty(), "Should have DECORATOR token for @Override annotation")

        // The decorator should be on line 1 (0-indexed) where @Override is
        val overrideDecorator = decoratorTokens.find { it.line == 1 }
        assertTrue(overrideDecorator != null, "Should have DECORATOR token on line 1")
    }

    @Test
    fun `should handle multi-parameter generic types without spaces`(): Unit = runBlocking {
        val code = """
            class MyClass {
                Map<String,Integer> getMap() { [:] }
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("MyClass.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri, sourceText = code)

        // Should have METHOD token for getMap
        val methodTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.METHOD
        }

        val getMapToken = assertNotNull(
            methodTokens.find { it.length == "getMap".length },
            "Should have METHOD token for getMap",
        )

        // Line 1: "    Map<String,Integer> getMap() { [:] }"
        // "getMap" starts at column 24 (after "    Map<String,Integer> ")
        // 4 spaces + "Map<String,Integer>" (19) + 1 space = 24
        assertEquals(1, getMapToken.line, "getMap should be on line 1")
        assertEquals(24, getMapToken.startChar, "getMap should start at column 24")
    }

    @Test
    fun `should handle multi-parameter generic types with spaces`(): Unit = runBlocking {
        val code = """
            class MyClass {
                Map<String, Integer> getMap() { [:] }
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("MyClass.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri, sourceText = code)

        // Should have METHOD token for getMap
        val methodTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.METHOD
        }

        val getMapToken = assertNotNull(
            methodTokens.find { it.length == "getMap".length },
            "Should have METHOD token for getMap",
        )

        // Line 1: "    Map<String, Integer> getMap() { [:] }"
        // "getMap" starts at column 25 (after "    Map<String, Integer> ")
        // 4 spaces + "Map<String, Integer>" (20) + 1 space = 25
        assertEquals(1, getMapToken.line, "getMap should be on line 1")
        assertEquals(25, getMapToken.startChar, "getMap should start at column 25")
    }

    @Test
    fun `should handle method name appearing in comment before declaration on same line`(): Unit = runBlocking {
        // Regression test: If method name appears in a comment before the actual declaration,
        // the regex should not match the comment occurrence.
        // See: https://github.com/albertocavalcante/groovy-lsp/pull/.../files#r... (Copilot review)
        val code = """
            class MyClass {
                /* getMap() doc */ Map<String, Integer> getMap() { [:] }
            }
        """.trimIndent()

        val uri = tempWorkspace.resolve("MyClass.groovy").toUri()
        compilationService.compile(uri, code)

        val astModel = compilationService.getAstModel(uri)!!

        val tokens = GroovySemanticTokenProvider.getSemanticTokens(astModel, uri, sourceText = code)

        // Should have METHOD token for getMap
        val methodTokens = tokens.filter {
            it.tokenType == GroovySemanticTokenProvider.TokenTypes.METHOD
        }

        val getMapToken = assertNotNull(
            methodTokens.find { it.length == "getMap".length },
            "Should have METHOD token for getMap",
        )

        // Line 1: "    /* getMap() doc */ Map<String, Integer> getMap() { [:] }"
        // The method declaration starts at "Map<String, Integer>" position
        // 4 spaces + "/* getMap() doc */ " (19) + "Map<String, Integer> " (21) = 44
        // "getMap" should be at column 44, NOT at column 7 (inside the comment)
        assertEquals(1, getMapToken.line, "getMap should be on line 1")
        assertTrue(
            getMapToken.startChar >= 40,
            "getMap should start at actual declaration column (>=40), not in comment. Got ${getMapToken.startChar}",
        )
    }
}
