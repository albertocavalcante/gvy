// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WorkspaceBodyMissesTest {
    @TempDir lateinit var directory: Path

    private val parser = GroovyParserFacade()

    private fun request(other: String) = ParseRequest(
        uri = URI.create("file:///Requested.groovy"),
        content = "import absent.Library\nclass Requested { Other value }",
        workspaceSources = listOf(Files.writeString(directory.resolve("Other.groovy"), other)),
        compilePhase = Phases.CANONICALIZATION,
    )

    @Test
    fun `only actual Groovy misses join the import retry`() {
        val result = parser.parse(
            request(
                """
                import java.util.AbstractMap as alias
                class Other {
                    def build(value) {
                        new java.util.ArrayList()
                        new alias.SimpleEntry('key', value)
                        if (value instanceof absent.Marker) return new absent.Dependency()
                    }
                }
                """.trimIndent(),
            ),
        )
        result.compilationUnit.classLoader.use {
            assertEquals(listOf("absent.Library", "absent.Marker", "absent.Dependency"), result.outcome.stubbedClasses)
            assertEquals(2L, assertNotNull(result.compilationWork).compilerAttempts)
            assertEquals(Phases.CANONICALIZATION, result.outcome.achievedPhase)
            assertTrue(result.outcome.excludedSources.isEmpty())
        }
    }

    @Test
    fun `a shared missing constructor stays visible on the requested file`() {
        val request = request("class Other { def build() { new absent.Shared() } }")
        val content = request.content + "\nclass More { def m() { new absent.Shared() } }"
        val result = parser.parse(request.copy(content = content))
        result.compilationUnit.classLoader.use {
            assertEquals(
                listOf("unable to resolve class absent.Library", "unable to resolve class absent.Shared"),
                result.diagnostics.map { it.message },
            )
            assertEquals(3L, assertNotNull(result.compilationWork).compilerAttempts)
        }
    }

    @Test
    fun `a source discovered in a method body resolves before a stub can hide it`() {
        val source = Files.writeString(directory.resolve("Types.groovy"), "package real\nclass Dependency {}")
        val request = request("class Other { def build() { new real.Dependency() } }")
        val result = parser.parse(
            request.copy(workspaceClassLocator = { if (it == "real.Dependency") listOf(source) else emptyList() }),
        )
        result.compilationUnit.classLoader.use {
            assertEquals(listOf("absent.Library"), result.outcome.stubbedClasses)
            assertNotNull(result.compilationUnit.ast.getClass("real.Dependency"))
            assertEquals(Phases.CANONICALIZATION, result.outcome.achievedPhase)
        }
    }

    @Test
    fun `a replacement jar can supply a previously missing body type`() {
        val jar = directory.resolve("dependency.jar")
        val type = WorkspaceBodyMissesTest::class.java
        val name = type.name
        val request = request("class Other { def build() { new $name() } }").copy(classpath = listOf(jar))

        JarOutputStream(Files.newOutputStream(jar)).close()
        val missing = parser.parse(request)
        missing.compilationUnit.classLoader.use {
            assertEquals(listOf("absent.Library", name), missing.outcome.stubbedClasses)
        }

        val entry = name.replace('.', '/') + ".class"
        JarOutputStream(Files.newOutputStream(jar)).use { out ->
            out.putNextEntry(JarEntry(entry))
            assertNotNull(type.classLoader.getResourceAsStream(entry)).use { it.copyTo(out) }
        }
        val supplied = parser.parse(request)
        supplied.compilationUnit.classLoader.use {
            assertEquals(listOf("absent.Library"), supplied.outcome.stubbedClasses)
            assertEquals(Phases.CANONICALIZATION, supplied.outcome.achievedPhase)
            assertTrue(supplied.outcome.excludedSources.isEmpty())
        }
    }

    @Test
    fun `an open declaration wins over an unrelated disk version`() {
        val source = Files.writeString(directory.resolve("Types.groovy"), "class Unrelated {}")
        val request = request("class Other { def build() { new real.Dependency() } }")
        val result = parser.parse(
            request.copy(openSources = mapOf(source.toUri() to "package real\nclass Dependency {}")),
        )
        result.compilationUnit.classLoader.use {
            assertEquals(listOf("absent.Library"), result.outcome.stubbedClasses)
            assertNotNull(result.compilationUnit.ast.getClass("real.Dependency"))
        }
    }

    @Test
    fun `a requested miss stops discovery before the remaining bodies`() {
        var loaders = 0
        val lookups = mutableListOf<Int>()
        val tracking = GroovyParserFacade(ClassLoader.getPlatformClassLoader()) { parent ->
            loaders++
            SdkFallbackGroovyClassLoader(parent)
        }
        val request = request("class Other { def m() { new absent.Late() } }")
        val content = request.content + "\nclass More { def m() { new absent.Shared() } }"
        val result = tracking.parse(
            request.copy(
                content = content,
                workspaceClassLocator = { name ->
                    if (name == "absent.Late") lookups.add(loaders)
                    emptyList()
                },
            ),
        )
        result.compilationUnit.classLoader.use {
            assertEquals(2, lookups.first(), "Only the normal retry should consult the workspace for this name")
            assertTrue("absent.Late" in result.outcome.stubbedClasses)
        }
    }

    @Test
    fun `one located file supplies both classes even when an import fails`() {
        val source = Files.writeString(
            directory.resolve("Types.groovy"),
            "package real\nclass Dependency {}\nclass Helper {}",
        )
        for (fromImport in listOf(true, false)) {
            val body = if (fromImport) "new real.Helper()" else "new real.Dependency(); new real.Helper()"
            val request = request("class Other { def m() { $body } }")
            val imports = if (fromImport) "import real.Dependency\n" else ""
            val result = parser.parse(
                request.copy(
                    content = "import absent.Library\n${imports}class Requested { Other value }",
                    workspaceClassLocator = { name ->
                        if (name == "real.Dependency" || name == "real.Helper") listOf(source) else emptyList()
                    },
                ),
            )
            result.compilationUnit.classLoader.use {
                assertEquals(listOf("absent.Library"), result.outcome.stubbedClasses)
                val helper = assertNotNull(result.compilationUnit.ast.getClass("real.Helper"))
                assertTrue(helper.module.context.name.endsWith("Types.groovy"))
                assertTrue(result.outcome.excludedSources.isEmpty())
            }
        }
    }

    @Test
    fun `a cancellation during body lookup escapes the probe`() {
        val stop = CancellationException("body lookup cancelled")
        val request = request("class Other { def build() { new absent.Dependency() } }")
        val failure = assertFailsWith<CancellationException> {
            parser.parse(
                request.copy(workspaceClassLocator = {
                    if (it == "absent.Dependency") throw stop
                    emptyList()
                }),
            )
        }
        assertSame(stop, failure)
    }
}
