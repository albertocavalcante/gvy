// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.services.DocumentProvider
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.source.DocumentVersion
import com.github.albertocavalcante.nativeapi.Fallback
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserDiagnostic
import kotlinx.coroutines.runBlocking
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class InteractiveSourceSelectionTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `normal and transient requests select from their actual text`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target {}")
        val first = Files.writeString(root.resolve("First.groovy"), "class First {}")
        val second = Files.writeString(root.resolve("Second.groovy"), "class Second {}")
        val unrelated = Files.writeString(root.resolve("Unrelated.groovy"), "class Unrelated {}")
        val documents = DocumentProvider()
        val selections = Collections.synchronizedList(mutableListOf<List<Path>>())
        val observe = AtomicBoolean(false)
        val service = GroovyCompilationService(documentProvider = documents, workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (observe.get() && request.uri == target.toUri() &&
                        request.compilePhase > Phases.CONVERSION
                    ) {
                        selections.add(request.workspaceSources)
                    }
                    return delegate.parse(request)
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.getWorkspaceCompiler().compileWorkspace()
            service.onDocumentOpened(target.toUri())
            documents.put(target.toUri(), "class Target { First value }", DocumentVersion.of(1))
            observe.set(true)

            service.acquireSnapshot(target.toUri())
            service.compileTransient(target.toUri(), "class Target { Second value }")

            assertTrue(first in selections[0])
            assertFalse(second in selections[0])
            assertTrue(second in selections[1])
            assertFalse(first in selections[1])
            assertTrue(selections.none { unrelated in it })
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `an unsaved renamed dependency contributes its own dependencies`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target { Renamed value }")
        val dependency = Files.writeString(root.resolve("Old.groovy"), "class Old {}")
        val helper = Files.writeString(root.resolve("Helper.groovy"), "class Helper {}")
        val unrelated = Files.writeString(root.resolve("Unrelated.groovy"), "class Unrelated {}")
        val documents = DocumentProvider()
        val requests = Collections.synchronizedList(mutableListOf<ParseRequest>())
        val observe = AtomicBoolean(false)
        val service = GroovyCompilationService(documentProvider = documents, workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (observe.get() && request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) {
                        requests.add(request)
                    }
                    return delegate.parse(request)
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.getWorkspaceCompiler().compileWorkspace()
            service.onDocumentOpened(dependency.toUri())
            documents.put(dependency.toUri(), "class Renamed { Helper value }", DocumentVersion.of(1))
            service.onDocumentOpened(target.toUri())
            documents.put(target.toUri(), "class Target { Renamed value }", DocumentVersion.of(1))
            observe.set(true)

            service.acquireSnapshot(target.toUri())

            assertTrue(requests.single().openSources[dependency.toUri()] == "class Renamed { Helper value }")
            assertTrue(helper in requests.single().workspaceSources)
            assertFalse(unrelated in requests.single().workspaceSources)
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `a broken declaration widens to the original workspace`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target {}")
        val broken = Files.writeString(root.resolve("Broken.groovy"), "class Broken { void bad( }")
        val requests = Collections.synchronizedList(mutableListOf<ParseRequest>())
        val service = GroovyCompilationService(workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) requests.add(request)
                    return delegate.parse(request)
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.acquireSnapshot(target.toUri())

            assertTrue(broken in requests.single().workspaceSources)
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `repeated transient requests reuse successful declaration facts`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target { Helper value }")
        val helper = Files.writeString(root.resolve("Helper.groovy"), "class Helper {}")
        val conversions = AtomicInteger()
        val service = GroovyCompilationService(workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (request.compilePhase == Phases.CONVERSION) conversions.incrementAndGet()
                    return delegate.parse(request)
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            service.compileTransient(target.toUri(), "class Target { Helper value }")
            val first = conversions.get()
            assertTrue(first > 0)

            service.compileTransient(target.toUri(), "class Target { Helper value }")

            assertTrue(conversions.get() == first)

            Files.writeString(helper, "class Helper { int value }")
            service.compileTransient(target.toUri(), "class Target { Helper value }")
            assertTrue(conversions.get() > first)
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `unsaved method constructor and alias agree with a full workspace compile`(): Unit = runBlocking {
        val target = Files.writeString(root.resolve("Target.groovy"), "class Target {}")
        val helper = Files.writeString(root.resolve("Helper.groovy"), "package p\nclass Helper {}")
        val unrelated = Files.writeString(root.resolve("Unrelated.groovy"), "class Unrelated {}")
        val documents = DocumentProvider()
        val observed = Collections.synchronizedList(mutableListOf<Pair<ConstructorFact, ConstructorFact>>())
        val service = GroovyCompilationService(documentProvider = documents, workerSessionDecorator = { delegate ->
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    val selected = delegate.parse(request)
                    if (request.uri == target.toUri() && request.compilePhase > Phases.CONVERSION) {
                        val full = delegate.parse(request.copy(workspaceSources = listOf(target, helper, unrelated)))
                        try {
                            observed.add(constructorFact(selected) to constructorFact(full))
                        } finally {
                            full.compilationUnit.classLoader.close()
                        }
                    }
                    return selected
                }
            }
        })
        try {
            service.updateWorkspaceModel(root, emptyList(), listOf(root))
            val text = "import p.Helper as Alias\nclass Target { def make() { new Alias() } }"
            service.onDocumentOpened(target.toUri())
            documents.put(target.toUri(), text, DocumentVersion.of(1))

            service.acquireSnapshot(target.toUri())

            val (selected, full) = observed.single()
            assertEquals(full, selected)
            assertEquals("p.Helper", selected.typeName)
            val sourceUri = if (selected.sourceName.startsWith("file:")) {
                URI.create(selected.sourceName)
            } else {
                Path.of(selected.sourceName).toUri()
            }
            assertEquals(helper.toUri(), sourceUri)
            assertEquals(2, selected.declarationLine)
            assertEquals(2, selected.callLine)
            assertTrue(selected.stubbedClasses.isEmpty())
        } finally {
            service.shutdown()
        }
    }

    private data class ConstructorFact(
        val typeName: String,
        val sourceName: String,
        val declarationLine: Int,
        val callLine: Int,
        val diagnostics: List<ParserDiagnostic>,
        val stubbedClasses: List<String>,
        val fallback: Fallback?,
    )

    private fun constructorFact(result: ParseResult): ConstructorFact {
        val target = assertNotNull(result.ast).classes.first { it.nameWithoutPackage == "Target" }
        var call: ConstructorCallExpression? = null
        target.methods.first { it.name == "make" }.code.visit(object : CodeVisitorSupport() {
            override fun visitConstructorCallExpression(expression: ConstructorCallExpression) {
                call = expression
                super.visitConstructorCallExpression(expression)
            }
        })
        val expression = assertNotNull(call)
        val declaration = expression.type.redirect()
        return ConstructorFact(
            declaration.name,
            declaration.module?.context?.name.orEmpty(),
            declaration.lineNumber,
            expression.lineNumber,
            result.diagnostics,
            result.outcome.stubbedClasses,
            result.outcome.fallback,
        )
    }
}
