// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics

import com.github.albertocavalcante.gvy.semantics.calculator.catchingTypeError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CancellationException

class SemanticsHotPathAndCancellationTest {

    @Test
    fun `TypeLub resolves GString and String across three or more elements`() {
        val lub = TypeLub.lub(listOf(TypeConstants.STRING, TypeConstants.GSTRING, TypeConstants.STRING))

        assertEquals(TypeConstants.STRING, lub)
    }

    @Test
    fun `catchingTypeError rethrows CancellationException and Error`() {
        assertThrows<CancellationException> {
            catchingTypeError { throw CancellationException("cancelled") }
        }
        assertThrows<AssertionError> {
            catchingTypeError { throw AssertionError("fatal") }
        }
    }
}
