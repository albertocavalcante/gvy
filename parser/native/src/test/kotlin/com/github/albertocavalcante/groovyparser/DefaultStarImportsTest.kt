// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Default star imports make names visible; they supply no classes. A class resolves through one only when it is on
 * the classpath, and an explicit import in the source wins over it.
 */
class DefaultStarImportsTest {
    @TempDir
    lateinit var root: Path

    private val jenkinsImports = listOf("com.cloudbees.groovy.cps", "hudson.model", "jenkins.model")

    private fun stub(path: String, text: String) {
        val file = root.resolve(path)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }

    private fun parse(code: String, imports: List<String>, withRoot: Boolean = true) = GroovyParserFacade().parse(
        ParseRequest(
            uri = URI.create("file:///Jenkinsfile"),
            content = code,
            sourceRoots = if (withRoot) listOf(root) else emptyList(),
            compilePhase = Phases.SEMANTIC_ANALYSIS,
            defaultStarImports = imports,
        ),
    )

    private fun errors(code: String, imports: List<String>, withRoot: Boolean = true) =
        parse(code, imports, withRoot).diagnostics.map { it.message }

    private fun annotationNames(code: String, imports: List<String>) = parse(code, imports).ast!!.classes
        .flatMap { it.methods }
        .filter { it.name == "build" }
        .flatMap { m -> m.annotations.map { it.classNode.name } }

    @Test
    fun `classes available - NonCPS and Result resolve with no explicit import`() {
        stub("com/cloudbees/groovy/cps/NonCPS.groovy", "package com.cloudbees.groovy.cps\n@interface NonCPS {}")
        stub("hudson/model/Result.groovy", "package hudson.model\nclass Result { static final Result SUCCESS }")
        val code = "@NonCPS\ndef build() { Result r = Result.SUCCESS }"

        assertEquals(emptyList(), errors(code, jenkinsImports))
        assertEquals(listOf("com.cloudbees.groovy.cps.NonCPS"), annotationNames(code, jenkinsImports))
    }

    @Test
    fun `without the imports the same file does not resolve those names`() {
        stub("com/cloudbees/groovy/cps/NonCPS.groovy", "package com.cloudbees.groovy.cps\n@interface NonCPS {}")

        assertTrue(errors("@NonCPS\ndef build() {}", emptyList()).any { it.contains("NonCPS") })
    }

    @Test
    fun `classes absent - the star imports add no error and change no result`() {
        val code = "@NonCPS\ndef build() { Result r = null }"

        val without = errors(code, emptyList(), withRoot = false)
        val with = errors(code, jenkinsImports, withRoot = false)

        assertEquals(without, with)
    }

    @Test
    fun `an explicit import of an unrelated NonCPS wins over the star import`() {
        stub("com/cloudbees/groovy/cps/NonCPS.groovy", "package com.cloudbees.groovy.cps\n@interface NonCPS {}")
        stub("other/NonCPS.groovy", "package other\n@interface NonCPS {}")
        val code = "import other.NonCPS\n@NonCPS\ndef build() {}"

        assertEquals(listOf("other.NonCPS"), annotationNames(code, jenkinsImports))
    }

    /** Compiles [sources] (relative path to text) into a class directory, like a plugin jar's classes. */
    private fun classDirectory(sources: Map<String, String>): Path {
        val src = Files.createDirectories(root.resolve("compile-src"))
        val out = Files.createDirectories(root.resolve("classes"))
        val config = CompilerConfiguration().apply { targetDirectory = out.toFile() }
        val unit = CompilationUnit(config)
        sources.forEach { (path, text) ->
            val file = src.resolve(path)
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
            unit.addSource(file.toFile())
        }
        unit.compile()
        return out
    }

