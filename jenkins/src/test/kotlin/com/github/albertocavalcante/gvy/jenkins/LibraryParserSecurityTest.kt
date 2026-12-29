// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

class LibraryParserSecurityTest {

    @Test
    fun `skips deeply nested Jenkinsfile without overflowing the stack`() {
        val deeplyNested = "(".repeat(150) + "1" + ")".repeat(150)

        val libraries = LibraryParser().parseLibraries(deeplyNested)

        assertTrue(libraries.isEmpty())
    }
}
