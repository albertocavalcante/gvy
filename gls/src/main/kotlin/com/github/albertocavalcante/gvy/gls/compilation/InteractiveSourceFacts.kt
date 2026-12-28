// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.tokens.TokenContext
import com.github.albertocavalcante.gvy.common.UriPathConverter
import com.github.albertocavalcante.gvy.gls.utils.runSuspendCatching
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.gvy.jenkins.JenkinsDefaultImports
import com.github.albertocavalcante.gvy.semantics.native.DeclaredClasses
import com.github.albertocavalcante.gvy.source.Utf16Offset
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
private const val MAX_COMMENT_CHECKS = 128
private const val READ_BUFFER_SIZE = 4096
private val sourceReader = WorkspaceReadBudget(timeoutMillis = 2_000L, permits = 8)

/** Only detached source facts are retained; a worker change discards facts from the previous compiler. */
internal class InteractiveSourceFacts(private val readSource: (Path, Long, () -> Unit) -> String? = ::readWithin) {
    private class SourceReadUnavailable(cause: Throwable? = null) :
        IOException("Workspace source read unavailable", cause)
    private data class Key(val path: Path, val digest: String)

    /** A failed conversion can still produce declarations. Only a closed file may use partial facts. */
    private class Fact(
        val declared: DeclaredClasses?,
        val error: String?,
        val scriptName: String?,
        val generatedScript: Boolean,
        val comments: List<IntRange>,
    )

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
    fun seed(path: Path, hash: String, worker: WorkerSession, result: ParseResult, text: String) {
        val fact = runSuspendCatching { result.fact(text) }.getOrNull() ?: return
        synchronized(this) {
            if (owner.get() === worker) remember(Key(path, hash), fact)
        }
    }

    /** Missing resident paths indicate a cold selection; hashes are still checked when sources are read. */
    fun missingResidentPaths(paths: List<Path>, worker: WorkerSession): Int = synchronized(this) {
        if (owner.get() !== worker) return@synchronized paths.size
        val knownPaths = entries.keys.mapTo(HashSet()) { it.path }
        paths.count { it !in knownPaths }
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
        val target = UriPathConverter.toPath(request.uri)
        val scriptShaped =
            target != null && facts[target]?.scriptName == target.fileName.toString().substringBeforeLast('.')
        val lookup = scriptShaped && request.supportsStepLookup(target.parent, facts.getValue(target))
        val references = WorkspaceReferences(
            texts.keys.toList(),
            declared,
            interactive = true,
            trackStepUses = lookup,
            read = { path -> texts.getValue(path).withoutCommentBodies(facts.getValue(path).comments) },
        )
        val needed = open.flatMapTo(HashSet()) { references.neededBy(it) }
        val excluded = references.unreadable.map { path ->
            ExcludedSource(path.toString(), checkNotNull(facts.getValue(path).error))
        }
        val selected = request.copy(
            workspaceSources = request.workspaceSources.filter { it in needed && it !in open },
            excludedSources = request.excludedSources + references.unreadable,
        )
        val closedDigests = observed.digests.filterKeys { it !in open }
        val inputs = if (lookup) selected.deferCalledSteps(target, facts, references) else selected
        return Selection(inputs, excluded, closedDigests, texts.keys, scriptShaped)
    }

    /**
     * Jenkins dispatches step calls through vars. Keep the whole
     * dependency closure and freshness proof, but let the compiler request the script itself on demand.
     * In particular a value use, import, type, constructor or possible redirect keeps the input eager.
     */
    private fun ParseRequest.deferCalledSteps(
        target: Path,
        facts: Map<Path, Fact>,
        references: WorkspaceReferences,
    ): ParseRequest {
        val directory = target.parent
        val candidates = workspaceSources.stepCandidates(directory, facts)
        for (path in workspaceSources + listOf(target)) {
            if (candidates.isEmpty()) break
            checkCancelled()
            candidates.keys.removeAll(references.namesOutsideCalls(path) ?: return this)
        }
        if (candidates.size !in 1..MAX_DEFERRED_STEPS || !unshadowedSteps(candidates.keys)) return this
        val deferred = candidates.mapValues { listOf(it.value) }
        return copy(
            workspaceSources = workspaceSources.filterNot { it in candidates.values },
            workspaceClassLocator = { name -> deferred[name].orEmpty() },
        )
    }

    // Use the profile captured with this compile. A directory named vars alone says nothing about dispatch.
    private fun ParseRequest.supportsStepLookup(directory: Path?, target: Fact): Boolean =
        defaultStarImports == JenkinsDefaultImports.STAR_IMPORTS && defaultImports.isEmpty() &&
            directory?.fileName?.toString() == "vars" && target.generatedScript &&
            workspaceClassLocator == null && openSources.isEmpty()

