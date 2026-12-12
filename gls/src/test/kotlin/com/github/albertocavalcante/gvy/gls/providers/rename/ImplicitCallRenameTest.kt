// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ImplicitCallRenameTest {
    @TempDir
    lateinit var workspace: Path

    private val rename by lazy { SingleFileRename(workspace) }

    @Test
    fun `inherited call prepares the selector and edits the declaration and both calls`(): Unit = runBlocking {
        val source = """
            class Base { int read() { 1 } }
            class Child extends Base {
                int value(Base b) { /* 🍎 */ return read() + b.read() }
            }
        """.trimIndent()
        val column = source.lines()[2].indexOf("read")
        val start = Position(2, column)
        val prepared = checkNotNull(rename.prepare(source, start).getOrThrow())
        assertEquals("read", prepared.placeholder)
        assertEquals(Range(start, Position(2, column + 4)), prepared.range)
        val result = rename.apply(source, Position(2, column + 3), "fetch").getOrThrow()
        assertEquals(source.replace("read()", "fetch()"), result)
    }

    @Test
    fun `overrides and overloads cannot be disambiguated by the reference collector`(): Unit = runBlocking {
        refuse("int read() { 2 }")
        refuse("int read(String text) { 2 }")
    }

    @Test
    fun `delegate ambiguity anywhere in the proposed edits blocks the rename`(): Unit = runBlocking {
        refuse("", "other.with { read() }")
        refuse("", "other.with { [1].each { read() } }")
        refuse("def another(other) { other.with { read() } }")
    }

    @Test
    fun `a same named declaration outside the receiver hierarchy is insufficient`(): Unit = runBlocking {
        refuse("", parent = "")
    }

    @Test
    fun `a closure variable invocation does not rename the inherited method`(): Unit = runBlocking {
        val source = """
            class Base { int read() { 1 } }
            class Child extends Base {
                def value() { def read = { 2 }; return read() }
            }
        """.trimIndent()
        val cursor = Position(2, source.lines()[2].lastIndexOf("read"))
        val result = rename.apply(source, cursor, "fetch").getOrThrow()
        assertEquals(source.replace("def read =", "def fetch =").replace("return read()", "return fetch()"), result)
    }

    @Test
    fun `a call on an unrelated typed receiver stays untouched`(): Unit = runBlocking {
        val source = """
            class Base { int read() { 1 } }
            class Child extends Base {
                int value() { return read() + new java.io.StringReader("abc").read() }
            }
        """.trimIndent()
        val cursor = Position(2, source.lines()[2].indexOf("read"))
        val result = rename.apply(source, cursor, "fetch").getOrThrow()
        assertEquals(source.replace("int read()", "int fetch()").replace("return read()", "return fetch()"), result)
    }

    @Test
    fun `parentheses and literal arguments cannot initiate a method rename`(): Unit = runBlocking {
        val source = """
            class Base { int read(int number) { number } }
            class Child extends Base {
                int value() { return read(42) }
            }
        """.trimIndent()
        val open = source.lines()[2].indexOf("(42)")
        for (column in open..open + 1) {
            val cursor = Position(2, column)
            assertNull(rename.prepare(source, cursor).getOrThrow())
            val error = rename.apply(source, cursor, "fetch").exceptionOrNull()
            assertInstanceOf(ResponseErrorException::class.java, error)
        }
    }

    @Test
    fun `method pointer must not be left behind`(): Unit = runBlocking {
        refuse("", "def p = this.&read; return read() + p()")
    }

    @Test
    fun `initial type inference cannot prove a reassigned receiver`(): Unit = runBlocking {
        for (type in listOf("def", "Object", "java.lang.Object")) {
            refuse("", "$type b = new Base(); b = new java.io.StringReader('abc'); return read() + b.read()")
        }
    }

    @Test
    fun `binary interface contract is not a local rename`(): Unit = runBlocking {
        val source = """
            class Base implements java.util.concurrent.ThreadFactory {
                Thread newThread(Runnable r) { new Thread(r) }
            }
            class Child extends Base { def value(Runnable r) { newThread(r) } }
        """.trimIndent()
        val contract = " implements java.util.concurrent.ThreadFactory"
        val onChild = source.replace(contract, "").replace("extends Base", "extends Base$contract")
        for (example in listOf(source, onChild)) {
            assertRefused(example, Position(3, example.lines()[3].indexOf("newThread")))
            assertRefused(example, Position(1, example.lines()[1].indexOf("newThread")))
        }
    }

    @Test
    fun `a matching return type is not the method identifier`(): Unit = runBlocking {
        val source = """
            class Token {}
            class Base { Token Token() { new Token() } }
            class Child extends Base { def value() { Token() } }
        """.trimIndent()
        val cursor = Position(2, source.lines()[2].indexOf("Token"))
        // The implicit default constructor leaves an unresolved use of Token, so fail closed.
        assertRefused(source, cursor)
        val resolved = source.replace("class Token {}", "class Token { Token() {} }")
        val result = rename.apply(resolved, cursor, "fetch").getOrThrow()
        val expected = resolved.replace("Token Token()", "Token fetch()").replace("{ Token() }", "{ fetch() }")
        assertEquals(expected, result)
    }

    @Test
    fun `direct constructors and casts have no variable binding to reassign`(): Unit = runBlocking {
        val source = """
            class Base { int read() { 1 } }
            class Child extends Base {
                int f(Object b) { read() + new Base().read() + ((Base) b).read() }
            }
        """.trimIndent()
        for (line in listOf(0, 2)) {
            val cursor = Position(line, source.lines()[line].indexOf("read"))
            val result = rename.apply(source, cursor, "fetch").getOrThrow()
            assertEquals(source.replace("read()", "fetch()"), result)
        }
    }

    @Test
    fun `a super call and an implicit call share the inherited declaration`(): Unit = runBlocking {
        val source = """
            class Base { int read() { 1 } }
            class Child extends Base { int f() { read() + super.read() } }
        """.trimIndent()
        val cursor = Position(1, source.lines()[1].indexOf("read"))
        val result = rename.apply(source, cursor, "fetch").getOrThrow()
        assertEquals(source.replace("read()", "fetch()"), result)
    }

    @Test
    fun `quoted method declarations retain their delimiters`(): Unit = runBlocking {
        for (quote in listOf("'", "\"", "'".repeat(3), "\"".repeat(3))) {
            val source = "class Use { def ${quote}read$quote /* gap */ () {} }"
            val cursor = Position(0, source.indexOf("read"))
            val prepared = checkNotNull(rename.prepare(source, cursor).getOrThrow())
            assertEquals(Range(cursor, Position(0, cursor.character + 4)), prepared.range)
            assertEquals(source.replace("read", "fetch"), rename.apply(source, cursor, "fetch").getOrThrow())

            val decoy = "class Use { def /* read() */ ${quote}read$quote() {}; def f() { read() } }"
            val expected = "class Use { def /* read() */ ${quote}fetch$quote() {}; def f() { fetch() } }"
            for (column in listOf(decoy.indexOf(quote) + quote.length, decoy.lastIndexOf("read"))) {
                assertEquals(expected, rename.apply(decoy, Position(0, column), "fetch").getOrThrow())
            }
        }
    }

    private suspend fun refuse(member: String, expression: String = "read()", parent: String = "extends Base") {
        val source = """
            class Base { int read() { 1 } }
            class Child $parent {
                $member
                def value(other) { $expression }
            }
        """.trimIndent()
        assertRefused(source, Position(3, source.lines()[3].indexOf("read()")))
        assertRefused(source, Position(0, source.lines()[0].indexOf("read()")))
    }

    private suspend fun assertRefused(source: String, cursor: Position) {
        assertNull(rename.prepare(source, cursor).getOrThrow())
        val error = assertInstanceOf(
            ResponseErrorException::class.java,
            rename.apply(source, cursor, "fetch").exceptionOrNull(),
        )
        assertEquals(ResponseErrorCode.InvalidRequest.value, error.responseError.code)
    }
}
