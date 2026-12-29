// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.common.io

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class AtomicFileOpsTest {

    @Test
    fun `moveAtomicallyWithFallback moves source to a new target path`(@TempDir tempDir: Path) {
        val source = Files.writeString(tempDir.resolve("source.tmp"), "fresh")
        val target = tempDir.resolve("target.txt")

        AtomicFileOps.moveAtomicallyWithFallback(source, target)

        assertFalse(Files.exists(source))
        assertEquals("fresh", Files.readString(target))
    }

    @Test
    fun `moveAtomicallyWithFallback replaces an existing target`(@TempDir tempDir: Path) {
        val source = Files.writeString(tempDir.resolve("source.tmp"), "updated")
        val target = Files.writeString(tempDir.resolve("target.txt"), "old")

        AtomicFileOps.moveAtomicallyWithFallback(source, target)

        assertFalse(Files.exists(source))
        assertEquals("updated", Files.readString(target))
    }
}
