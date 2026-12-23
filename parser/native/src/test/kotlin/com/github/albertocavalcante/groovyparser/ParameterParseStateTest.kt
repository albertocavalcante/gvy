// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.api.DeclaredVarargs
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Every source of a compile, whatever way it joined the unit, sheds its parameters' parse state (#3133). */
class ParameterParseStateTest {
    @TempDir
    lateinit var root: Path

    @ParameterizedTest
    @ValueSource(ints = [Phases.CONVERSION, Phases.SEMANTIC_ANALYSIS, Phases.CANONICALIZATION])
    fun `the requested, open, workspace and located sources keep only the varargs mark`(phase: Int) {
        val workspace = Files.writeString(root.resolve("OnDisk.groovy"), unit("OnDisk"))
        val located = Files.writeString(root.resolve("Elsewhere.groovy"), unit("Located"))

        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = root.resolve("Main.groovy").toUri(),
                content = unit("Main", superClass = "Located"),
                compilePhase = phase,
                workspaceSources = listOf(workspace),
                openSources = mapOf(root.resolve("Open.groovy").toUri() to unit("Open")),
                workspaceClassLocator = { name -> if (name == "Located") listOf(located) else emptyList() },
            ),
        )

        assertTrue(result.diagnostics.isEmpty(), "${result.diagnostics}")
        val classes = result.compilationUnit.ast.classes.associateBy { it.name }
        val expected = setOf("Main", "OnDisk", "Open") + if (phase > Phases.CONVERSION) setOf("Located") else emptySet()
        assertEquals(expected, classes.keys)
        classes.values.forEach { node ->
            val parameters = node.getDeclaredMethods("join").single().parameters.toList()
            assertEquals(listOf("array", "rest"), parameters.map(Parameter::getName), node.name)
            assertEquals(
                listOf(false, true),
                parameters.map {
                    it.getNodeMetaData<Any>(DeclaredVarargs) != null
                },
                node.name,
            )
            parameters.forEach { parameter ->
                assertNull(parameter.getNodeMetaData<Any>("_PARAMETER_CONTEXT"), node.name)
                assertNull(parameter.getNodeMetaData<Any>("_PARAMETER_MODIFIER_MANAGER"), node.name)
            }
        }
    }

    private fun unit(name: String, superClass: String = "Object") =
        "class $name extends $superClass { def join(String[] array, String... rest) { rest } }"
}
