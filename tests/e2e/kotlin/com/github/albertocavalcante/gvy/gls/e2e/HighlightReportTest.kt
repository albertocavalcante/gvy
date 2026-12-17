// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.e2e

import kotlinx.serialization.json.JsonPrimitive
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.extension.AnnotatedElementContext
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.io.TempDirFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class HighlightReportTest {
    @Test
    fun `flags first answer drift and six losses apart from the removed call`() {
        val complete = List(9) { index ->
            val start = Position(index, 0)
            val text = if (index == 8) "trim" else "private"
            DecodedSemanticToken(text, Range(start, Position(index, text.length)), "method", emptySet())
        }
        val partial = complete.take(2)
        val delta = highlightDelta(complete, partial, complete)
        assertEquals(JsonPrimitive(6), delta["otherLosses"])
        assertEquals(JsonPrimitive(true), delta["restored"])
        assertFalse(delta.toString().contains("private"))
        assertEquals(JsonPrimitive(true), highlightSample(emptyList(), complete)["drift"])
        assertEquals(JsonPrimitive(false), highlightSample(partial, partial)["drift"])
        assertEquals(JsonPrimitive(false), highlightDelta(complete, partial, partial)["restored"])
    }

    @Test
    @EnabledOnOs(OS.MAC, OS.LINUX)
    fun `raw captures require a private external folder and never overwrite`(
        @TempDir(factory = ExternalCaptureDirectory::class) temporary: Path,
    ) {
        val root = temporary.toRealPath()
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxr-xr-x"))
        assertFailsWith<IllegalArgumentException> { retainHighlight(root, "edits", "{}") }
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"))
        Files.createDirectory(root.resolve(".git"))
        assertFailsWith<IllegalArgumentException> { retainHighlight(root, "edits", "{}") }
        Files.delete(root.resolve(".git"))
        val nested = Files.createDirectory(root.resolve("child"))
        Files.setPosixFilePermissions(nested, PosixFilePermissions.fromString("rwx------"))
        val marker = Files.createSymbolicLink(root.resolve(".git"), root.resolve("absent"))
        assertFailsWith<IllegalArgumentException> { retainHighlight(nested, "edits", "{}") }
        Files.delete(marker)
        retainHighlight(nested, "edits", "{}")
        val alias = Files.createSymbolicLink(root.resolve("alias"), root)
        assertFailsWith<IllegalArgumentException> { retainHighlight(alias, "edits", "{}") }
        assertFailsWith<IllegalArgumentException> { retainHighlight(root, "../edits", "{}") }
        retainHighlight(root, "edits", "{}")
        val file = root.resolve("edits.json")
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        assertFailsWith<java.nio.file.FileAlreadyExistsException> { retainHighlight(root, "edits", "new") }
        assertEquals("{}", Files.readString(file))
    }

    // Bazel puts java.io.tmpdir under the execroot, whose .git symlink must block real captures.
    // Use the POSIX temporary directory for this synthetic success case. JUnit owns cleanup.
    class ExternalCaptureDirectory : TempDirFactory {
        override fun createTempDirectory(
            elementContext: AnnotatedElementContext,
            extensionContext: ExtensionContext,
        ): Path = Files.createTempDirectory(Path.of("/tmp"), "gvy-capture-test-")
    }
}
