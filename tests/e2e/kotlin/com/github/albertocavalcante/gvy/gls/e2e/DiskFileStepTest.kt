// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import com.jayway.jsonpath.Configuration
import io.mockk.confirmVerified
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path

class DiskFileStepTest {
    @TempDir
    lateinit var base: Path

    private lateinit var workspace: ScenarioWorkspace
    private lateinit var context: ScenarioContext

    /** A strict mock: any call on the session, and so any message to the server, fails the test. */
    private val session = mockk<LanguageServerSession>()

    @BeforeEach
    fun setUp() {
        val root = Files.createDirectory(base.resolve("ws"))
        workspace = ScenarioWorkspace(root)
        context = ScenarioContext(
            definition = ScenarioDefinition(Scenario(name = "disk-steps", steps = emptyList())),
            session = session,
            workspace = workspace,
            jsonPathConfig = Configuration.defaultConfiguration(),
        )
        context.registerBuiltInVariables()
    }

    @AfterEach
    fun noMessageWasSent() {
        confirmVerified(session)
    }

    private fun steps(yaml: String): List<ScenarioStep> = JacksonScenarioParser().parseScenarioDefinition(
        "name: disk\nsteps:\n" + yaml.trimIndent().prependIndent("  "),
    ).scenario.steps

    private fun run(yaml: String) {
        steps(yaml).forEach { step ->
            when (step) {
                is ScenarioStep.WriteFile -> WriteFileStepExecutor().execute(step, context, null)
                is ScenarioStep.DeleteFile -> DeleteFileStepExecutor().execute(step, context, null)
                else -> error("Not a disk step: $step")
            }
        }
    }

    @Test
    fun `writeFile creates a file and its parent directories`() {
        run("- writeFile: {path: src/p/Fresh.groovy, text: 'class Fresh {}'}")

        assertThat(Files.readString(workspace.rootDir.resolve("src/p/Fresh.groovy"))).isEqualTo("class Fresh {}")
    }

    @Test
    fun `writeFile overwrites an existing file`() {
        Files.writeString(workspace.rootDir.resolve("A.groovy"), "old")

        run("- writeFile: {path: A.groovy, text: new}")

        assertThat(Files.readString(workspace.rootDir.resolve("A.groovy"))).isEqualTo("new")
    }

    @Test
    fun `writeFile writes LF line endings and strips cursor markers`() {
        run(
            """
            - writeFile:
                path: A.groovy
                text: "class |^decl|A {\r\n}\r\n"
            """,
        )

        assertThat(Files.readString(workspace.rootDir.resolve("A.groovy"))).isEqualTo("class A {\n}\n")
        assertThat(context.cursors.getValue("decl"))
            .isEqualTo(CursorLocation(workspace.resolveUri("A.groovy"), "A.groovy", 0, 6))
    }

    @Test
    fun `writeFile re-registers the markers of the file it overwrites`() {
        run("- writeFile: {path: A.groovy, text: \"class |^decl|A {}\"}")
        run("- writeFile: {path: A.groovy, text: \"\\n\\nclass |^decl|A {}\"}")

        assertThat(context.cursors.getValue("decl").line).isEqualTo(2)
    }

    @Test
    fun `writeFile with a bad marker writes nothing`() {
        assertThatThrownBy { run("- writeFile: {path: A.groovy, text: \"|^x||^x|\"}") }
            .isInstanceOf(IllegalArgumentException::class.java)

        assertThat(workspace.rootDir.resolve("A.groovy")).doesNotExist()
    }

    @Test
    fun `writeFile interpolates placeholders in path and text`() {
        context.variables["name"] = kotlinx.serialization.json.JsonPrimitive("Fresh")

        run("- writeFile: {path: '{{name}}.groovy', text: 'class {{name}} {}'}")

        assertThat(Files.readString(workspace.rootDir.resolve("Fresh.groovy"))).isEqualTo("class Fresh {}")
    }

    @Test
    fun `deleteFile removes a file`() {
        Files.writeString(workspace.rootDir.resolve("A.groovy"), "x")

        run("- deleteFile: {path: A.groovy}")

        assertThat(workspace.rootDir.resolve("A.groovy")).doesNotExist()
    }

    @Test
    fun `deleteFile forgets the cursors of the deleted file`() {
        run("- writeFile: {path: A.groovy, text: \"class |^decl|A {}\"}")

        run("- deleteFile: {path: A.groovy}")

        assertThat(context.cursors).doesNotContainKey("decl")
    }

