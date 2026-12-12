// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics

import com.github.albertocavalcante.gvy.semantics.db.Symbol
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ClassNamesTest {
    @Test
    fun `package separators change without changing nested names or array shape`() {
        checkNames("p.q.Outer\$Inner", "p/q/Outer\$Inner", "Outer\$Inner")
        checkNames("p.q.Outer\$Inner[][]", "p/q/Outer\$Inner[][]", "Outer\$Inner[][]")
        checkNames("[[Lp.q.Outer\$Inner;", "[[Lp/q/Outer\$Inner;", "[[LOuter\$Inner;")
        checkNames("Dollar\$Part", "Dollar\$Part", "Dollar\$Part")
        checkNames("int[]", "int[]", "int[]")
        checkNames("[[I", "[[I", "[[I")
    }

    @Test
    fun `package and nesting boundaries are explicit`() {
        val outer = SimpleClassName("Outer").inPackage("p.q.")
        assertEquals(outer, SimpleClassName("Outer").inPackage("p.q"))
        assertEquals(QualifiedClassName("Outer"), SimpleClassName("Outer").inPackage(null))
        assertEquals(QualifiedClassName("Outer"), SimpleClassName("Outer").inPackage(""))
        assertEquals(QualifiedClassName("p.q.Outer\$In\$ner"), outer.nested(SimpleClassName("In\$ner")))
    }

    @Test
    fun `reference displays preserve the generated suffix of a nested name`() {
        val type = SemanticType.Known("p.Outer\$Inner\$1")
        assertEquals("Outer.Inner\$1", SemanticTypeFormatter.formatForHover(type))
        assertEquals("Outer.Inner\$1", SemanticTypeFormatter.formatForCompletion(type))
        assertEquals("p.Outer\$Inner\$1", SemanticTypeFormatter.formatToFqn(type))
    }

    @Test
    fun `qualification reaches the component of an array`() {
        assertEquals(QualifiedClassName("[[Lp.C;"), SimpleClassName("[[LC;").inPackage("p"))
        assertEquals(QualifiedClassName("p.C[]"), SimpleClassName("C[]").inPackage("p"))
        assertEquals(QualifiedClassName("[I"), SimpleClassName("[I").inPackage("p"))
        assertEquals(QualifiedClassName("int[]"), SimpleClassName("int[]").inPackage("p"))
    }

    @Test
    fun `a leading dollar has no enclosing class`() {
        assertEquals("\$Proxy", SimpleClassName("\$Proxy").displayName())
        assertEquals("\$Proxy[]", SimpleClassName("\$Proxy[]").displayName())
    }

    @Test
    fun `display renders array dimensions while identity retains the descriptor`() {
        val nested = QualifiedClassName("[[Lp.Outer\$Inner;")
        assertEquals("Outer.Inner[][]", nested.simpleName.displayName())
        assertEquals("[[Lp/Outer\$Inner;", nested.toInternal().value)
        assertEquals("int[][]", SimpleClassName("[[I").displayName())
        assertEquals("[", SimpleClassName("[").displayName())
    }

    @Test
    fun `array brackets cannot serve as a nested class name`() {
        assertEquals("Foo$[]", SimpleClassName("Foo$[]").displayName())
        assertEquals("Outer.Inner$[]", SimpleClassName("[LOuter\$Inner$;").displayName())
        assertEquals("[L;", SimpleClassName("[L;").displayName())
    }

    private fun checkNames(dotted: String, slash: String, simple: String) {
        val qualified = QualifiedClassName(dotted)
        val internal = InternalClassName(slash)
        assertEquals(internal, qualified.toInternal())
        assertEquals(qualified, internal.toQualified())
        assertEquals(SimpleClassName(simple), qualified.simpleName)
        assertEquals("$slash#", Symbol.ofClass(qualified).id)
        assertEquals(dotted, Symbol.ofClass(qualified).ownerClassName)
    }
}
