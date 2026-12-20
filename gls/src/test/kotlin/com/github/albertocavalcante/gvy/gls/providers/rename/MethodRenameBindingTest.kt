// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.semantics.db.OccurrenceRole
import com.github.albertocavalcante.gvy.semantics.db.SemanticDocumentBuilder
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class MethodRenameBindingTest {
    @TempDir
    lateinit var workspace: Path

    private val rename by lazy { SingleFileRename(workspace) }

    @Test
    fun `renaming a method in one class does not edit explicit this calls in a sibling class`(): Unit = runBlocking {
        val source = """
            class A {
                void helper() {}
                void callA() { this.helper() }
            }
            class B {
                void helper() {}
                void callB() { this.helper() }
            }
        """.trimIndent()

        val expectedA = """
            class A {
                void renamed() {}
                void callA() { this.renamed() }
            }
            class B {
                void helper() {}
                void callB() { this.helper() }
            }
        """.trimIndent()

        val expectedB = """
            class A {
                void helper() {}
                void callA() { this.helper() }
            }
            class B {
                void renamed() {}
                void callB() { this.renamed() }
            }
        """.trimIndent()

        for (line in listOf(1, 2)) {
            val cursor = Position(line, source.lines()[line].indexOf("helper"))
            assertEquals(expectedA, rename.apply(source, cursor, "renamed").getOrThrow())
        }
        for (line in listOf(5, 6)) {
            val cursor = Position(line, source.lines()[line].indexOf("helper"))
            assertEquals(expectedB, rename.apply(source, cursor, "renamed").getOrThrow())
        }
    }

    @Test
    fun `renaming a method in one class does not edit implicit-this calls in a sibling class`(): Unit = runBlocking {
        val source = """
            class A {
                void helper() {}
                void callA() { helper() }
            }
            class B {
                void helper() {}
                void callB() { helper() }
            }
        """.trimIndent()

        val expectedA = """
            class A {
                void renamed() {}
                void callA() { renamed() }
            }
            class B {
                void helper() {}
                void callB() { helper() }
            }
        """.trimIndent()

        val expectedB = """
            class A {
                void helper() {}
                void callA() { helper() }
            }
            class B {
                void renamed() {}
                void callB() { renamed() }
            }
        """.trimIndent()

        for (line in listOf(1, 2)) {
            val cursor = Position(line, source.lines()[line].indexOf("helper"))
            assertEquals(expectedA, rename.apply(source, cursor, "renamed").getOrThrow())
        }
        for (line in listOf(5, 6)) {
            val cursor = Position(line, source.lines()[line].indexOf("helper"))
            assertEquals(expectedB, rename.apply(source, cursor, "renamed").getOrThrow())
        }
    }

    @Test
    fun `renaming a method refuses when a dynamic receiver calls the same name without implicit-this calls`(): Unit =
        runBlocking {
            val dynamicReceivers = listOf("def other", "Object other", "other")
            for (param in dynamicReceivers) {
                val singleClass = """
                    class A {
                        void helper() {}
                        void callA() { this.helper() }
                    }
                    class Caller {
                        void run($param) { other.helper() }
                    }
                """.trimIndent()
                assertRefused(singleClass, Position(1, singleClass.lines()[1].indexOf("helper")))
                assertRefused(singleClass, Position(5, singleClass.lines()[5].indexOf("helper")))

                val multiClass = """
                    class A {
                        void helper() {}
                        void callA() { this.helper() }
                    }
                    class B {
                        void helper() {}
                        void callB() { this.helper() }
                        void run($param) { other.helper() }
                    }
                """.trimIndent()
                assertRefused(multiClass, Position(1, multiClass.lines()[1].indexOf("helper")))
                assertRefused(multiClass, Position(5, multiClass.lines()[5].indexOf("helper")))
            }
        }

    @Test
    fun `renaming an overriding or interface contract method refuses even without implicit-this calls`(): Unit =
        runBlocking {
            val overriding = """
                class Base {
                    void helper() {}
                    void callBase() { this.helper() }
                }
                class Child extends Base {
                    void helper() {}
                    void callChild() { this.helper() }
                }
            """.trimIndent()
            assertRefused(overriding, Position(1, overriding.lines()[1].indexOf("helper")))
            assertRefused(overriding, Position(5, overriding.lines()[5].indexOf("helper")))

            val binaryInterface = """
                class Base implements java.util.concurrent.ThreadFactory {
                    Thread newThread(Runnable r) { new Thread(r) }
                    Thread make(Runnable r) { this.newThread(r) }
                }
            """.trimIndent()
            assertRefused(binaryInterface, Position(1, binaryInterface.lines()[1].indexOf("newThread")))

            val overloaded = """
                class Service {
                    void helper() {}
                    void helper(int x) {}
                    void call() { this.helper() }
                }
            """.trimIndent()
            assertRefused(overloaded, Position(1, overloaded.lines()[1].indexOf("helper")))
        }

    @Test
    fun `renaming a method with typed receiver and static calls renames only proven calls`(): Unit = runBlocking {
        val source = """
            class A {
                void helper() {}
                static void util() {}
                void callA() {
                    this.helper()
                    helper()
                    A.util()
                }
            }
            class B {
                void helper() {}
                void callBoth(A a) {
                    this.helper()
                    a.helper()
                }
            }
        """.trimIndent()

        val expectedHelper = """
            class A {
                void renamed() {}
                static void util() {}
                void callA() {
                    this.renamed()
                    renamed()
                    A.util()
                }
            }
            class B {
                void helper() {}
                void callBoth(A a) {
                    this.helper()
                    a.renamed()
                }
            }
        """.trimIndent()

        val helperCursor = Position(1, source.lines()[1].indexOf("helper"))
        assertEquals(expectedHelper, rename.apply(source, helperCursor, "renamed").getOrThrow())

        val utilCursor = Position(2, source.lines()[2].indexOf("util"))
        assertEquals(source.replace("util", "tool"), rename.apply(source, utilCursor, "tool").getOrThrow())
    }

    @Test
    fun `renaming a method refuses when an opaque closure in another class calls the same name`(): Unit = runBlocking {
        val source = """
            class A {
                void helper() {}
                void callA() { this.helper() }
            }
            class B {
                void run(A a) {
                    a.with { helper() }
                }
            }
        """.trimIndent()

        assertRefused(source, Position(1, source.lines()[1].indexOf("helper")))
    }

    @Test
    fun `renaming a method refuses when a reassigned dynamic receiver initially holds a sibling class`(): Unit =
        runBlocking {
            for (type in listOf("def", "Object", "java.lang.Object")) {
                val source = """
                    class A {
                        void helper() {}
                        void callA() { this.helper() }
                    }
                    class B {
                        void helper() {}
                        void callB() { this.helper() }
                    }
                    class Caller {
                        void run() {
                            $type x = new B()
                            x = new A()
                            x.helper()
                        }
                    }
                """.trimIndent()

                assertRefused(source, Position(1, source.lines()[1].indexOf("helper")))
                assertRefused(source, Position(5, source.lines()[5].indexOf("helper")))
            }
        }

    @Test
    fun `renaming a subclass method refuses when a superclass receiver calls the same name`(): Unit = runBlocking {
        val source = """
            class Base {}
            class Sub extends Base {
                void helper() {}
                void callSub() { this.helper() }
            }
            class Caller {
                void run(Base b) { b.helper() }
            }
        """.trimIndent()

        assertRefused(source, Position(2, source.lines()[2].indexOf("helper")))
    }

    @Test
    fun `renaming refuses when a non-final class and interface receiver could share a runtime subtype`(): Unit =
        runBlocking {
            val interfaceOwnerWithClassReceiver = """
                interface Contract {
                    void helper()
                }
                class Base {}
                class Caller {
                    void run(Base b) { b.helper() }
                }
            """.trimIndent()
            assertRefused(
                interfaceOwnerWithClassReceiver,
                Position(1, interfaceOwnerWithClassReceiver.lines()[1].indexOf("helper")),
            )

            val classOwnerWithInterfaceReceiver = """
                class A {
                    void helper() {}
                    void callA() { this.helper() }
                }
                class Caller {
                    void run(Runnable r) { r.helper() }
                }
            """.trimIndent()
            assertRefused(
                classOwnerWithInterfaceReceiver,
                Position(1, classOwnerWithInterfaceReceiver.lines()[1].indexOf("helper")),
            )
        }

    @Test
    fun `renaming refuses when a type parameter receiver calls the same name`(): Unit = runBlocking {
        val variableReceiver = """
            class Base {}
            class A {
                void helper() {}
                void callA() { this.helper() }
            }
            class Caller {
                def <T extends Base> void run(T value) { value.helper() }
            }
        """.trimIndent()
        assertRefused(variableReceiver, Position(2, variableReceiver.lines()[2].indexOf("helper")))

        val castReceiver = """
            class Base {}
            class A {
                void helper() {}
                void callA() { this.helper() }
            }
            class Caller {
                def <T extends Base> void run(Object value) { ((T) value).helper() }
            }
        """.trimIndent()
        assertRefused(castReceiver, Position(2, castReceiver.lines()[2].indexOf("helper")))
    }

    @Test
    fun `renaming a non-final class method refuses when an interface call resolves to a same-named contract`(
        @TempDir multiFileRoot: Path,
    ): Unit = runBlocking {
        val nonFinalSource = """
                interface Contract {
                    void helper()
                }
                class A {
                    void helper() {}
                    void callA() { this.helper() }
                }
                class Caller {
                    void run(Contract c) { c.helper() }
                }
        """.trimIndent()

        // Verify SemanticDocumentBuilder resolves c.helper() to Contract#helper() so this tests
        // the non-empty symbols branch specifically.
        rename.open(nonFinalSource)
        val contract = rename.parsedClass("Contract")
        val contractHelper = contract.getDeclaredMethods("helper").single()
        val contractSymbolId = SemanticDocumentBuilder.createMethodSymbolId(contract, contractHelper).id
        val module = checkNotNull(contract.module)
        val doc = SemanticDocumentBuilder(module, rename.uri).build()
        assertTrue(
            doc.findOccurrences(contractSymbolId).any { it.role == OccurrenceRole.CALL },
            "Expected c.helper() to record a resolved CALL occurrence for Contract.helper",
        )

        assertRefused(nonFinalSource, Position(4, nonFinalSource.lines()[4].indexOf("helper")))

        // Separate compilation unit subclassing A and implementing Contract without spelling "helper".
        val documents = DocumentProvider()
        val compilation = GroovyCompilationService(documentProvider = documents)
        compilation.workspaceManager.initializeWorkspace(multiFileRoot)
        val mainFile = multiFileRoot.resolve("Main.groovy")
        val subFile = multiFileRoot.resolve("Sub.groovy")
        Files.writeString(mainFile, nonFinalSource)
        Files.writeString(subFile, "class Sub extends A implements Contract {}\n")
        val mainUri = mainFile.toUri()
        documents.put(mainUri, nonFinalSource)
        compilation.compile(mainUri, nonFinalSource)
        val provider = RenameProvider(compilation, documents)
        val cursor = Position(4, nonFinalSource.lines()[4].indexOf("helper"))
        assertNull(provider.providePrepareRename(mainUri.toString(), cursor))
        val error = assertInstanceOf(
            ResponseErrorException::class.java,
            runCatching { provider.provideRename(mainUri.toString(), cursor, "renamed") }.exceptionOrNull(),
        )
        assertEquals(ResponseErrorCode.InvalidRequest.value, error.responseError.code)

        // Control: a final class cannot be subclassed to implement Contract, so rename succeeds cleanly.
        val finalSource = nonFinalSource.replace("class A {", "final class A {")
        val expectedFinal = finalSource
            .replace("    void helper() {}", "    void renamed() {}")
            .replace("this.helper()", "this.renamed()")
        assertEquals(
            expectedFinal,
            rename.apply(finalSource, Position(4, finalSource.lines()[4].indexOf("helper")), "renamed")
                .getOrThrow(),
        )
    }

    @Test
    fun `renaming an interface method refuses when an implementor inherits the satisfying method`(): Unit =
        runBlocking {
            val source = """
                interface Contract { void helper() }
                class Base { void helper() {} }
                class Impl extends Base implements Contract {}
            """.trimIndent()
            assertRefused(source, Position(0, source.lines()[0].indexOf("helper")))
            val control = source.replace(
                "class Impl extends Base implements Contract {}",
                "class Impl implements Contract { void helper() {} }",
            )
            assertRefused(control, Position(0, source.lines()[0].indexOf("helper")))
            val lone = "interface Contract { void helper() }\nclass Base { void helper() {} }"
            assertEquals(
                lone.replaceFirst("helper", "renamed"),
                rename.apply(lone, Position(0, lone.indexOf("helper")), "renamed").getOrThrow(),
            )

            val binarySuper = """
                interface Contract { void run() }
                class Impl extends Thread implements Contract {}
            """.trimIndent()
            assertRefused(binarySuper, Position(0, binarySuper.lines()[0].indexOf("run")))
        }

    @Test
    fun `renaming a final class method refuses when a GroovyObject receiver calls it`(): Unit = runBlocking {
        val source = """
            final class A { void helper() {} }
            class Use { void go(GroovyObject g) { g.helper() } }
        """.trimIndent()
        assertRefused(source, Position(0, source.lines()[0].indexOf("helper")))
    }

    @Test
    fun `renaming a method refuses when a trait body calls the same name on this`(): Unit = runBlocking {
        val source = """
            class A { void helper() {} }
            trait T { void go() { this.helper() } }
            class C extends A implements T {}
        """.trimIndent()
        assertRefused(source, Position(0, source.lines()[0].indexOf("helper")))
    }

    @Test
    fun `renaming a method refuses when the destination name duplicates an existing signature`(): Unit = runBlocking {
        val source = """
            class A {
                void helper() {}
                void renamed() {}
                void callA() { helper() }
            }
            class B {
                void helper() {}
                void callB() { helper() }
            }
        """.trimIndent()
        val cursor = Position(1, source.lines()[1].indexOf("helper"))
        val error = assertInstanceOf(
            ResponseErrorException::class.java,
            rename.apply(source, cursor, "renamed").exceptionOrNull(),
        )
        assertEquals(ResponseErrorCode.InvalidRequest.value, error.responseError.code)

        val expectedFresh = source
            .replace("    void helper() {}\n    void renamed()", "    void fresh() {}\n    void renamed()")
            .replace("callA() { helper() }", "callA() { fresh() }")
        assertEquals(expectedFresh, rename.apply(source, cursor, "fresh").getOrThrow())
    }

    @Test
    fun `renaming a non-final class method refuses when a module interface declares the same name`(): Unit =
        runBlocking {
            val source = """
                interface Contract {
                    void helper()
                }
                class A {
                    void helper() {}
                    void callA() { this.helper() }
                }
            """.trimIndent()
            assertRefused(source, Position(4, source.lines()[4].indexOf("helper")))

            val finalSource = source.replace("class A {", "final class A {")
            val expectedFinal = finalSource
                .replace("    void helper() {}", "    void renamed() {}")
                .replace("this.helper()", "this.renamed()")
            assertEquals(
                expectedFinal,
                rename.apply(finalSource, Position(4, finalSource.lines()[4].indexOf("helper")), "renamed")
                    .getOrThrow(),
            )
        }

    @Test
    fun `renaming an interface method allows an abstract implementor without a conflicting method`(): Unit =
        runBlocking {
            val source = """
                interface Contract { void helper() }
                abstract class Impl implements Contract {}
            """.trimIndent()
            assertEquals(
                source.replace("helper", "renamed"),
                rename.apply(source, Position(0, source.indexOf("helper")), "renamed").getOrThrow(),
            )
        }

    @Test
    fun `renaming a non-final class method refuses when a trait declares and calls the same name on this`(): Unit =
        runBlocking {
            val source = """
                class A { void helper() {} }
                trait T {
                    abstract void helper()
                    void go() { this.helper() }
                }
            """.trimIndent()
            assertRefused(source, Position(0, source.lines()[0].indexOf("helper")))
        }

    @Test
    fun `renaming refuses when a sibling class with the same method calls it inside an opaque closure`(): Unit =
        runBlocking {
            val source = """
                class A {
                    void helper() {}
                    void callA() { this.helper() }
                }
                class B {
                    void helper() {}
                    void run(A a) {
                        a.with { helper() }
                    }
                }
            """.trimIndent()
            assertRefused(source, Position(1, source.lines()[1].indexOf("helper")))
            assertRefused(source, Position(5, source.lines()[5].indexOf("helper")))
        }

    @Test
    fun `renaming refuses when a closure literal with runtime delegate calls the same name implicitly`(): Unit =
        runBlocking {
            val source = """
                class A {
                    void helper() {}
                }
                class B {
                    void helper() {}
                    void run(A a) {
                        def cl = { helper() }
                        cl.delegate = a
                        cl()
                    }
                }
            """.trimIndent()
            assertRefused(source, Position(1, source.lines()[1].indexOf("helper")))
            assertRefused(source, Position(4, source.lines()[4].indexOf("helper")))
        }

    @Test
    fun `renaming a static method refuses when a java lang Class variable calls the same name`(): Unit = runBlocking {
        val source = """
                class A {
                    static void helper() {}
                    static void run(Class c) {
                        c.helper()
                    }
                }
        """.trimIndent()
        assertRefused(source, Position(1, source.lines()[1].indexOf("helper")))
    }

    @Test
    fun `renaming refuses destination names that collide with superclass or subclass methods`(): Unit = runBlocking {
        val source = """
                class Base {
                    void helper() {}
                    void callHelper() { this.helper() }
                }
                class Sub extends Base {
                    void takenInSub() {}
                }
        """.trimIndent()
        val cursor = Position(1, source.lines()[1].indexOf("helper"))
        for (badName in listOf("toString", "takenInSub", "invokeMethod")) {
            val error = assertInstanceOf(
                ResponseErrorException::class.java,
                rename.apply(source, cursor, badName).exceptionOrNull(),
                "Expected rename to $badName to be refused",
            )
            assertEquals(ResponseErrorCode.InvalidRequest.value, error.responseError.code)
        }
    }

    @Test
    fun `renaming refuses destination names that create same-class overloads or outer-inner shadowing`(): Unit =
        runBlocking {
            val overloadSource = """
                class A {
                    void helper(String s) {}
                    void target(Object o) {}
                    void callA() { this.helper("x") }
                }
            """.trimIndent()
            val overloadCursor = Position(1, overloadSource.lines()[1].indexOf("helper"))
            val overloadError = assertInstanceOf(
                ResponseErrorException::class.java,
                rename.apply(overloadSource, overloadCursor, "target").exceptionOrNull(),
            )
            assertEquals(ResponseErrorCode.InvalidRequest.value, overloadError.responseError.code)

            val nestedSource = """
                class Outer {
                    void outerTarget() {}
                    void outerHelper() { this.outerTarget() }
                    class Inner {
                        void innerTarget() {}
                        void innerHelper() { outerHelper() }
                    }
                }
            """.trimIndent()
            val innerCursor = Position(5, nestedSource.lines()[5].indexOf("innerHelper"))
            val innerError = assertInstanceOf(
                ResponseErrorException::class.java,
                rename.apply(nestedSource, innerCursor, "outerTarget").exceptionOrNull(),
            )
            assertEquals(ResponseErrorCode.InvalidRequest.value, innerError.responseError.code)

            val outerCursor = Position(2, nestedSource.lines()[2].indexOf("outerHelper"))
            val outerError = assertInstanceOf(
                ResponseErrorException::class.java,
                rename.apply(nestedSource, outerCursor, "innerTarget").exceptionOrNull(),
            )
            assertEquals(ResponseErrorCode.InvalidRequest.value, outerError.responseError.code)
        }

    private suspend fun assertRefused(source: String, cursor: Position) {
        assertNull(rename.prepare(source, cursor).getOrThrow())
        val error = assertInstanceOf(
            ResponseErrorException::class.java,
            rename.apply(source, cursor, "renamed").exceptionOrNull(),
        )
        assertEquals(ResponseErrorCode.InvalidRequest.value, error.responseError.code)
    }
}
