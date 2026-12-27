// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.charset.MalformedInputException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class InteractiveSourceReadTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a supplementary character across a buffer boundary counts as two UTF-16 units`() {
        val text = "a".repeat(4095) + "😀"
        val file = Files.writeString(root.resolve("Sample.groovy"), text)

        assertEquals(text, readWithin(file, text.length.toLong()))
        assertNull(readWithin(file, text.length - 1L))
        assertNull(readWithin(file, 0))
    }

    @Test
    fun `empty missing and malformed input remain distinct`() {
        val file = root.resolve("Sample.groovy")
        assertNull(readWithin(file, 0))
        Files.createFile(file)
        assertEquals("", readWithin(file, 0))

        Files.write(file, byteArrayOf(0xc3.toByte()))
        assertFailsWith<MalformedInputException> { readWithin(file, 1) }
    }

    @Test
    fun `cancellation during a multi-buffer read propagates`() {
        val file = Files.writeString(root.resolve("Sample.groovy"), "x".repeat(10_000))
        var checks = 0
        assertFailsWith<CancellationException> {
            readWithin(file, 10_000) {
                if (++checks == 3) throw CancellationException()
            }
        }
    }

    @Test
    fun `growth after the initial stat invalidates the read`() {
        val file = Files.writeString(root.resolve("Sample.groovy"), "short")
        var checks = 0
        assertFailsWith<IOException> {
            readWithin(file, 100) {
                if (++checks == 2) Files.writeString(file, "a longer source")
            }
        }
    }
}
