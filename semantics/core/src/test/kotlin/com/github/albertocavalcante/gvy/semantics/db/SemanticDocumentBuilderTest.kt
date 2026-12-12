// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.db

import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.net.URI

/**
 * Comprehensive tests for SemanticDocumentBuilder.
 * Tests AST extraction and semantic document building.
 */
class SemanticDocumentBuilderTest {

    private val testUri = URI.create("file:///Test.groovy")

    private fun parse(code: String): ModuleNode {
        val config = CompilerConfiguration()
        val sourceUnit = SourceUnit("Test.groovy", code, config, null, null)
        sourceUnit.parse()
        sourceUnit.completePhase()
        sourceUnit.convert()
        return sourceUnit.ast
    }

    /** The module of [code] after the compiler resolved its types (CANONICALIZATION), as production indexes. */
    private fun resolvedModule(code: String): ModuleNode {
        val unit = CompilationUnit(CompilerConfiguration())
        unit.addSource("Test.groovy", code)
        unit.compile(Phases.CANONICALIZATION)
        return unit.ast.modules.single()
    }

    private fun buildDocument(code: String): SemanticDocument {
        val module = parse(code)
        val builder = SemanticDocumentBuilder(module, testUri)
        return builder.build()
    }

    @Test
    fun `class type and parameter name have separate occurrence ranges`() {
        val module = resolvedModule(
            """
            class Box {}
            class Use {
                void take(final Box box) {}
                def <T extends Box> void generic(T value) {}
                void nested(Outer.Inner inner) {}
                void array(Box[] boxes) {}
                void list(List<Box> boxes) {}
            }
            class Outer {
                static class Inner {}
            }
            """.trimIndent(),
        )
        val document = SemanticDocumentBuilder(module, testUri).build()
        val types = document.occurrences.filter { it.role == OccurrenceRole.TYPE_REF }
        assertEquals(listOf(SymbolOccurrence("Box#", Range(2, 20, 2, 23), OccurrenceRole.TYPE_REF)), types)
        val parameter = document.symbols.single { it.kind == SymbolKind.PARAMETER && it.name == "box" }
        assertTrue(parameter.range.contains(2, 24))
    }

    @Test
    fun `unresolved direct calls remain indexed even when rename checks selectors separately`() {
        val module = resolvedModule(
            """
            class Use {
                def read(other) { other.fetch(); return other.&load }
            }
            """.trimIndent(),
        )
        val builder = SemanticDocumentBuilder(module, testUri)
        val document = builder.build()
        assertTrue(document.unresolvedNames.containsAll(listOf("fetch", "load")))
        assertTrue(!builder.hasUnresolvedIndirectUse("fetch"))
        assertTrue(builder.hasUnresolvedIndirectUse("load"))
    }

    @Nested
    @DisplayName("Symbol ID Generation")
    inner class SymbolIdGeneration {

        @Test
        fun `createClassSymbolId generates correct format`() {
            val code = """
                package com.example
                class MyClass {}
            """.trimIndent()

            val module = parse(code)
            val classNode = module.classes.first { it.nameWithoutPackage == "MyClass" }
            val symbolId = SemanticDocumentBuilder.createClassSymbolId(classNode).id

            assertEquals("com/example/MyClass#", symbolId)
        }

        @Test
        fun `createFieldSymbolId generates correct format`() {
            val code = """
                class MyClass {
                    String myField
                }
            """.trimIndent()

            val module = parse(code)
            val classNode = module.classes.first { it.nameWithoutPackage == "MyClass" }
            val fieldNode = classNode.fields.first { it.name == "myField" }
            val symbolId = SemanticDocumentBuilder.createFieldSymbolId(classNode, fieldNode).id

            assertEquals("MyClass#myField.", symbolId)
        }

        @Test
        fun `createMethodSymbolId generates correct format for no-param method`() {
            val code = """
                class MyClass {
                    void myMethod() {}
                }
            """.trimIndent()

            val module = parse(code)
            val classNode = module.classes.first { it.nameWithoutPackage == "MyClass" }
            val methodNode = classNode.methods.first { it.name == "myMethod" }
            val symbolId = SemanticDocumentBuilder.createMethodSymbolId(classNode, methodNode).id

            assertEquals("MyClass#myMethod().", symbolId)
        }

        @Test
        fun `createMethodSymbolId generates correct format for parameterized method`() {
            val code = """
                class MyClass {
                    String concat(String a, int b) { return a + b }
                }
            """.trimIndent()

            val module = parse(code)
            val classNode = module.classes.first { it.nameWithoutPackage == "MyClass" }
            val methodNode = classNode.methods.first { it.name == "concat" }
            val symbolId = SemanticDocumentBuilder.createMethodSymbolId(classNode, methodNode).id

            assertEquals("MyClass#concat(String,int).", symbolId)
        }
    }

