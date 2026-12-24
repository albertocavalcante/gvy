// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package health

fun regexGuard(text: String) {
    val match = Regex("x").find(text) ?: return
    throw AssertionError("Matched ${match.value}")
}
