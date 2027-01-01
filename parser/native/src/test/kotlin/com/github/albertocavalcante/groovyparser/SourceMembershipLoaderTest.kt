// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.messages.SimpleMessage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceMembershipLoaderTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `on demand lookup uses unsaved dependency through symlink alias`() {
        val sourceRoot = Files.createDirectories(root.resolve("src"))
        val dependencyRoot = Files.createDirectories(root.resolve("dependency"))
        val disk = Files.writeString(dependencyRoot.resolve("Different.groovy"), "class Dependency { void bad( }")
        val alias = Files.createSymbolicLink(root.resolve("OpenDependency.groovy"), disk)
        val uri = sourceRoot.resolve("Uses.groovy").toUri()
        val result = GroovyParserFacade().parseWithSourceFilter(
            ParseRequest(
                uri = uri,
                content = "class Uses { Dependency value }",
                sourceRoots = listOf(sourceRoot),
                compilePhase = Phases.CANONICALIZATION,
                workspaceClassLocator = { name -> if (name == "Dependency") listOf(disk) else emptyList() },
            ),
            sourceFilter = { true },
            locatorBuffers = mapOf(alias.toUri() to "class Dependency { String unsaved() { 'ok' } }"),
        )
        assertNull(result.outcome.fallback, "lookup must compile the unsaved buffer rather than broken disk")
        assertTrue(result.diagnostics.isEmpty(), "unsaved dependency should resolve: ${result.diagnostics}")
        val dependency = result.compilationUnit.ast.classes.single { it.name == "Dependency" }
        assertTrue(dependency.methods.any { it.name == "unsaved" })
    }

    @Test
    fun `broken on demand alias buffer is excluded from recovery`() {
        val sourceRoot = Files.createDirectories(root.resolve("src"))
        val dependencyRoot = Files.createDirectories(root.resolve("dependency"))
        val disk = Files.writeString(
            dependencyRoot.resolve("Different.groovy"),
            "class Dependency { def diskOnly() {} }",
        )
        val alias = Files.createSymbolicLink(root.resolve("OpenDependency.groovy"), disk)
        val uri = sourceRoot.resolve("Uses.groovy").toUri()
        val result = GroovyParserFacade().parseWithSourceFilter(
            ParseRequest(
                uri = uri,
                content = "class Uses { Dependency value }",
                sourceRoots = listOf(sourceRoot),
                compilePhase = Phases.CANONICALIZATION,
                workspaceClassLocator = { name -> if (name == "Dependency") listOf(disk) else emptyList() },
            ),
            sourceFilter = { true },
            locatorBuffers = mapOf(alias.toUri() to "class Dependency { void bad( }"),
        )
        assertTrue(result.outcome.excludedSources.any { it.source == alias.toUri().toString() })
        assertTrue(result.compilationUnit.ast.classes.none { it.methods.any { method -> method.name == "diskOnly" } })
    }

    @Test
    fun `source loader excludes real path when source root uses symlink`() {
        val actualRoot = Files.createDirectories(root.resolve("actual"))
        val disk = Files.writeString(actualRoot.resolve("Broken.groovy"), "class Broken { void bad( }")
        val aliasRoot = Files.createSymbolicLink(root.resolve("alias"), actualRoot)
        val uri = root.resolve("Uses.groovy").toUri()
        val result = GroovyParserFacade().parseWithSourceFilter(
            ParseRequest(
                uri = uri,
                content = "class Uses { Broken value }",
                sourceRoots = listOf(aliasRoot),
                excludedSources = setOf(disk),
                compilePhase = Phases.CANONICALIZATION,
            ),
            sourceFilter = { true },
        )
        assertNull(result.outcome.fallback, "excluded disk source must not return through a symlink root")
        assertTrue(result.diagnostics.isNotEmpty())
    }

    @Test
    fun `unattributed error cannot reload a dropped eager buffer from disk`() {
        val sourceRoot = Files.createDirectories(root.resolve("src"))
        val disk = Files.writeString(root.resolve("Different.groovy"), "class Dependency { def diskOnly() {} }")
        val locatorDisk = Files.writeString(root.resolve("Another.groovy"), "class Other { def locatorDiskOnly() {} }")
        val locatorAlias = Files.createSymbolicLink(root.resolve("OpenOther.groovy"), locatorDisk)
        val uri = sourceRoot.resolve("Uses.groovy").toUri()
        var attempts = 0
        val parser = GroovyParserFacade(
            GroovyParserFacade::class.java.classLoader,
            ::SdkFallbackGroovyClassLoader,
        ) { unit ->
            if (attempts++ == 0) unit.errorCollector.addErrorAndContinue(SimpleMessage("ownerless test error", null))
        }
        val result = parser.parseWithSourceFilter(
            ParseRequest(
                uri = uri,
                content = "class Uses { Dependency value; Other other }",
                sourceRoots = listOf(sourceRoot),
                openSources = mapOf(disk.toUri() to "class Dependency { def unsaved() {} }"),
                workspaceSources = listOf(disk),
                compilePhase = Phases.CANONICALIZATION,
                workspaceClassLocator = { name ->
                    when (name) {
                        "Dependency" -> listOf(disk)
                        "Other" -> listOf(locatorDisk)
                        else -> emptyList()
                    }
                },
            ),
            sourceFilter = { true },
            locatorBuffers = mapOf(locatorAlias.toUri() to "class Other { def unsavedOther() {} }"),
        )
        assertTrue(attempts >= 2, "the ownerless error must trigger a real retry")
        val dropped = result.outcome.excludedSources.single { it.source == disk.toUri().toString() }
        assertTrue(dropped.reason.contains("no source"), dropped.reason)
        assertTrue(result.outcome.excludedSources.any { it.source == locatorAlias.toUri().toString() })
        assertTrue(
            result.compilationUnit.ast.classes.none { cls ->
                cls.methods.any { method -> method.name == "diskOnly" || method.name == "locatorDiskOnly" }
            },
        )
    }

    @Test
    fun `source loader refuses excluded broken source`() {
        val broken = root.resolve("Broken.groovy").also { it.toFile().writeText("class Broken { void m( }") }
        val uri = root.resolve("Uses.groovy").toUri()
        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = uri,
                content = "class Uses { Broken value }",
                sourceRoots = listOf(root),
                locatorCandidates = setOf(uri.toString(), uri.path),
                compilePhase = Phases.CANONICALIZATION,
            ),
            emptySet(),
        )
        assertNull(result.outcome.fallback, "excluded source must not be loaded: $broken")
        assertTrue(result.diagnostics.isNotEmpty(), "the missing type remains visible")
    }

    @Test
    fun `source loader resolves included Groovy sibling`() {
        val sibling = root.resolve("Sibling.groovy").also { it.toFile().writeText("class Sibling {}") }
        val uri = root.resolve("Uses.groovy").toUri()
        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = uri,
                content = "class Uses { Sibling value }",
                sourceRoots = listOf(root),
                locatorCandidates = setOf(uri.toString(), uri.path),
                compilePhase = Phases.CANONICALIZATION,
            ),
            setOf(sibling),
        )
        assertTrue(result.diagnostics.isEmpty(), "included Groovy source must resolve: ${result.diagnostics}")
        assertNull(result.outcome.fallback)
    }

    @Test
    fun `membership does not hide Groovy sources in dependency jars`() {
        val sourceRoot = root.resolve("src").also { it.toFile().mkdirs() }
        val jar = root.resolve("dependency.jar")
        ZipOutputStream(jar.toFile().outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("Dependency.groovy"))
            zip.write("class Dependency {}".toByteArray())
            zip.closeEntry()
        }
        val uri = sourceRoot.resolve("Uses.groovy").toUri()
        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = uri,
                content = "class Uses { Dependency value }",
                classpath = listOf(jar),
                sourceRoots = listOf(sourceRoot),
                locatorCandidates = setOf(uri.toString(), uri.path),
                compilePhase = Phases.CANONICALIZATION,
            ),
            emptySet(),
        )
        assertTrue(result.diagnostics.isEmpty(), "dependency source must resolve: ${result.diagnostics}")
        assertNull(result.outcome.fallback)
    }

    @Test
    fun `source loader preserves legacy behavior for included Java sibling`() {
        val java = root.resolve("Sibling.java").also { it.toFile().writeText("public class Sibling {}") }
        val uri = root.resolve("Uses.groovy").toUri()
        val request = ParseRequest(
            uri = uri,
            content = "class Uses { Sibling value }",
            sourceRoots = listOf(root),
            locatorCandidates = setOf(uri.toString(), uri.path),
            compilePhase = Phases.CANONICALIZATION,
        )
        val parser = GroovyParserFacade()
        val legacy = parser.parse(request)
        val scoped = parser.parse(request, setOf(java))
        assertEquals(legacy.diagnostics.map { it.message }, scoped.diagnostics.map { it.message })
        assertEquals(legacy.outcome.fallback, scoped.outcome.fallback)
    }

    @Test
    fun `file named after missing class does not hide the class it declares in either mode or order`() {
        val holder = Files.writeString(root.resolve("Holder.groovy"), "class Other {}\n")
        val uses = root.resolve("Uses.groovy")
        val variants = listOf(
            "class Uses {\n    def run() {\n        new Other()\n        new Holder()\n    }\n}\n" to 3,
            "class Uses {\n    def run() {\n        new Holder()\n        new Other()\n    }\n}\n" to 2,
        )

        for ((content, holderLine) in variants) {
            Files.writeString(uses, content)
            for (mode in listOf(ParseMode.MINIMAL, ParseMode.WORKSPACE)) {
                val result = GroovyParserFacade().parse(
                    ParseRequest(
                        uri = uses.toUri(),
                        content = content,
                        sourceRoots = listOf(root),
                        workspaceSources = if (mode == ParseMode.WORKSPACE) listOf(holder) else emptyList(),
                        parseMode = mode,
                        compilePhase = Phases.CANONICALIZATION,
                        workspaceClassLocator = if (mode == ParseMode.MINIMAL) {
                            { name -> if (name == "Other") listOf(holder) else emptyList() }
                        } else {
                            null
                        },
                    ),
                )

                assertEquals(emptyList(), result.outcome.excludedSources, "mode=$mode line=$holderLine")
                assertEquals(1, result.diagnostics.size, "mode=$mode diagnostics=${result.diagnostics}")
                val diagnostic = result.diagnostics.single()
                assertTrue(diagnostic.message.contains("unable to resolve class Holder"), diagnostic.message)
                assertEquals(holderLine, diagnostic.range.start.line, "mode=$mode")
                assertTrue(
                    result.compilationUnit.ast.classes.any { it.name == "Other" },
                    "mode=$mode Other must resolve",
                )
            }
        }
    }

    @Test
    fun `misnamed file does not block locator from finding requested class in another file`() {
        val fooFile = Files.writeString(root.resolve("Foo.groovy"), "class Bar {}\n")
        val otherFile = Files.writeString(root.resolve("Other.groovy"), "class Foo {}\n")
        val uses = root.resolve("Uses.groovy")
        val content = "class Uses {\n    def run() {\n        new Foo()\n        new Bar()\n    }\n}\n"
        Files.writeString(uses, content)
        val byName = mapOf("Foo" to listOf(otherFile), "Bar" to listOf(fooFile))

        for (mode in listOf(ParseMode.MINIMAL, ParseMode.WORKSPACE)) {
            val result = GroovyParserFacade().parse(
                ParseRequest(
                    uri = uses.toUri(),
                    content = content,
                    sourceRoots = listOf(root),
                    workspaceSources = if (mode == ParseMode.WORKSPACE) listOf(fooFile, otherFile) else emptyList(),
                    parseMode = mode,
                    compilePhase = Phases.CANONICALIZATION,
                    workspaceClassLocator = if (mode == ParseMode.MINIMAL) {
                        { name -> byName[name].orEmpty() }
                    } else {
                        null
                    },
                ),
            )

            assertEquals(emptyList(), result.diagnostics.map { it.message }, "mode=$mode")
            assertEquals(emptyList(), result.outcome.excludedSources, "mode=$mode")
        }
    }

    @Test
    fun `script file that also declares another class still provides its script class`() {
        Files.writeString(root.resolve("Holder.groovy"), "println 1\nclass Other {}\n")
        val uses = root.resolve("Uses.groovy")
        val content = "class Uses {\n    def run() { new Holder() }\n}\n"
        Files.writeString(uses, content)

        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = uses.toUri(),
                content = content,
                sourceRoots = listOf(root),
                parseMode = ParseMode.MINIMAL,
                compilePhase = Phases.CANONICALIZATION,
            ),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
    }
}
