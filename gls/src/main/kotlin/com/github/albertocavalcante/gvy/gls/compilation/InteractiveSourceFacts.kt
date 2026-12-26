// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.common.UriPathConverter
import com.github.albertocavalcante.gvy.gls.utils.runSuspendCatching
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.semantics.native.DeclaredClasses
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import java.lang.ref.WeakReference
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** Larger workspaces retain the original path until their facts can be prepared off the request path. */
private const val MAX_INTERACTIVE_SOURCES = 64
private const val MAX_SOURCE_CHARS = 2_000_000L
private const val READ_BUFFER_SIZE = 4096

/** Only detached declarations are retained; a worker change discards facts from the previous compiler. */
internal class InteractiveSourceFacts {
    private data class Key(val path: Path, val digest: String)

    private var owner = WeakReference<WorkerSession>(null)
    private val entries = object : LinkedHashMap<Key, DeclaredClasses>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, DeclaredClasses>): Boolean =
            size > MAX_FACT_ENTRIES
    }

    fun parse(request: ParseRequest, worker: WorkerSession): ParseResult {
        val selected = select(request, worker)
        val effective = if (selected ===
            request.workspaceSources
        ) {
            request
        } else {
            request.copy(workspaceSources = selected)
        }
        return worker.parse(effective)
    }

    /** Select only when every source has a complete declaration snapshot for the exact input text. */
    private fun select(request: ParseRequest, worker: WorkerSession): List<Path> {
        val sources = request.workspaceSources
        if (request.parseMode != ParseMode.WORKSPACE || sources.isEmpty() || sources.size > MAX_INTERACTIVE_SOURCES) {
            return sources
        }
        val checkCancelled = request.checkCancelled
        val open = overlays(request.uri, request.content, request.openSources) ?: return sources
        return runSuspendCatching {
            val paths = (sources + open.keys).distinct()
            if (paths.size > MAX_INTERACTIVE_SOURCES || paths.size == 1) return@runSuspendCatching sources
            val texts = readSources(paths, open, checkCancelled) ?: return@runSuspendCatching sources
            val declared = texts.mapValues { (path, text) ->
                checkCancelled()
                getOrParse(path, text, worker, checkCancelled) ?: return@runSuspendCatching sources
            }
            val references = WorkspaceReferences(paths, declared, interactive = true, read = texts::getValue)
            val needed = open.keys.flatMapTo(HashSet()) { references.neededBy(it) }
            sources.filter { it in needed && it !in open }
        }.getOrDefault(sources)
    }

    private fun overlays(uri: URI, content: String, others: Map<URI, String>): Map<Path, String>? {
        if (others.size >= MAX_INTERACTIVE_SOURCES) return null
        val open = LinkedHashMap<Path, String>()
        for ((key, text) in others + (uri to content)) {
            val path = UriPathConverter.toPath(key) ?: return null
            if (open.put(path, text) != null) return null
        }
        return open
    }

    private fun readSources(
        paths: List<Path>,
        open: Map<Path, String>,
        checkCancelled: () -> Unit,
    ): Map<Path, String>? {
        var remaining = MAX_SOURCE_CHARS
        return paths.associateWith { path ->
            checkCancelled()
            val text = open[path] ?: readWithin(path, remaining) ?: return null
            remaining -= text.length
            if (remaining < 0) return null
            text
        }
    }

    private fun getOrParse(
        path: Path,
        text: String,
        worker: WorkerSession,
        checkCancelled: () -> Unit,
    ): DeclaredClasses? {
        val key = Key(path, contentHash(text))
        synchronized(this) {
            if (owner.get() !== worker) {
                entries.clear()
                owner = WeakReference(worker)
            }
            entries[key]?.let { return it }
        }
        val parsed = worker.parse(
            ParseRequest(
                uri = path.toUri(),
                content = text,
                // ParseRequest defaults to conversion, before type resolution.
                checkCancelled = checkCancelled,
            ),
        )
        val declared = try {
            parsed.takeIf { it.isSuccessful && !it.outcome.isDegraded }
                ?.ast?.classes?.let(DeclaredClasses::of) ?: return null
        } finally {
            parsed.compilationUnit.classLoader.close()
        }
        checkCancelled()
        synchronized(this) {
            if (owner.get() === worker && declared.weight() <= MAX_FACT_WEIGHT) entries[key] = declared
        }
        return declared
    }

    private fun DeclaredClasses.weight(): Int = packageName.length +
        topLevelNames.sumOf(String::length) + classNames.sumOf(String::length) +
        supertypes.entries.sumOf { (name, types) -> name.length + types.sumOf(String::length) } +
        redirecting.sumOf(String::length)

    private companion object {
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
        const val MAX_FACT_ENTRIES = 256
        const val MAX_FACT_WEIGHT = 65_536
    }
}

/** Read at most the remaining character budget, even if a file grows while it is read. */
private fun readWithin(path: Path, limit: Long): String? = Files.newBufferedReader(path).use { reader ->
    val result = StringBuilder()
    val buffer = CharArray(READ_BUFFER_SIZE)
    var remaining = limit
    while (remaining > 0) {
        val count = reader.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
        if (count < 0) return@use result.toString()
        result.append(buffer, 0, count)
        remaining -= count
    }
    if (reader.read() == -1) result.toString() else null
}
