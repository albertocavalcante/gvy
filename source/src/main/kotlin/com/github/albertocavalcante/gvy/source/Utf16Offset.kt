// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.source

/** Absolute index into a JVM string, in UTF-16 units from the start of the document. */
@JvmInline
public value class Utf16Offset(public val value: Int) {
    init {
        require(value >= 0) { "Negative document offset: $value" }
    }
}
