// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.jenkins.JenkinsDefaultImports
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import io.mockk.every
import io.mockk.spyk
import org.codehaus.groovy.control.Phases
import org.codenarc.source.SourceString
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.annotation.ElementType
import java.lang.annotation.Retention
import java.lang.annotation.RetentionPolicy
import java.lang.annotation.Target
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The server's own declarations of the Jenkins Pipeline annotations (#2257): they match upstream, they are not on the
 * server's class path, and only the compile of a Jenkins-profile file sees them, from a directory outside the workspace
 * that is deleted with the compile.
 */
class JenkinsPipelineAnnotationsTest {
    @TempDir
    lateinit var workspace: Path

    /** A loader that sees only the JDK and the class files given to it, so a declaration is read as written. */
    private class IsolatedLoader : ClassLoader(null) {
        fun define(declaration: AnnotationDeclaration): Class<*> {
            val bytes = declaration.classFile()
            return defineClass(declaration.name, bytes, 0, bytes.size)
        }
    }

    private fun declared(name: String): Class<*> =
        IsolatedLoader().define(JenkinsPipelineAnnotations.declarations.single { it.name == name })

    /** NonCPS.java at workflow-cps-plugin 05c0cb8, module lib: `@Target(METHOD) @Retention(RUNTIME) @interface`. */
    @Test
    fun `NonCPS is declared as in workflow-cps`() {
        val nonCps = declared(NON_CPS)

        assertTrue(nonCps.isAnnotation)
        assertEquals(RetentionPolicy.RUNTIME, nonCps.getAnnotation(Retention::class.java)?.value)
        assertEquals(listOf(ElementType.METHOD), nonCps.getAnnotation(Target::class.java)?.value?.toList())
        assertEquals(emptyList(), nonCps.declaredMethods.map { it.name })
    }

    /** Library.java at pipeline-groovy-lib-plugin c95f70d: no `@Retention`, no `@Target`, `String[] value()`. */
    @Test
    fun `Library is declared as in pipeline-groovy-lib`() {
        val library = declared(LIBRARY)

        assertTrue(library.isAnnotation)
        assertNull(library.getAnnotation(Retention::class.java), "no @Retention: CLASS retention")
        assertNull(library.getAnnotation(Target::class.java), "no @Target: every declaration")
        val value = library.declaredMethods.single()
        assertEquals("value", value.name)
        assertEquals(Array<String>::class.java, value.returnType)
        assertNull(value.defaultValue, "value has no default")
    }

    @Test
    fun `the declarations cover the Jenkins class import and the CPS star import`() {
        val names = JenkinsPipelineAnnotations.declarations.map { it.name }

        assertEquals(listOf(NON_CPS, LIBRARY), names)
        assertTrue(JenkinsDefaultImports.CLASS_IMPORTS.all { it in names })
        assertEquals(JenkinsDefaultImports.STAR_IMPORTS.first(), NON_CPS.substringBeforeLast('.'))
    }

    @Test
    fun `the server's own class loader does not see the declarations`() {
        val serverLoader = AnalysisPhaseSource::class.java.classLoader

        for (name in listOf(NON_CPS, LIBRARY)) {
            assertFailsWith<ClassNotFoundException> { Class.forName(name, false, serverLoader) }
            assertNull(serverLoader.getResource(name.replace('.', '/') + ".class"))
        }
    }

    /** The requests a source hands the facade; the facade still compiles them. */
    private fun requestsOf(
        profile: AnalysisCompileProfile,
        code: String = "@NonCPS\ndef f() {}\n",
    ): Pair<List<ParseRequest>, AnalysisPhaseSource> {
        val requests = mutableListOf<ParseRequest>()
        val facade = spyk(GroovyParserFacade())
        every { facade.parse(any<ParseRequest>()) } answers {
            requests += firstArg<ParseRequest>()
            callOriginal()
        }
        val file = workspace.resolve("Jenkinsfile").also { it.writeText(code) }
        val source = AnalysisPhaseSource(SourceString(code), Phases.SEMANTIC_ANALYSIS, file.toUri(), profile) { facade }
        return requests to source
    }

    @Test
    fun `a Jenkins compile adds Jenkins' imports and one server-written directory outside the workspace`() {
        val (plainRequests, plain) = requestsOf(AnalysisCompileProfile.PlainGroovy)
        plain.use { it.ast }
        val (requests, source) = requestsOf(SERVER_JENKINS_COMPILE)

        val trusted = source.use { jenkins ->
            assertNotNull(jenkins.ast, "NonCPS resolves")
            val request = requests.single()
            val added = request.classpath - plainRequests.first().classpath.toSet()
            val directory = added.single()

            assertEquals(JenkinsDefaultImports.STAR_IMPORTS, request.defaultStarImports)
            assertEquals(JenkinsDefaultImports.CLASS_IMPORTS, request.defaultImports)
            assertEquals(ParseMode.MINIMAL, request.parseMode)
            assertEquals(emptyList(), request.sourceRoots + request.workspaceSources)
            assertFalse(directory.toRealPath().startsWith(workspace.toRealPath()), "$directory is in the workspace")
            assertEquals(CLASS_FILES, filesUnder(directory))
            directory
        }

        assertFalse(trusted.exists(), "deleted when the source is closed")
    }

    @Test
    fun `a plain compile adds no Jenkins import and no class directory`() {
        val (requests, source) = requestsOf(AnalysisCompileProfile.PlainGroovy)

        source.use { assertNull(it.ast, "NonCPS does not resolve") }

        val request = requests.first()
        assertEquals(emptyList(), request.defaultStarImports + request.defaultImports)
        assertTrue(
            request.classpath.none {
                Files.isDirectory(it) && filesUnder(it) == CLASS_FILES
            },
            "${request.classpath}",
        )
    }

    @Test
    fun `every compile gets its own directory`() {
        val first = JenkinsPipelineAnnotations.materialize()
        val second = JenkinsPipelineAnnotations.materialize()

        first.use { a -> second.use { b -> assertTrue(a.path != b.path) } }

        assertFalse(first.path.exists() || second.path.exists())
    }

    private fun filesUnder(directory: Path): Set<String> = Files.walk(directory).use { paths ->
        paths.filter { it.isRegularFile() }.map { directory.relativize(it).toString().replace('\\', '/') }.toList()
    }.toSet()

    private companion object {
        const val NON_CPS = "com.cloudbees.groovy.cps.NonCPS"
        const val LIBRARY = "org.jenkinsci.plugins.workflow.libs.Library"
        val CLASS_FILES = setOf(
            "com/cloudbees/groovy/cps/NonCPS.class",
            "org/jenkinsci/plugins/workflow/libs/Library.class",
        )
    }
}