    // Native resolution consults the classpath before the locator. Fall back on archives, unknown
    // roots and competing resources. Never enumerate a directory or open a project archive here.
    private fun ParseRequest.unshadowedSteps(names: Set<String>): Boolean {
        val roots = (classpath + sourceRoots).distinct()
        if (roots.size > MAX_STEP_ROOTS) return false
        return sourceReader.read(checkCancelled) { check ->
            roots.all { root ->
                check()
                Files.isDirectory(root) && names.all { name ->
                    check()
                    Files.notExists(root.resolve("$name.class")) && Files.notExists(root.resolve("$name.groovy"))
                }
            }
        } == true
    }

    private fun List<Path>.stepCandidates(directory: Path, facts: Map<Path, Fact>): MutableMap<String, Path> {
        val counts = facts.values.flatMap { it.declared?.topLevelNames.orEmpty() }.groupingBy { it }.eachCount()
        return mapNotNull { path ->
            val fact = facts.getValue(path)
            val name = fact.scriptName ?: return@mapNotNull null
            val unique = path.parent == directory && path.fileName.toString() == "$name.groovy" && counts[name] == 1
            val plain = fact.generatedScript && fact.error == null && fact.declared?.redirecting?.isEmpty() == true
            if (unique && plain && STEP_NAME.matches(name)) name to path else null
        }.toMap(LinkedHashMap())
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
            parsed.fact(text) ?: return null
        } finally {
            parsed.compilationUnit.classLoader.close()
        }
        checkCancelled()
        synchronized(this) {
            if (owner.get() === worker) remember(key, fact)
        }
        return fact
    }

    private fun ParseResult.fact(text: String): Fact? {
        if (outcome.isDegraded) return null
        val declared = ast?.classes?.let(DeclaredClasses::of)
        val error = diagnostics.firstOrNull { it.severity == ParserSeverity.ERROR }?.message
        if (declared == null && error == null) return null
        val only = ast?.classes?.singleOrNull()
        val scriptName = only?.takeIf { it.superClass?.name == "groovy.lang.Script" }?.name
        val comments = if (error == null) lineCommentBodies(text) else emptyList()
        return Fact(declared, error?.let(ParseOutcome::truncate), scriptName, only?.isScript == true, comments)
    }

    private fun DeclaredClasses.weight(): Int = packageName.length +
        topLevelNames.sumOf(String::length) + classNames.sumOf(String::length) +
        supertypes.entries.sumOf { (name, types) -> name.length + types.sumOf(String::length) } +
        redirecting.sumOf(String::length)

    private companion object {
        // A single compilation can locate up to 32 sources. Never rely on a stub above that cap.
        const val MAX_DEFERRED_STEPS = 32
        const val MAX_STEP_ROOTS = 12
        val STEP_NAME = Regex("[a-z][a-zA-Z0-9_]*")
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
        const val MAX_FACT_ENTRIES = 1_024
        const val MAX_FACT_WEIGHT = 16_384
    }
}

// Detach only the UTF-16 ranges. Never keep the token index or source text in the fact cache.
private fun ParseResult.lineCommentBodies(text: String): List<IntRange> {
    val tokens = tokenIndex ?: return emptyList()
    if (!tokens.hasCompleteLexicalCoverage || text.length > MAX_SOURCE_CHARS) return emptyList()
    var start = text.indexOf("//")
    if (start < 0) return emptyList()
    val comments = mutableListOf<IntRange>()
    var checks = 0
    while (start >= 0) {
        checks++
        if (checks > MAX_COMMENT_CHECKS) return emptyList()
        val span = tokens.tokenAt(Utf16Offset(start))
        if (span?.context == TokenContext.LineComment && span.start == start) {
            if (span.end > start + 2) comments.add(start + 2 until span.end)
            start = text.indexOf("//", span.end)
        } else {
            start = text.indexOf("//", start + 1)
        }
    }
    return comments
}

// Leave the delimiter and newline in place for the qualified-name scan. Escaped Unicode
// may change token boundaries when NamesInText expands it, so keep the full scan there.
private fun String.withoutCommentBodies(comments: List<IntRange>): String {
    if (comments.isEmpty() || "\\u" in this) return this
    return buildString(length) {
        var from = 0
        for (body in comments) {
            append(this@withoutCommentBodies, from, body.first)
            from = body.last + 1
        }
        append(this@withoutCommentBodies, from, this@withoutCommentBodies.length)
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
    val text = InputStreamReader(input, Charsets.UTF_8.newDecoder()).use { reader ->
        // Bytes bound the initial UTF-16 capacity for valid UTF-8. Keep reading to the actual
        // character limit even if the source grows between the stat and the first read.
        val capacity = minOf(attrs.size(), limit, READ_BUFFER_SIZE.toLong()).coerceAtLeast(1).toInt()
        val result = StringBuilder(capacity)
        val buffer = CharArray(capacity)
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
