// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package health

/** A separator token is `,`. */
fun documentedComma(value: String): String = value

fun commaText(value: String): String = "1,2$value"

fun commaSeparatedValues(): List<Int> = listOf(1, 2)
