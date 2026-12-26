// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.config

private const val MIN_STARTUP_ENTRIES = 4_096L
private const val ENTRIES_PER_FILE = 8L

/** A startup pass must fit both the file count and the sum of compiler input sizes. */
internal data class StartupBudget(
    val maxFiles: Int,
    val maxEntries: Long = maxOf(MIN_STARTUP_ENTRIES, ENTRIES_PER_FILE * maxFiles),
)
