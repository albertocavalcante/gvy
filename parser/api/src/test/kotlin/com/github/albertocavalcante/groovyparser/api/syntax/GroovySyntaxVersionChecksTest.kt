// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api.syntax

import org.junit.jupiter.api.Test
import java.net.URLClassLoader
import kotlin.test.assertNull

class GroovySyntaxVersionChecksTest {
    @Test
    fun `no checker is found in a class loader that has none`() {
        URLClassLoader(emptyArray(), GroovySyntaxVersionChecks::class.java.classLoader.parent).use {
            assertNull(GroovySyntaxVersionChecks.find(it))
        }
    }
}
