// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.types.SemanticTypeResolver
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.runBlocking
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Each transient compile is a full parse, so a keystroke should pay for one when one suffices (audit H11). */
class CompletionCompileCountTest {
    @TempDir
    lateinit var root: Path

    private val uri = URI.create("file:///CompileCount.groovy")
    private val observeMiss = AtomicBoolean(false)
    private val requests = ConcurrentLinkedQueue<ParseRequest>()
    private val compilation = GroovyCompilationService(workerSessionDecorator = { delegate ->
        object : WorkerSession {
            override fun parse(request: ParseRequest): ParseResult {
                requests.add(request)
                val initial = request.content.contains(CompletionProvider.DUMMY_IDENTIFIER) &&
                    !request.content.contains(DEF_DUMMY)
                if (observeMiss.get() && request.uri == uri && initial) {
                    request.workspaceClassLocator?.invoke("pkg.Hidden").let {}
                }
                return delegate.parse(request)
            }
        }
    })
    private val resolver = SemanticTypeResolver(compilation.classpathService.getTypeLookup())

    @AfterEach
    fun close(): Unit = compilation.clearCaches()

    @Test
    fun `an unrelated error elsewhere costs one compile when the dummy parsed as an expression`(): Unit = runBlocking {
        // `Missing` cannot resolve, so the buffer never compiles cleanly, but `value.` parses fine.
        val source = "Missing broken = null\nString value = 'text'\nvalue."

        val items = complete(source)

        assertTrue(items.any { it.label == "substring" && it.kind == CompletionItemKind.Method })
        assertEquals(1L, compilation.compilationStats().parseDispatches)
    }

    @Test
    fun `a bare class body retries with def and completes from that AST`(): Unit = runBlocking {
        val source = "class Other {}\nclass Greeter {\n    \n}"

        val items = complete(source, line = 2, character = 4)

        assertTrue(
            items.any { it.label == "Other" && it.kind == CompletionItemKind.Class },
            "only the def copy yields an AST here: ${items.map { it.label }}",
        )
        assertEquals(2L, compilation.compilationStats().parseDispatches)
        assertTrue(requests.any { it.content.contains(DEF_DUMMY) })
        val again = complete(source, line = 2, character = 4)
        assertEquals(items.map { it.label }, again.map { it.label })
        assertEquals(
            2L,
            compilation.compilationStats().parseDispatches,
            "unchanged repeat must reuse the selected def repair",
        )
    }

    @Test
    fun `a dummy rejected in a static scope retries with def`(): Unit = runBlocking {
        // Groovy reports the bare name itself ("Apparent variable ... in a static scope").
        val source = "class A { static void m() {  } }"

        val position = source.indexOf("{  }") + 2
        val first = complete(source, line = 0, character = position)
        assertTrue(requests.any { it.content.contains(DEF_DUMMY) })
        assertEquals(2L, compilation.compilationStats().parseDispatches)
        val second = complete(source, line = 0, character = position)
        assertEquals(first.map { it.label }, second.map { it.label })
        assertEquals(2L, compilation.compilationStats().parseDispatches)
    }

    @Test
    fun `a repeated constructor repair reuses the chosen parse`(): Unit = runBlocking {
        val source = "class Greeter {}\nnew Gr"
        val first = complete(source)
        assertTrue(requests.any { it.content.contains("${CompletionProvider.DUMMY_IDENTIFIER}()") })
        assertEquals(2L, compilation.compilationStats().parseDispatches)

        val second = complete(source)

        assertEquals(first.map { it.label }, second.map { it.label })
        assertEquals(
            2L,
            compilation.compilationStats().parseDispatches,
            "unchanged repeat must not replay the failed copy",
        )
    }

    @Test
    fun `unmanaged content and cursor changes do not reuse a prior selection`(): Unit = runBlocking {
        val source = "class Other {}\nclass Greeter {\n    \n}"
        complete(source, line = 2, character = 4)
        val firstCount = compilation.compilationStats().parseDispatches

        val different = "class Changed {}\nclass Greeter {\n    \n}"
        complete(different, line = 2, character = 4)
        val afterEdit = compilation.compilationStats().parseDispatches
        assertTrue(afterEdit > firstCount, "unmanaged source change must not reuse")
        complete(different, line = 1, character = 0)
        assertTrue(compilation.compilationStats().parseDispatches > afterEdit, "a different cursor must not reuse")
    }

    @Test
    fun `an initial repair lookup miss becoming real invalidates the selected retry`(): Unit = runBlocking {
        val hidden = Files.writeString(root.resolve("Other.groovy"), "package pkg\nclass Hidden {}")
        compilation.updateWorkspaceModel(root, emptyList(), listOf(root))
        compilation.updateServerConfiguration(
            ServerConfiguration(compilationMode = ServerConfiguration.CompilationMode.SINGLE_FILE),
        )
        observeMiss.set(true)
        val source = "class Other {}\nclass Greeter {\n    \n}"
        complete(source, line = 2, character = 4)
        assertEquals(2L, compilation.compilationStats().parseDispatches)

        compilation.indexAllWorkspaceSources(listOf(hidden.toUri()))
        val afterIndex = compilation.compilationStats().parseDispatches
        complete(source, line = 2, character = 4)

        assertTrue(compilation.compilationStats().parseDispatches > afterIndex, "the initial miss must be revalidated")
    }

    private companion object {
        const val DEF_DUMMY = "def ${CompletionProvider.DUMMY_IDENTIFIER}"
    }

    private suspend fun complete(
        source: String,
        line: Int = source.lines().lastIndex,
        character: Int = source.lines().last().length,
    ): List<CompletionItem> = CompletionProvider.getContextualCompletions(
        uri = uri.toString(),
        line = line,
        character = character,
        compilationService = compilation,
        semanticResolver = resolver,
        content = source,
    )
}
