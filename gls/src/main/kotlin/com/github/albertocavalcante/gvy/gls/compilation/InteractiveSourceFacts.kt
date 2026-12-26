// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.common.UriPathConverter
import com.github.albertocavalcante.gvy.gls.utils.runSuspendCatching
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.gvy.semantics.native.DeclaredClasses
import com.github.albertocavalcante.nativeapi.ExcludedSource
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserSeverity
import java.io.IOException
import java.io.InputStreamReader
import java.lang.ref.WeakReference
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** Bound both the workspace scan and the number of fresh conversions on the request path. */
internal const val MAX_INTERACTIVE_SOURCES = 640
internal const val MAX_FRESH_CONVERSIONS = 64
private const val MAX_SOURCE_CHARS = 2_000_000L
private const val READ_BUFFER_SIZE = 4096
private val sourceReader = WorkspaceReadBudget(timeoutMillis = 2_000L, permits = 8)

/** Only detached declarations are retained; a worker change discards facts from the previous compiler. */
internal class InteractiveSourceFacts(private val readSource: (Path, Long, () -> Unit) -> String? = ::readWithin) {
    private class SourceReadUnavailable(cause: Throwable? = null) :
        IOException("Workspace source read unavailable", cause)
    private data class Key(val path: Path, val digest: String)

    /** A failed conversion can still produce declarations. Only a closed file may use partial facts. */
    private class Fact(val declared: DeclaredClasses?, val error: String?, val scriptName: String?)

    private class Facts(val values: Map<Path, Fact>, val digests: Map<Path, String>)

    private class Selection(
        val request: ParseRequest,
        val excluded: List<ExcludedSource>,
        val closedDigests: Map<Path, String>,
        val observedPaths: Set<Path>,
        val scriptShaped: Boolean,
    )

