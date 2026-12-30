// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.symbols

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CompileUnit
import org.codehaus.groovy.ast.ModuleNode
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SymbolIndexBuildAndDetachmentTest {

    private val parser = GroovyParserFacade()

    @Test
    fun `buildFromVisitor matches sequential add parity across all symbol maps`() {
        val uri = URI.create("file:///Parity.groovy")
        val content = """
            package com.example
            import java.util.List
            import java.io.*
            import static java.lang.Math.max

            class Parity {
                String label = "initial"
                private int count = 42

                Parity(String label) {
                    this.label = label
                }

                String describe(int times = 1) {
                    def local = label + times
                    return local
                }
            }
        """.trimIndent()

        val result = parser.parse(ParseRequest(uri = uri, content = content))
        result.compilationUnit.classLoader.use {
            val batched = SymbolIndex().buildFromVisitor(result.astModel)
            var sequential = SymbolIndex()
            batched.getSymbols(uri).forEach { sequential = sequential.add(it) }

            assertEquals(sequential.symbols, batched.symbols)
            assertEquals(sequential.symbolsByName, batched.symbolsByName)
            assertEquals(sequential.symbolsByCategory, batched.symbolsByCategory)
            assertTrue(batched.findAll<Symbol.Class>(uri).any { it.name == "Parity" })
            assertTrue(batched.findAll<Symbol.Method>(uri).any { it.name == "describe" })
            assertTrue(batched.findAll<Symbol.Field>(uri).any { it.name == "count" })
            assertTrue(batched.findAll<Symbol.Property>(uri).any { it.name == "label" })
            assertTrue(batched.findAll<Symbol.Import>(uri).isNotEmpty())
        }
    }

    @Test
    fun `detachAst releases CompileUnit, SourceUnit, and bodies while preserving declarations and imports`() {
        val uri = URI.create("file:///Detached.groovy")
        val content = """
            package com.example.detached
            import java.util.ArrayList as Arr
            import java.io.*
            import static java.lang.Math.PI

            class Sample {
                String greeting = "hello"
                private int secret = 7

                Sample(String greeting) {
                    this.greeting = greeting
                }

                String greet(String target = "world") {
                    def combined = greeting + " " + target
                    return combined
                }
            }
        """.trimIndent()

        val result = parser.parse(ParseRequest(uri = uri, content = content))
        result.compilationUnit.classLoader.use {
            val index = SymbolIndex().buildFromVisitor(result.astModel)
            index.detachAst()

            val classSymbol = index.findAll<Symbol.Class>(uri).single { it.name == "Sample" }
            val classNode = classSymbol.node
            val module = assertNotNull(classNode.module)

            assertNull(module.context, "Detached module must not retain SourceUnit")
            assertNull(module.unit, "Detached module must not retain CompileUnit")
            assertNull(classNode.compileUnit, "Detached ClassNode must not retain CompileUnit")

            assertEquals("com.example.detached", classSymbol.packageName)
            assertEquals("com.example.detached.Sample", classSymbol.fullyQualifiedName)
            assertTrue(module.imports.any { it.alias == "Arr" && it.className == "java.util.ArrayList" })
            assertTrue(module.starImports.any { it.packageName == "java.io." })
            assertTrue(module.staticImports.containsKey("PI"))

            val greetMethod = classNode.methods.single { it.name == "greet" }
            assertNull(greetMethod.code, "Method body should be cleared on detached AST")
            assertNull(greetMethod.parameters.single().initialExpression, "Parameter initializer should be cleared")

            val ctor = classNode.declaredConstructors.single()
            assertNull(ctor.code, "Constructor body should be cleared on detached AST")

            val secretField = index.findAll<Symbol.Field>(uri).single { it.name == "secret" }
            assertEquals("7", secretField.initialValue, "Captured initial value text must be preserved")
            assertNull(secretField.node.initialValueExpression, "Field initializer AST should be cleared")
        }
    }

    @Test
    fun `detachAst clears retained compileUnit when ClassNode module is already null`() {
        val moduleWithUnit = ModuleNode(CompileUnit(null, null))
        val orphanClass = ClassNode("com.example.Orphan", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        moduleWithUnit.addClass(orphanClass)
        orphanClass.module = null
        assertNotNull(orphanClass.compileUnit, "Precondition: Groovy 4 retains compileUnit after setModule(null)")

        val index = SymbolIndex().add(Symbol.Class.from(orphanClass, URI.create("file:///Orphan.groovy")))
        index.detachAst()

        assertNull(orphanClass.compileUnit, "detachAst must clear compileUnit even when module was already null")
        assertNull(orphanClass.module, "detachAst must leave module null when class had no module")
    }
}