    @Test
    fun `classes available as compiled classes on the classpath resolve with no explicit import`() {
        val classes = classDirectory(
            mapOf(
                "com/cloudbees/groovy/cps/NonCPS.groovy" to "package com.cloudbees.groovy.cps\n@interface NonCPS {}",
                "hudson/model/Result.groovy" to "package hudson.model\nclass Result { static final Result SUCCESS }",
            ),
        )
        val result = GroovyParserFacade().parse(
            ParseRequest(
                uri = URI.create("file:///Jenkinsfile"),
                content = "@NonCPS\ndef build() { Result r = Result.SUCCESS }",
                classpath = listOf(classes),
                compilePhase = Phases.SEMANTIC_ANALYSIS,
                defaultStarImports = jenkinsImports,
            ),
        )

        assertEquals(emptyList(), result.diagnostics.map { it.message })
        assertEquals(emptyList(), result.outcome.stubbedClasses)
        val annotations = result.ast!!.classes.flatMap { it.methods }.filter { it.name == "build" }
            .flatMap { m -> m.annotations.map { it.classNode.name } }
        assertEquals(listOf("com.cloudbees.groovy.cps.NonCPS"), annotations)
    }

    @Test
    fun `classes absent - stubs stand in under the bare name and the CPS name is never produced`() {
        val code = "@NonCPS\ndef build() { Result r = null }"

        val result = parse(code, jenkinsImports, withRoot = false)

        assertTrue(result.diagnostics.isNotEmpty(), "unresolved classes are still reported")
        assertEquals(setOf("NonCPS", "Result"), result.outcome.stubbedClasses.toSet())
        val annotations = result.ast!!.classes.flatMap { it.methods }.filter { it.name == "build" }
            .flatMap { m -> m.annotations.map { it.classNode.name } }
        assertEquals(listOf("NonCPS"), annotations)
        assertTrue(
            result.outcome.stubbedClasses.none { it.contains('.') },
            "no package-qualified stub: ${result.outcome.stubbedClasses}",
        )
    }

    /** The annotations on the script's top-level declarations, such as `@Library('lib') _`. */
    private fun declarationAnnotations(result: com.github.albertocavalcante.nativeapi.ParseResult) =
        result.ast!!.statementBlock.statements
            .filterIsInstance<ExpressionStatement>()
            .mapNotNull { it.expression as? DeclarationExpression }
            .flatMap { declaration -> declaration.annotations.map { it.classNode.name } }

    private fun parseWithClassImports(code: String, classes: Path, imports: List<String>) = GroovyParserFacade().parse(
        ParseRequest(
            uri = URI.create("file:///Jenkinsfile"),
            content = code,
            classpath = listOf(classes),
            compilePhase = Phases.SEMANTIC_ANALYSIS,
            defaultImports = imports,
        ),
    )

    private val libraryClasses by lazy {
        classDirectory(
            mapOf(
                "org/jenkinsci/plugins/workflow/libs/Library.groovy" to
                    "package org.jenkinsci.plugins.workflow.libs\n@interface Library { String[] value() }",
                "other/Library.groovy" to "package other\n@interface Library { String[] value() }",
            ),
        )
    }

    @Test
    fun `a default class import resolves the shared-library annotation on the placeholder declaration`() {
        val result = parseWithClassImports("@Library('lib') _\n", libraryClasses, listOf(LIBRARY))

        assertEquals(emptyList(), result.diagnostics.map { it.message })
        assertEquals(false, result.outcome.isDegraded)
        assertEquals(listOf(LIBRARY), declarationAnnotations(result))
    }

    @Test
    fun `without the default class import the shared-library annotation does not resolve`() {
        val result = parseWithClassImports("@Library('lib') _\n", libraryClasses, emptyList())

        assertTrue(result.diagnostics.any { "unable to resolve class Library" in it.message }, "${result.diagnostics}")
    }

    /**
     * Unlike a star import, a default class import is added after the source's own imports and so wins over an
     * explicit import of the same simple name. Jenkins adds `Library` through the same `ImportCustomizer`.
     */
    @Test
    fun `the default class import wins over an explicit import of the same simple name`() {
        val result = parseWithClassImports("import other.Library\n@Library('lib') _\n", libraryClasses, listOf(LIBRARY))

        assertEquals(emptyList(), result.diagnostics.map { it.message })
        assertEquals(listOf(LIBRARY), declarationAnnotations(result))
    }

    private companion object {
        const val LIBRARY = "org.jenkinsci.plugins.workflow.libs.Library"
    }
}
