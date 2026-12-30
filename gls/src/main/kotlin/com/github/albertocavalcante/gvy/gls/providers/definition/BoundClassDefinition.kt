// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.gvy.gls.compilation.CompiledDocumentSnapshot
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.compilation.readWithin
import com.github.albertocavalcante.gvy.gls.config.ServerConfiguration
import com.github.albertocavalcante.gvy.gls.providers.definition.resolution.WorkspaceClass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** An explicit import may already resolve through a source root before the disk index reaches that file. */
internal class BoundClassDefinition(
    private val service: GroovyCompilationService,
    private val readDisk: suspend (Path) -> String? = ::readBoundedSource,
) {
    internal class Binding(
        val name: String,
        val path: Path,
        val roots: List<Path>,
        val current: () -> Boolean,
    )

    /** Only the compiler's real source URI can supply a candidate. Never derive a destination from spelling. */
    fun capture(uri: URI, name: String, model: GroovyAstModel?): Binding? {
        if (service.serverConfiguration.compilationMode != ServerConfiguration.CompilationMode.SINGLE_FILE) return null
        val ownership = service.compilationCacheService.ownership
        val ticket = ownership.begin(uri)
        val workspace = service.workspaceManager.current()
        val document = service.documents.getSnapshot(uri)
        val snapshot = service.getCompiledSnapshot(uri) ?: return null
        val sameSource = document?.content == snapshot.sourceText && snapshot.parseResult.astModel === model
        return boundPath(snapshot, name)?.takeIf { sameSource && it in workspace.sources && it.toUri() != uri }?.let {
            val target = it.toUri()
            val targetBuffer = service.documents.getSnapshot(target)
            Binding(name, it, workspace.sourceRoots) {
                val sameBuffers = service.documents.getSnapshot(uri) === document &&
                    service.documents.getSnapshot(target) === targetBuffer
                val sameWorkspace = service.workspaceManager.current() === workspace && ownership.inputsCurrent(ticket)
                sameBuffers && sameWorkspace && service.getCompiledSnapshot(uri)?.parseResult === snapshot.parseResult
            }
        }
    }

    private fun boundPath(snapshot: CompiledDocumentSnapshot, name: String): Path? {
        val imports = snapshot.parseResult.ast?.imports.orEmpty()
        val imported = imports.singleOrNull { it.className == name }
        val bound = imported?.type?.redirect() ?: return null
        val real = bound.isPrimaryClassNode && bound.outerClass == null && bound.name == name
        return if (real) sourcePath(bound.module?.context?.name) else null
    }

    /** Once bound, a stale or conflicting candidate must not fall through to a simple-name guess. */
    suspend fun resolve(binding: Binding): WorkspaceClass? {
        val uri = binding.path.toUri()
        val before = currentText(binding) ?: return null
        val target = service.ensureCompiled(uri)?.let { service.getCompiledSnapshot(uri) } ?: return null
        val after = currentText(binding)
        currentCoroutineContext().ensureActive()
        val sameText = before == target.sourceText && before == after
        val sameTarget = service.getCompiledSnapshot(uri)?.parseResult === target.parseResult
        return if (sameText && sameTarget && binding.current()) {
            target.parseResult.ast?.classes?.singleOrNull { it.outerClass == null && it.name == binding.name }
                ?.let { WorkspaceClass(it, uri) }
        } else {
            null
        }
    }

    private suspend fun currentText(binding: Binding): String? {
        if (withContext(Dispatchers.IO) { hasCompetingSource(binding) }) return null
        val indexed = service.symbolIndexingService.classLocator.find(binding.name, null)
        if (indexed.any { it.path.toAbsolutePath().normalize() != binding.path }) return null
        return service.documents.getSnapshot(binding.path.toUri())?.content ?: readDisk(binding.path)
    }

    private fun sourcePath(name: String?): Path? = runCatching {
        val uri = URI.create(name ?: return null)
        if (uri.scheme == "file") Path.of(uri).toAbsolutePath().normalize() else null
    }.getOrNull()

    private fun hasCompetingSource(binding: Binding): Boolean {
        val parts = binding.name.split('.')
        if (binding.roots.size > MAX_ROOTS || !parts.all(::identifier)) return true
        val relative = parts.joinToString("/") + ".groovy"
        return binding.roots.any { root ->
            val candidate = root.resolve(relative).toAbsolutePath().normalize()
            candidate != binding.path && !Files.notExists(candidate)
        }
    }

    private fun identifier(name: String): Boolean =
        name.isNotEmpty() && Character.isJavaIdentifierStart(name.first()) && name.all(Character::isJavaIdentifierPart)

    companion object {
        private const val MAX_ROOTS = 64
    }
}

private const val MAX_SOURCE_CHARS = 2_000_000L

private suspend fun readBoundedSource(path: Path): String? = withContext(Dispatchers.IO) {
    val job = currentCoroutineContext()
    try {
        readWithin(path, MAX_SOURCE_CHARS) { job.ensureActive() }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}
