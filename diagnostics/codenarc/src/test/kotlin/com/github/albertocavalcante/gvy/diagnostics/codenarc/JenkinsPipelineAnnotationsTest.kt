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
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.annotation.ElementType
import java.lang.annotation.Retention
import java.lang.annotation.RetentionPolicy
import java.lang.annotation.Target
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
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
 * server's class path, and only the compile of a Jenkins-profile file sees them, from one private directory per process
 * outside the workspace.
 */
class JenkinsPipelineAnnotationsTest {
    @TempDir
    lateinit var workspace: Path

    /** Stands in for the CodeNarc temp tree in the tests of [JenkinsPipelineAnnotations.directory]. */
    @TempDir
    lateinit var tree: Path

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

    /** The class path entry a Jenkins compile adds to the plain compile's. */
    private fun addedEntry(jenkins: ParseRequest, plain: ParseRequest): Path =
        (jenkins.classpath - plain.classpath.toSet()).single()

    @Test
    fun `a Jenkins compile adds Jenkins' imports and one server-written directory outside the workspace`() {
        val (plainRequests, plain) = requestsOf(AnalysisCompileProfile.PlainGroovy)
        plain.use { it.ast }
        val (requests, source) = requestsOf(SERVER_JENKINS_COMPILE)

        val trusted = source.use { jenkins ->
            assertNotNull(jenkins.ast, "NonCPS resolves")
            val request = requests.single()
            val directory = addedEntry(request, plainRequests.first())

            assertEquals(JenkinsDefaultImports.STAR_IMPORTS, request.defaultStarImports)
            assertEquals(JenkinsDefaultImports.CLASS_IMPORTS, request.defaultImports)
            assertEquals(ParseMode.MINIMAL, request.parseMode)
            assertEquals(emptyList(), request.sourceRoots + request.workspaceSources)
            assertFalse(directory.toRealPath().startsWith(workspace.toRealPath()), "$directory is in the workspace")
            assertEquals(CLASS_FILES, filesUnder(directory))
            directory
        }

        assertTrue(trusted.exists(), "kept for the next compile: one directory per process")
        assertEquals(DefaultCodeAnalyzer.baseTempDir.resolve(JenkinsPipelineAnnotations.DIRECTORY_NAME), trusted)
    }

    /**
     * Groovy caches the stub of each class file it reads by URL and never evicts it, so every compile must read the
     * same files: two Jenkins compiles get the same directory.
     */
    @Test
    fun `two Jenkins compiles reuse the same directory`() {
        val (plainRequests, plain) = requestsOf(AnalysisCompileProfile.PlainGroovy)
        plain.use { it.ast }
        val (first, firstSource) = requestsOf(SERVER_JENKINS_COMPILE)
        firstSource.use { assertNotNull(it.ast) }
        val (second, secondSource) = requestsOf(SERVER_JENKINS_COMPILE)
        secondSource.use { assertNotNull(it.ast) }

        assertEquals(
            addedEntry(first.single(), plainRequests.first()),
            addedEntry(second.single(), plainRequests.first()),
        )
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
    fun `the directory is written again when it or its tree was deleted`() {
        val base = tree.resolve("codenarc-lsp")
        val directory = JenkinsPipelineAnnotations.directory(base)

        directory.toFile().deleteRecursively()
        assertEquals(directory, JenkinsPipelineAnnotations.directory(base))
        assertEquals(CLASS_FILES, filesUnder(directory))

        base.toFile().deleteRecursively()
        assertEquals(directory, JenkinsPipelineAnnotations.directory(base))
        assertEquals(CLASS_FILES, filesUnder(directory))
    }

    @Test
    fun `a class file that does not hold the server's bytes is written again`() {
        val base = tree.resolve("codenarc-lsp")
        val directory = JenkinsPipelineAnnotations.directory(base)
        val nonCps = directory.resolve(CLASS_FILES.first())
        val expected = Files.readAllBytes(nonCps)

        Files.write(nonCps, byteArrayOf(1, 2, 3))
        JenkinsPipelineAnnotations.directory(base)

        assertTrue(Files.readAllBytes(nonCps).contentEquals(expected))
        assertTrue(expected.contentEquals(JenkinsPipelineAnnotations.declarations.first().classFile()))
    }

    @Test
    fun `the tree and the directory are readable by this user only`() {
        val base = tree.resolve("codenarc-lsp")
        assumeTrue(workspace.fileSystem.supportedFileAttributeViews().contains("posix"), "POSIX file system")
        val ownerOnly = PosixFilePermissions.fromString("rwx------")

        // Created by gvy, and narrowed again when something widened them.
        val directory = JenkinsPipelineAnnotations.directory(base)
        assertEquals(ownerOnly, Files.getPosixFilePermissions(base))
        assertEquals(ownerOnly, Files.getPosixFilePermissions(directory))
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"))
        JenkinsPipelineAnnotations.directory(base)
        assertEquals(ownerOnly, Files.getPosixFilePermissions(directory))
        assertEquals(ownerOnly, Files.getPosixFilePermissions(JenkinsPipelineAnnotations.directory()))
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
