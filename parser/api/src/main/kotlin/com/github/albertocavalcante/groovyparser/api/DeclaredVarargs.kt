// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api

/**
 * The node-metadata key, and value, the native parser puts on a parameter written `Type... name`. The compiler's AST
 * models it as an array, exactly like `Type[] name`, so nothing else on the parameter records the `...`.
 */
object DeclaredVarargs
