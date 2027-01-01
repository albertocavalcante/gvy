// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.model

import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrossFileSourceReaderTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `fails closed without roots, rejects symlinks, and enforces workspace confinement`(): Unit = runTest {
        val allowedRoot = tempDir.resolve("workspace")
        val outsideRoot = tempDir.resolve("outside")
        Files.createDirectories(allowedRoot)
        Files.createDirectories(outsideRoot)

        val secretFile = outsideRoot.resolve("Secret.groovy")
        Files.writeString(secretFile, "/** Outside secret. */\nclass Secret {}", Charsets.UTF_8)
        val insideFile = allowedRoot.resolve("Inside.groovy")
        Files.writeString(insideFile, "/** Inside doc. */\nclass Inside {}", Charsets.UTF_8)

        val documents = DocumentProvider()
        assertNull(
            CrossFileSourceReader.read(insideFile.toUri().toString(), documents, emptyList()),
            "Disk fallback must fail closed when allowedRoots is empty",
        )
        documents.put(insideFile.toUri(), "/// Open buffer doc.\nclass Inside {}")
        assertNotNull(CrossFileSourceReader.read(insideFile.toUri().toString(), documents, emptyList()))
        documents.remove(insideFile.toUri())

        assertNull(CrossFileSourceReader.read(secretFile.toUri().toString(), documents, listOf(allowedRoot)))

        val symlinkFile = allowedRoot.resolve("Linked.groovy")
        val symlinkCreated = try {
            Files.createSymbolicLink(symlinkFile, secretFile)
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: IOException) {
            false
        }
        Assumptions.assumeTrue(symlinkCreated, "Platform does not permit creating symlinks")
        assertNull(CrossFileSourceReader.read(symlinkFile.toUri().toString(), documents, listOf(allowedRoot)))
    }

    @Test
    fun `matches shifted methods by enclosing class and JVM array descriptors and declines ambiguity`() {
        val multiClassBuffer = """
            class Alpha {
                /** Alpha greet doc. */
                String greet(int[] values) { "" }
            }
            class Beta {
                /** Beta greet doc. */
                String greet(int[] values) { "" }
            }
        """.trimIndent()
        val betaOnly = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = multiClassBuffer,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "greet",
                isType = false,
                isMethod = true,
                parameterCount = 1,
                parameterTypes = listOf("[I"),
                enclosingClassName = "Beta",
            ),
        )
        assertEquals("Beta greet doc", betaOnly.summary)

        val ambiguousWithoutOwner = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = multiClassBuffer,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "greet",
                isType = false,
                isMethod = true,
                parameterCount = 1,
                parameterTypes = listOf("[I"),
            ),
        )
        assertTrue(ambiguousWithoutOwner.isEmpty(), "Ambiguous shifted matches must be declined")
    }

    @Test
    fun `resolves nested classes and imported simple types without def wildcarding`() {
        val nestedAndImported = """
            import java.util.List

            class Outer {
                /** Nested inner class doc. */
                static class Inner {
                    /** Dynamic overload. */
                    void accept(def value) {}

                    /** List overload. */
                    void accept(List items) {}
                }
            }
        """.trimIndent()
        val nestedClassDoc = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = nestedAndImported,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "Inner",
                isType = true,
                isMethod = false,
                enclosingClassName = "Outer",
            ),
        )
        assertEquals("Nested inner class doc", nestedClassDoc.summary)

        val listOverloadDoc = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = nestedAndImported,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "accept",
                isType = false,
                isMethod = true,
                parameterCount = 1,
                parameterTypes = listOf("java.util.List"),
                enclosingClassName = "Outer\$Inner",
            ),
        )
        assertEquals("List overload", listOverloadDoc.summary)

        val stringMissing = CrossFileSourceReader.extractAtLineOrShifted(
            sourceText = nestedAndImported,
            lineNumber = 1,
            columnNumber = 1,
            descriptor = DeclarationLookupDescriptor(
                simpleName = "accept",
                isType = false,
                isMethod = true,
                parameterCount = 1,
                parameterTypes = listOf("java.lang.String"),
                enclosingClassName = "Outer\$Inner",
            ),
        )
        assertTrue(stringMissing.isEmpty(), "Untyped def must not match typed String overload")
    }
}