    private var owner = WeakReference<WorkerSession>(null)
    private val entries = object : LinkedHashMap<Key, Fact>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Fact>): Boolean = size > MAX_FACT_ENTRIES
    }

    /** Only a live selection can transfer ownership. A captured parse may finish after that transfer. */
    @Synchronized
    fun captureWorker(manager: WorkerSessionManager): WorkerSession {
        val worker = manager.current()
        if (owner.get() !== worker) {
            entries.clear()
            owner = WeakReference(worker)
        }
        return worker
    }

    /** Reuse the conversion the disk indexer already performed, including syntax failures. */
    fun seed(path: Path, hash: String, worker: WorkerSession, result: ParseResult) {
        val fact = runSuspendCatching { result.fact() }.getOrNull() ?: return
        synchronized(this) {
            if (owner.get() === worker) remember(Key(path, hash), fact)
        }
    }

    /** Missing resident paths indicate a cold selection; hashes are still checked when sources are read. */
    fun hasColdInputs(paths: List<Path>, worker: WorkerSession): Boolean = synchronized(this) {
        if (owner.get() !== worker) return@synchronized true
        val knownPaths = entries.keys.mapTo(HashSet()) { it.path }
        paths.count { it !in knownPaths } > MAX_FRESH_CONVERSIONS
    }

    fun parse(
        request: ParseRequest,
        worker: WorkerSession,
        onSelection: (Map<Path, String>, Set<Path>) -> Unit = { _, _ -> },
    ): ParseResult {
        val sources = request.workspaceSources
        if (request.parseMode != ParseMode.WORKSPACE || sources.isEmpty() || sources.size > MAX_INTERACTIVE_SOURCES) {
            return worker.parse(request)
        }
        val selected = runSuspendCatching { select(request, worker) }.getOrElse {
            // A wide fallback would just reopen the same stalled path outside the read budget.
            if (it is SourceReadUnavailable) throw it
            null
        }
        if (selected?.scriptShaped == true) onSelection(selected.closedDigests, selected.observedPaths)
        val result = worker.parse(selected?.request ?: request)
        if (selected == null || selected.excluded.isEmpty()) return result
        val outcome = result.outcome
        return result.copy(outcome = outcome.copy(excludedSources = selected.excluded + outcome.excludedSources))
    }

    private fun select(request: ParseRequest, worker: WorkerSession): Selection? {
        val open = overlays(request.uri, request.content, request.openSources) ?: return null
        val paths = (request.workspaceSources + open.keys).distinct()
        if (paths.size > MAX_INTERACTIVE_SOURCES || paths.size == 1) return null
        val observation = sourceReader.read(request.checkCancelled) { check ->
            runSuspendCatching { readSources(paths, open, check) }
        } ?: throw SourceReadUnavailable()
        val texts = observation.getOrElse { throw SourceReadUnavailable(it) } ?: return null
        return narrow(request, worker, open.keys, texts)
    }

    private fun narrow(
        request: ParseRequest,
        worker: WorkerSession,
        open: Set<Path>,
        texts: Map<Path, String>,
    ): Selection? {
        val observed = declarations(texts, worker, request.checkCancelled) ?: return null
        val facts = observed.values
        if (open.any { facts.getValue(it).error != null }) return null
        val declared = facts.mapNotNull { (path, fact) -> fact.declared?.let { path to it } }.toMap()
        val references = WorkspaceReferences(texts.keys.toList(), declared, interactive = true, read = texts::getValue)
        val needed = open.flatMapTo(HashSet()) { references.neededBy(it) }
        val excluded = references.unreadable.map { path ->
            ExcludedSource(path.toString(), checkNotNull(facts.getValue(path).error))
        }
        val selected = request.copy(
            workspaceSources = request.workspaceSources.filter { it in needed && it !in open },
            excludedSources = request.excludedSources + references.unreadable,
        )
        val closedDigests = observed.digests.filterKeys { it !in open }
        val target = UriPathConverter.toPath(request.uri)
        val scriptShaped =
            target != null && facts[target]?.scriptName == target.fileName.toString().substringBeforeLast('.')
        return Selection(selected, excluded, closedDigests, texts.keys, scriptShaped)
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
            val text = open[path] ?: readSource(path, remaining, checkCancelled) ?: return null
            remaining -= text.length
            if (remaining < 0) return null
            text
        }
    }

    private fun declarations(texts: Map<Path, String>, worker: WorkerSession, checkCancelled: () -> Unit): Facts? {
        val keys = texts.map { (path, text) ->
            checkCancelled()
            Key(path, contentHash(text))
        }
        val cached = synchronized(this) {
            if (owner.get() === worker) keys.associateWith { entries[it] } else null
        }
        if (cached == null || cached.values.count { it == null } > MAX_FRESH_CONVERSIONS) return null
        val facts = keys.associate { key ->
            checkCancelled()
            val fact = cached[key] ?: convert(key, texts.getValue(key.path), worker, checkCancelled) ?: return null
            key.path to fact
        }
        return Facts(facts, keys.associate { it.path to it.digest })
    }

    private fun remember(key: Key, fact: Fact) {
        if ((fact.declared?.weight() ?: 0) <= MAX_FACT_WEIGHT) entries[key] = fact
    }

    private fun convert(key: Key, text: String, worker: WorkerSession, checkCancelled: () -> Unit): Fact? {
        val parsed = worker.parse(ParseRequest(uri = key.path.toUri(), content = text, checkCancelled = checkCancelled))
        val fact = try {
            parsed.fact() ?: return null
        } finally {
            parsed.compilationUnit.classLoader.close()
        }
        checkCancelled()
        synchronized(this) {
            if (owner.get() === worker) remember(key, fact)
        }
        return fact
    }

    private fun ParseResult.fact(): Fact? {
        if (outcome.isDegraded) return null
        val declared = ast?.classes?.let(DeclaredClasses::of)
        val error = diagnostics.firstOrNull { it.severity == ParserSeverity.ERROR }?.message
        if (declared == null && error == null) return null
        val scriptName = ast?.classes?.singleOrNull()?.takeIf { it.superClass?.name == "groovy.lang.Script" }?.name
        return Fact(declared, error?.let(ParseOutcome::truncate), scriptName)
    }

    private fun DeclaredClasses.weight(): Int = packageName.length +
        topLevelNames.sumOf(String::length) + classNames.sumOf(String::length) +
        supertypes.entries.sumOf { (name, types) -> name.length + types.sumOf(String::length) } +
        redirecting.sumOf(String::length)

    private companion object {
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
        const val MAX_FACT_ENTRIES = 1_024
        const val MAX_FACT_WEIGHT = 16_384
    }
}

/** Read at most the remaining character budget, even if a file grows while it is read. */
internal fun readWithin(path: Path, limit: Long, checkCancelled: () -> Unit = {}): String? {
    checkCancelled()
    val attrs = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        // A listed file already missing at selection time remains eligible for normal missing-file handling.
        return null
    }
    if (!attrs.isRegularFile) throw IOException("Expected a regular source file")
    val input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)
    val text = InputStreamReader(input, Charsets.UTF_8.newDecoder()).buffered().use { reader ->
        val result = StringBuilder()
        val buffer = CharArray(READ_BUFFER_SIZE)
        var remaining = limit
        while (remaining > 0) {
            checkCancelled()
            val count = reader.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) return@use result.toString()
            result.append(buffer, 0, count)
            remaining -= count
        }
        if (reader.read() == -1) result.toString() else null
    }
    if (!sameRegularFile(path, attrs)) throw IOException("Source changed during selection")
    return text
}

internal fun sameRegularFile(path: Path, original: BasicFileAttributes): Boolean {
    val current = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    val identity = current.isRegularFile && current.fileKey() == original.fileKey()
    return identity && current.size() == original.size() && current.lastModifiedTime() == original.lastModifiedTime()
}
