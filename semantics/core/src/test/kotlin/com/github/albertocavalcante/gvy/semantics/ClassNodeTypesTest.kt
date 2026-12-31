// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics

import org.codehaus.groovy.ast.ClassHelper
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ClassNodeTypesTest {
    @Test
    fun `toSemanticType converts ClassNode variants`() {
        assertEquals(SemanticType.Known("java.lang.String"), ClassHelper.STRING_TYPE.toSemanticType())
        assertEquals(TypeConstants.INT, ClassHelper.int_TYPE.toSemanticType())
        assertEquals(TypeConstants.VOID, ClassHelper.VOID_TYPE.toSemanticType())
        assertEquals(SemanticType.Dynamic(), ClassHelper.dynamicType().toSemanticType())
        assertEquals(SemanticType.Dynamic(), ClassHelper.OBJECT_TYPE.toSemanticType())
        assertEquals(
            SemanticType.Array(SemanticType.Known("java.lang.String")),
            ClassHelper.STRING_TYPE.makeArray().toSemanticType(),
        )
    }
}
