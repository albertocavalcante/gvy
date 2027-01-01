// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.internal

import com.github.albertocavalcante.nativeapi.DEFAULT_MAX_NESTING
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CancellationException
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClassDeclarationsTest {
    @Test
    fun `declarations retain recovery evidence across comments and unicode names`() {
        for (source in listOf("class /* comment */ Real {}", "class\nΔοκιμή {}", "class lowerCase {}")) {
            assertTrue(hasClassDeclaration(source) {}, source)
        }
    }

    @Test
    fun `a class literal cannot consume a subsequent statement as its declaration name`() {
        assertFalse(hasClassDeclaration("Map.Entry.class\nprintln 1") {})
    }

    @Test
    fun `unfinished strings do not manufacture recovery evidence`() {
        assertFalse(hasClassDeclaration("println 'class Pretend") {})
    }

    @Test
    fun `cancellation during declaration scanning propagates`() {
        var checks = 0
        assertThrows<CancellationException> {
            hasClassDeclaration("println 1\nclass Real {}") {
                checks++
                if (checks == 3) throw CancellationException("cancelled")
            }
        }
    }

    @Test
    fun `sourceDeclaresClass distinguishes misnamed classes from scripts and hybrid scripts`() {
        assertFalse(sourceDeclaresClass("class Other {}", "Holder.groovy", "Holder", DEFAULT_MAX_NESTING) {})
        assertTrue(sourceDeclaresClass("class Other {}", "Holder.groovy", "Other", DEFAULT_MAX_NESTING) {})
        assertTrue(sourceDeclaresClass("println 1", "Holder.groovy", "Holder", DEFAULT_MAX_NESTING) {})
        assertFalse(sourceDeclaresClass("println 1", "Other.groovy", "Holder", DEFAULT_MAX_NESTING) {})
        assertTrue(sourceDeclaresClass("println 1\nclass Other {}", "Holder.groovy", "Holder", DEFAULT_MAX_NESTING) {})
        assertTrue(
            sourceDeclaresClass("package a\n@interface MyAnno {}", "MyAnno.groovy", "a.MyAnno", DEFAULT_MAX_NESTING) {},
        )
        assertFalse(
            sourceDeclaresClass("package b\nclass Holder {}", "Holder.groovy", "a.Holder", DEFAULT_MAX_NESTING) {},
        )
        assertFalse(
            sourceDeclaresClass(
                "class Outer { static class Holder {} }",
                "Holder.groovy",
                "Holder",
                DEFAULT_MAX_NESTING,
            ) {},
        )
    }
}