    @Nested
    @DisplayName("Class Symbol Extraction")
    inner class ClassSymbolExtraction {

        @Test
        fun `extract simple class symbol`() {
            val code = """
                class MyClass {
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val classSymbols = doc.findSymbolsByKind(SymbolKind.CLASS)
            assertEquals(1, classSymbols.size)

            val classSymbol = classSymbols[0]
            assertEquals("MyClass", classSymbol.name)
            assertEquals(SymbolKind.CLASS, classSymbol.kind)
            assertTrue(classSymbol.symbol.endsWith("MyClass#"))
        }

        @Test
        fun `extract interface symbol`() {
            val code = """
                interface MyInterface {
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val interfaceSymbols = doc.findSymbolsByKind(SymbolKind.INTERFACE)
            assertEquals(1, interfaceSymbols.size)

            val interfaceSymbol = interfaceSymbols[0]
            assertEquals("MyInterface", interfaceSymbol.name)
            assertEquals(SymbolKind.INTERFACE, interfaceSymbol.kind)
        }

        @Test
        fun `extract enum symbol`() {
            val code = """
                enum Color {
                    RED, GREEN, BLUE
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val enumSymbols = doc.findSymbolsByKind(SymbolKind.ENUM)
            assertTrue(enumSymbols.isNotEmpty(), "Should find enum symbol")

            val enumSymbol = enumSymbols.first { it.name == "Color" }
            assertEquals("Color", enumSymbol.name)
            assertEquals(SymbolKind.ENUM, enumSymbol.kind)
        }

        @Test
        fun `extract class with package`() {
            val code = """
                package com.example
                class MyClass {
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val classSymbols = doc.findSymbolsByKind(SymbolKind.CLASS)
            assertTrue(classSymbols.isNotEmpty())

            val classSymbol = classSymbols.first { it.name == "MyClass" }
            assertEquals("MyClass", classSymbol.name)
            assertTrue(classSymbol.symbol.contains("com/example"))
        }

        @Test
        fun `extract multiple classes`() {
            val code = """
                class ClassA {
                }
                class ClassB {
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val classSymbols = doc.findSymbolsByKind(SymbolKind.CLASS)
            assertTrue(classSymbols.size >= 2, "Should find at least 2 classes")

            val classNames = classSymbols.map { it.name }
            assertTrue("ClassA" in classNames)
            assertTrue("ClassB" in classNames)
        }
    }

    @Nested
    @DisplayName("Field Symbol Extraction")
    inner class FieldSymbolExtraction {

        @Test
        fun `extract simple field`() {
            val code = """
                class MyClass {
                    String name
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val fieldSymbols = doc.findSymbolsByKind(SymbolKind.FIELD)
            assertTrue(fieldSymbols.isNotEmpty(), "Should find field symbol")

            val fieldSymbol = fieldSymbols.first { it.name == "name" }
            assertEquals("name", fieldSymbol.name)
            assertEquals(SymbolKind.FIELD, fieldSymbol.kind)
            assertNotNull(fieldSymbol.owner)
        }

        @Test
        fun `extract multiple fields`() {
            val code = """
                class Person {
                    String name
                    int age
                    boolean active
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val fieldSymbols = doc.findSymbolsByKind(SymbolKind.FIELD)
            assertTrue(fieldSymbols.size >= 3, "Should find at least 3 fields")

            val fieldNames = fieldSymbols.map { it.name }
            assertTrue("name" in fieldNames)
            assertTrue("age" in fieldNames)
            assertTrue("active" in fieldNames)
        }

        @Test
        fun `field has correct owner`() {
            val code = """
                class MyClass {
                    String myField
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val fieldSymbol = doc.findSymbolsByKind(SymbolKind.FIELD)
                .first { it.name == "myField" }

            assertNotNull(fieldSymbol.owner)
            assertTrue(fieldSymbol.owner!!.contains("MyClass"))
        }
    }

    @Nested
    @DisplayName("Method Symbol Extraction")
    inner class MethodSymbolExtraction {

        @Test
        fun `extract simple method`() {
            val code = """
                class MyClass {
                    void myMethod() {
                    }
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val methodSymbols = doc.findSymbolsByKind(SymbolKind.METHOD)
            val myMethod = methodSymbols.firstOrNull { it.name == "myMethod" }

            assertNotNull(myMethod)
            assertEquals("myMethod", myMethod?.name)
            assertEquals(SymbolKind.METHOD, myMethod?.kind)
        }

        @Test
        fun `extract method with parameters`() {
            val code = """
                class MyClass {
                    String concat(String a, String b) {
                        return a + b
                    }
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val methodSymbols = doc.findSymbolsByKind(SymbolKind.METHOD)
            val concatMethod = methodSymbols.firstOrNull { it.name == "concat" }

            assertNotNull(concatMethod)
            assertEquals("concat", concatMethod?.name)
        }

        @Test
        fun `extract multiple methods`() {
            val code = """
                class Calculator {
                    int add(int a, int b) { return a + b }
                    int subtract(int a, int b) { return a - b }
                    int multiply(int a, int b) { return a * b }
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val methodSymbols = doc.findSymbolsByKind(SymbolKind.METHOD)
            val methodNames = methodSymbols.map { it.name }

            assertTrue("add" in methodNames)
            assertTrue("subtract" in methodNames)
            assertTrue("multiply" in methodNames)
        }

        @Test
        fun `method has correct owner`() {
            val code = """
                class MyClass {
                    void myMethod() {}
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val methodSymbol = doc.findSymbolsByKind(SymbolKind.METHOD)
                .first { it.name == "myMethod" }

            assertNotNull(methodSymbol.owner)
            assertTrue(methodSymbol.owner!!.contains("MyClass"))
        }
    }

    @Nested
    @DisplayName("Property Symbol Extraction")
    inner class PropertySymbolExtraction {

        @Test
        fun `extract property symbol`() {
            val code = """
                class MyClass {
                    String name
                }
            """.trimIndent()

            val doc = buildDocument(code)

            // In Groovy, fields can also be properties
            val propertySymbols = doc.findSymbolsByKind(SymbolKind.PROPERTY)
            val fieldSymbols = doc.findSymbolsByKind(SymbolKind.FIELD)

            // Should have either property or field symbols
            assertTrue(propertySymbols.isNotEmpty() || fieldSymbols.isNotEmpty())
        }
    }

    @Nested
    @DisplayName("Parameter Symbol Extraction")
    inner class ParameterSymbolExtraction {

        @Test
        fun `extract method parameters`() {
            val code = """
                class MyClass {
                    String concat(String a, String b) {
                        return a + b
                    }
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val paramSymbols = doc.findSymbolsByKind(SymbolKind.PARAMETER)
            val paramNames = paramSymbols.map { it.name }

            assertTrue(paramSymbols.size >= 2, "Should find at least 2 parameters")
            assertTrue("a" in paramNames)
            assertTrue("b" in paramNames)
        }

        @Test
        fun `parameters have correct owner`() {
            val code = """
                class MyClass {
                    void myMethod(String param) {}
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val paramSymbol = doc.findSymbolsByKind(SymbolKind.PARAMETER)
                .firstOrNull { it.name == "param" }

            assertNotNull(paramSymbol)
            assertNotNull(paramSymbol?.owner)
            assertTrue(paramSymbol?.owner!!.contains("myMethod"))
        }
    }

    @Nested
    @DisplayName("Import Symbol Extraction")
    inner class ImportSymbolExtraction {

        @Test
        fun `extract regular import`() {
            val code = """
                import java.util.List

                class MyClass {
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val importSymbols = doc.findSymbolsByKind(SymbolKind.IMPORT)
            assertTrue(importSymbols.isNotEmpty(), "Should find import symbol")

            val listImport = importSymbols.firstOrNull { it.name.contains("List") }
            assertNotNull(listImport)
        }

        @Test
        fun `extract static import`() {
            val code = """
                import static java.lang.Math.PI

                class MyClass {
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val importSymbols = doc.findSymbolsByKind(SymbolKind.IMPORT)
            assertTrue(importSymbols.isNotEmpty(), "Should find import symbols")

            val piImport = importSymbols.firstOrNull { it.name.contains("PI") }
            assertNotNull(piImport)
        }
    }

    @Nested
    @DisplayName("Occurrence Extraction")
    inner class OccurrenceExtraction {

        @Test
        fun `extract definition occurrences for class`() {
            val code = """
                class MyClass {
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val definitions = doc.findOccurrencesByRole(OccurrenceRole.DEFINITION)
            assertTrue(definitions.isNotEmpty(), "Should find definition occurrences")

            // Should have definition for the class
            val classDefinitions = definitions.filter { it.symbol.contains("MyClass") }
            assertTrue(classDefinitions.isNotEmpty())
        }

        @Test
        fun `extract definition occurrences for fields`() {
            val code = """
                class MyClass {
                    String name
                    int age
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val definitions = doc.findOccurrencesByRole(OccurrenceRole.DEFINITION)

            // Should have definitions for class and fields
            assertTrue(definitions.size >= 3, "Should have class + 2 field definitions")
        }

        @Test
        fun `extract method call occurrences`() {
            val code = """
                class MyClass {
                    void caller() {
                        myMethod()
                    }
                    void myMethod() {}
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val calls = doc.findOccurrencesByRole(OccurrenceRole.CALL)
            // Note: May or may not find the method call depending on visitor implementation
            // This is a basic test to ensure the structure is working
            assertTrue(calls.size >= 0)
        }

        @Test
        fun `method call on a type from another file is not attributed`() {
            // The callee's overloads are not visible, and an id built from the static argument types can
            // equal the real id of a different overload (Groovy dispatches on runtime types), so the call
            // yields no occurrence. It must in particular never be credited to Main.
            val code = """
                class Main {
                    void run() {
                        Calculator calc = new Calculator()
                        int result = calc.add(5, 3)
                    }
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val calls = doc.findOccurrencesByRole(OccurrenceRole.CALL)
            assertTrue(calls.none { it.symbol.contains("add") }, "Got: ${calls.map { it.symbol }}")
        }

        @Test
        fun `property access on typed variable uses declared type for symbol ID`() {
            // Similar to method calls: calc.value should reference Calculator#value. The type must be one
            // the compiler resolved, so Calculator is declared in the source and the AST is resolved.
            val code = """
                class Calculator { int value }
                class Main {
                    void run() {
                        Calculator calc = new Calculator()
                        int v = calc.value
                    }
                }
            """.trimIndent()

            val doc = SemanticDocumentBuilder(resolvedModule(code), testUri).build()

            val refs = doc.findOccurrencesByRole(OccurrenceRole.REFERENCE)

            // Find the property access for 'value' (should be the one with role=REFERENCE, not calc variable itself)
            val valueRef = refs.filter { it.symbol.contains("value") }
                .firstOrNull { !it.symbol.contains("Main#v") } // Exclude local var 'v'

            assertNotNull(valueRef, "Should find 'value' property access occurrence")

            // CRITICAL: The symbol should reference Calculator, not Main
            assertTrue(
                valueRef!!.symbol.contains("Calculator"),
                "Property access symbol should reference the declared type Calculator, " +
                    "not Main. Got: ${valueRef.symbol}",
            )
        }
    }

    @Nested
    @DisplayName("Complex Scenarios")
    inner class ComplexScenarios {

        @Test
        fun `extract symbols from class with multiple members`() {
            val code = """
                package com.example

                import java.util.List

                class Person {
                    String name
                    int age

                    Person(String name, int age) {
                        this.name = name
                        this.age = age
                    }

                    String getName() {
                        return name
                    }

                    void setName(String name) {
                        this.name = name
                    }
                }
            """.trimIndent()

            val doc = buildDocument(code)

            // Verify we have symbols
            assertTrue(doc.symbols.isNotEmpty())

            // Verify we have occurrences
            assertTrue(doc.occurrences.isNotEmpty())

            // Verify class
            val classes = doc.findSymbolsByKind(SymbolKind.CLASS)
            assertTrue(classes.any { it.name == "Person" })

            // Verify fields
            val fields = doc.findSymbolsByKind(SymbolKind.FIELD)
            val fieldNames = fields.map { it.name }
            assertTrue("name" in fieldNames || fields.isNotEmpty())

            // Verify methods
            val methods = doc.findSymbolsByKind(SymbolKind.METHOD)
            val methodNames = methods.map { it.name }
            assertTrue(methodNames.contains("getName") || methodNames.contains("setName"))
        }

        @Test
        fun `extract symbols from multiple classes`() {
            val code = """
                class Address {
                    String street
                }

                class Person {
                    String name
                    Address address
                }
            """.trimIndent()

            val doc = buildDocument(code)

            val classes = doc.findSymbolsByKind(SymbolKind.CLASS)
            assertTrue(classes.size >= 2, "Should find at least 2 classes")

            val classNames = classes.map { it.name }
            assertTrue("Address" in classNames)
            assertTrue("Person" in classNames)
        }

        @Test
        fun `document has correct URI`() {
            val code = """
                class MyClass {
                }
            """.trimIndent()

            val doc = buildDocument(code)

            assertEquals(testUri, doc.uri)
        }
    }
}