    @Test
    fun `deleteFile of a missing file or a directory is an error`() {
        Files.createDirectory(workspace.rootDir.resolve("dir"))

        assertThatThrownBy { run("- deleteFile: {path: Missing.groovy}") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("does not name an existing file")
        assertThatThrownBy { run("- deleteFile: {path: dir}") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(workspace.rootDir.resolve("dir")).isDirectory()
    }

    @Test
    fun `the outside root is a sibling that is created on first use`() {
        assertThat(workspace.outsideDir.parent).isEqualTo(workspace.rootDir.parent)
        assertThat(workspace.outsideDir).doesNotExist()

        run("- writeFile: {path: p/Foo.groovy, text: 'class Foo {}', root: outside}")

        assertThat(Files.readString(workspace.outsideDir.resolve("p/Foo.groovy"))).isEqualTo("class Foo {}")
        assertThat(workspace.rootDir.resolve("p")).doesNotExist()
        assertThat(workspace.outsideDir.startsWith(workspace.rootDir)).isFalse()
    }

    @Test
    fun `outside root is exposed to placeholders`() {
        assertThat(context.interpolateString("{{outside.path}}")).isEqualTo(workspace.outsideDir.toString())
        assertThat(context.interpolateString("{{outside.uri}}/p/Foo.groovy"))
            .isEqualTo(workspace.outsideDir.resolve("p/Foo.groovy").toUri().toString())
        assertThat(workspace.outsideUri).doesNotEndWith("/")
    }

    @Test
    fun `the outside uri names the file a step wrote`() {
        run("- writeFile: {path: p/Foo.groovy, text: 'class Foo {}', root: outside}")

        val uri = context.interpolateString("{{outside.uri}}/p/Foo.groovy")

        assertThat(Files.readString(Path.of(java.net.URI.create(uri)))).isEqualTo("class Foo {}")
    }

    @Test
    fun `outside files register cursors without a workspace path`() {
        run("- writeFile: {path: Foo.groovy, text: \"class |^out|Foo {}\", root: outside}")

        val cursor = context.cursors.getValue("out")
        assertThat(cursor.path).isNull()
        assertThat(cursor.uri).isEqualTo(workspace.outsideDir.resolve("Foo.groovy").toUri().toString())
    }

    @Test
    fun `deleteFile works in the outside root`() {
        run("- writeFile: {path: Foo.groovy, text: x, root: outside}")

        run("- deleteFile: {path: Foo.groovy, root: outside}")

        assertThat(workspace.outsideDir.resolve("Foo.groovy")).doesNotExist()
    }

    @ParameterizedTest
    @EnumSource(DiskRoot::class)
    fun `every unsafe path form is rejected in both roots`(root: DiskRoot) {
        val rejected = listOf(
            "",
            "   ",
            "/etc/x",
            "\\x",
            "C:\\x",
            "c:/x",
            "../x",
            "..\\x",
            "a/../../x",
            "a/..",
            "..",
            "dir/",
            ".",
            "./",
        )
        rejected.forEach { path ->
            val step = ScenarioStep.WriteFile(path = path, text = "x", root = root)
            assertThatThrownBy { WriteFileStepExecutor().execute(step, context, null) }
                .describedAs("write '%s' in %s", path, root)
                .isInstanceOf(IllegalArgumentException::class.java)
            val delete = ScenarioStep.DeleteFile(path = path, root = root)
            assertThatThrownBy { DeleteFileStepExecutor().execute(delete, context, null) }
                .describedAs("delete '%s' in %s", path, root)
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        val siblings = Files.newDirectoryStream(base).use { entries -> entries.map { it.fileName.toString() } }
        assertThat(siblings).describedAs("nothing is written next to the roots").isSubsetOf("ws", "ws-outside")
    }

    @Test
    fun `a directory path is rejected`() {
        Files.createDirectory(workspace.rootDir.resolve("dir"))

        assertThatThrownBy { run("- writeFile: {path: dir, text: x}") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("must name a file")
    }

    @Test
    fun `a write through a symlinked directory is rejected`() {
        val elsewhere = Files.createDirectory(base.resolve("elsewhere"))
        link(workspace.rootDir.resolve("link"), elsewhere)

        assertThatThrownBy { run("- writeFile: {path: link/x.groovy, text: x}") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("symbolic link")
        assertThat(elsewhere.resolve("x.groovy")).doesNotExist()
    }

    @Test
    fun `a write to a symlinked file is rejected and leaves its target alone`() {
        val target = Files.writeString(base.resolve("target.txt"), "keep")
        link(workspace.rootDir.resolve("A.groovy"), target)

        assertThatThrownBy { run("- writeFile: {path: A.groovy, text: x}") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("symbolic link")
        assertThat(Files.readString(target)).isEqualTo("keep")
    }

    @Test
    fun `a delete through a symlink is rejected and leaves its target alone`() {
        val target = Files.writeString(base.resolve("target.txt"), "keep")
        link(workspace.rootDir.resolve("A.groovy"), target)

        assertThatThrownBy { run("- deleteFile: {path: A.groovy}") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(target).exists()
    }

    @Test
    fun `a dangling symlink is rejected`() {
        link(workspace.rootDir.resolve("A.groovy"), base.resolve("missing.txt"))

        assertThatThrownBy { run("- writeFile: {path: A.groovy, text: x}") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(base.resolve("missing.txt")).doesNotExist()
    }

    @Test
    fun `a symlink in the outside root pointing into the workspace is rejected`() {
        run("- writeFile: {path: keep.txt, text: x, root: outside}")
        link(workspace.outsideDir.resolve("back"), workspace.rootDir)

        assertThatThrownBy { run("- writeFile: {path: back/A.groovy, text: x, root: outside}") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(workspace.rootDir.resolve("A.groovy")).doesNotExist()
    }

    @Test
    fun `workspace cleanup removes the outside root`() {
        run("- writeFile: {path: p/Foo.groovy, text: x, root: outside}")
        assertThat(workspace.outsideDir).isDirectory()

        workspace.cleanup()

        assertThat(workspace.outsideDir).doesNotExist()
        assertThat(workspace.rootDir).doesNotExist()
    }

    @Test
    fun `workspace cleanup leaves an unused outside path alone`() {
        // Not created by the harness, so not owned by it.
        Files.createDirectory(workspace.outsideDir)
        Files.writeString(workspace.outsideDir.resolve("theirs.txt"), "x")

        workspace.cleanup()

        assertThat(workspace.outsideDir.resolve("theirs.txt")).exists()
    }

    @Test
    fun `the harness never adopts an existing directory as the outside root`() {
        Files.createDirectory(workspace.outsideDir)

        assertThatThrownBy { run("- writeFile: {path: Foo.groovy, text: x, root: outside}") }
            .isInstanceOf(java.nio.file.FileAlreadyExistsException::class.java)
    }

    @Test
    fun `YAML defaults to the workspace root and accepts outside`() {
        val (write, delete) = steps(
            """
            - writeFile: {path: A.groovy, text: x}
            - deleteFile: {path: B.groovy, root: outside}
            """,
        )

        assertThat(write).isEqualTo(ScenarioStep.WriteFile("A.groovy", "x", DiskRoot.WORKSPACE))
        assertThat(delete).isEqualTo(ScenarioStep.DeleteFile("B.groovy", DiskRoot.OUTSIDE))
    }

    @Test
    fun `YAML rejects an unknown root and unknown fields`() {
        assertThatThrownBy { steps("- writeFile: {path: A.groovy, text: x, root: elsewhere}") }
            .isInstanceOf(ScenarioParseException::class.java)
        assertThatThrownBy { steps("- deleteFile: {path: A.groovy, text: x}") }
            .isInstanceOf(ScenarioParseException::class.java)
    }

    @Test
    fun `YAML writeFile without a path is rejected`() {
        assertThatThrownBy { steps("- writeFile: {text: x}") }.isInstanceOf(ScenarioParseException::class.java)
    }

    @Test
    fun `a path with a NUL character is rejected`() {
        assertThatThrownBy { run("- writeFile: {path: \"a\\0b.groovy\", text: x}") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `the DSL builds the same steps as YAML`() {
        val definition = scenario(source = "scenarios/_dsl.yaml") {
            writeFile("A.groovy", "x")
            deleteFile("B.groovy", DiskRoot.OUTSIDE)
        }

        assertThat(definition.scenario.steps).containsExactly(
            ScenarioStep.WriteFile("A.groovy", "x", DiskRoot.WORKSPACE),
            ScenarioStep.DeleteFile("B.groovy", DiskRoot.OUTSIDE),
        )
    }

    private fun link(link: Path, target: Path) {
        try {
            Files.createSymbolicLink(link, target)
        } catch (ex: UnsupportedOperationException) {
            assumeTrue(false, "symbolic links are unavailable: ${ex.message}")
        } catch (ex: java.io.IOException) {
            assumeTrue(false, "symbolic links are unavailable: ${ex.message}")
        }
    }
}
