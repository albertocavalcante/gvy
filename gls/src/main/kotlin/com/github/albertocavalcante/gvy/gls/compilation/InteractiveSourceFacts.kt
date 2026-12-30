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
internal const val MAX_SOURCE_CHARS = 2_000_000L
private const val MAX_COMMENT_CHECKS = 128
private const val MAX_DEFERRED_STEPS = 32
private const val MAX_STEP_ROOTS = 12
private val STEP_NAME = Regex("[a-z][a-zA-Z0-9_]*")
private val sourceReader = WorkspaceReadBudget(timeoutMillis = 2_000L, permits = 8)

/** A failed conversion can still produce declarations. Only a closed file may use partial facts. */
private class SourceFact(
    val declared: DeclaredClasses?,
    val error: String?,
    val scriptName: String?,
    val generatedScript: Boolean,
    val comments: List<IntRange>,
)

private class Selection(
    val request: ParseRequest,
    val excluded: List<ExcludedSource>,
    val closedDigests: Map<Path, String>,
    val observedPaths: Set<Path>,
    val scriptShaped: Boolean,
)

private class MissingAwareRead(val present: Boolean, val text: String?)

/** Only detached source facts are retained; a worker change discards facts from the previous compiler. */
internal class InteractiveSourceFacts private constructor(
    private val readSource: (Path, Long, () -> Unit) -> String?,
    private val readWithAttrs: ((Path, BasicFileAttributes, Long, () -> Unit) -> String?)?,
) {
    constructor() : this(::readWithin, ::readWithinAttributes)

    /** Test seam for synthetic/unbacked paths: bypasses stat caching and delegates every read to [readSource]. */
    constructor(readSource: (Path, Long, () -> Unit) -> String?) : this(readSource, readWithAttrs = null)

    private class SourceReadUnavailable(cause: Throwable? = null) :
        IOException("Workspace source read unavailable", cause)

    private data class Key(val path: Path, val digest: String)

    private class ObservedSource(
        val path: Path,
        val digest: String,
        val text: String?,
        val cachedStat: CachedSourceStat? = null,
        val preloadedFact: SourceFact? = null,
    )

    private sealed interface ReadOutcome {
        class Loaded(val sources: Map<Path, ObservedSource>) : ReadOutcome
        data object Missing : ReadOutcome
        data object OverBudget : ReadOutcome
    }

    private sealed interface ClosedSourceRead {
        class Ready(val source: ObservedSource, val chars: Int) : ClosedSourceRead
        class Stop(val outcome: ReadOutcome) : ClosedSourceRead
    }

    private class Facts(val values: Map<Path, SourceFact>, val digests: Map<Path, String>)

    private sealed interface SelectionOutcome {
        class Selected(val selection: Selection) : SelectionOutcome
        data object Fallback : SelectionOutcome
        data object OverBudget : SelectionOutcome
    }

    private class NameLookupContext(
        val observed: Map<Path, ObservedSource>,
        val facts: Map<Path, SourceFact>,
        val worker: WorkerSession,
        val checkCancelled: () -> Unit,
    )

    private var owner = WeakReference<WorkerSession>(null)
    private val entries = object : LinkedHashMap<Key, SourceFact>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, SourceFact>): Boolean =
            size > MAX_FACT_ENTRIES
    }
    private val statCache = InteractiveSourceStatCache()

    /** Only a live selection can transfer ownership. A captured parse may finish after that transfer. */
    @Synchronized
    fun captureWorker(manager: WorkerSessionManager): WorkerSession {
        val worker = manager.current()
        if (owner.get() !== worker) {
            entries.clear()
            statCache.clear()
            owner = WeakReference(worker)
        }
        return worker
    }

    /** Reuse the conversion the disk indexer already performed, including syntax failures. */
    fun seed(path: Path, hash: String, worker: WorkerSession, result: ParseResult, text: String) {
        val fact = runSuspendCatching { result.toSourceFact(text) }.getOrNull() ?: return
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
        onBudgetExceeded: ((ParseRequest) -> ParseResult)? = null,
        onSelection: (Map<Path, String>, Set<Path>) -> Unit = { _, _ -> },
    ): ParseResult {
        val sources = request.workspaceSources
        if (request.parseMode != ParseMode.WORKSPACE || sources.isEmpty() || sources.size > MAX_INTERACTIVE_SOURCES) {
            return worker.parse(request)
        }
        val outcome = runSuspendCatching { select(request, worker) }.getOrElse {
            // A wide fallback would just reopen the same stalled path outside the read budget.
            if (it is SourceReadUnavailable) throw it
            SelectionOutcome.Fallback
        }
        return when (outcome) {
            SelectionOutcome.OverBudget -> onBudgetExceeded?.invoke(request) ?: worker.parse(request)
            SelectionOutcome.Fallback -> worker.parse(request)
            is SelectionOutcome.Selected -> parseSelected(outcome.selection, worker, onSelection)
        }
    }

    private fun select(request: ParseRequest, worker: WorkerSession): SelectionOutcome {
        val open = overlays(request.uri, request.content, request.openSources) ?: return SelectionOutcome.Fallback
        val paths = (request.workspaceSources + open.keys).distinct()
        if (paths.size > MAX_INTERACTIVE_SOURCES || paths.size == 1) return SelectionOutcome.Fallback
        val observation = sourceReader.read(request.checkCancelled) { check ->
            runSuspendCatching { observeSources(paths, open, worker, check) }
        } ?: throw SourceReadUnavailable()
        return when (val loaded = observation.getOrElse { throw SourceReadUnavailable(it) }) {
            ReadOutcome.OverBudget -> SelectionOutcome.OverBudget

            ReadOutcome.Missing -> SelectionOutcome.Fallback

            is ReadOutcome.Loaded -> {
                val selection = narrow(request, worker, open, loaded.sources)
                if (selection != null) SelectionOutcome.Selected(selection) else SelectionOutcome.Fallback
            }
        }
    }

    private fun narrow(
        request: ParseRequest,
        worker: WorkerSession,
        open: Map<Path, String>,
        observed: Map<Path, ObservedSource>,
    ): Selection? {
        val resolved = declarations(observed, worker, request.checkCancelled) ?: return null
        val facts = resolved.values
        if (open.keys.any { facts.getValue(it).error != null }) return null
        val declared = facts.mapNotNull { (path, fact) -> fact.declared?.let { path to it } }.toMap()
        val target = UriPathConverter.toPath(request.uri)
        val scriptShaped =
            target != null && facts[target]?.scriptName == target.fileName.toString().substringBeforeLast('.')
        val lookup = scriptShaped && request.supportsStepLookup(target.parent, facts.getValue(target))
        val nameContext = NameLookupContext(observed, facts, worker, request.checkCancelled)
        val references = WorkspaceReferences(
            observed.keys.toList(),
            declared,
            interactive = true,
            trackStepUses = lookup,
            readInteractiveNames = { path ->
                val openText = open[path]
                if (openText != null) {
                    facts[path]?.let { InteractiveNames.extract(openText.withoutCommentBodies(it.comments)) }
                } else {
                    closedInteractiveNames(path, nameContext)
                }
            },
        )
        val needed = open.keys.flatMapTo(HashSet()) { references.neededBy(it) }
        val excluded = references.unreadable.map { path ->
            ExcludedSource(path.toString(), checkNotNull(facts.getValue(path).error))
        }
        val selected = request.copy(
            workspaceSources = request.workspaceSources.filter { it in needed && it !in open },
            excludedSources = request.excludedSources + references.unreadable,
        )
        val closedDigests = resolved.digests.filterKeys { it !in open }
        val inputs = if (lookup) selected.deferCalledSteps(target, facts, references) else selected
        return Selection(inputs, excluded, closedDigests, observed.keys, scriptShaped)
    }

    private fun closedInteractiveNames(path: Path, context: NameLookupContext): InteractiveNames? {
        val fact = context.facts[path] ?: return null
        val source = context.observed[path] ?: return null
        val cached = source.cachedStat
        val reusable = cached?.names?.takeIf { it.comments == fact.comments }?.names
        if (reusable != null) return reusable
        val text = source.text ?: readClosedText(path, readSource, context.checkCancelled)
        return text?.let { content ->
            val matchesDigest = source.text != null || contentHash(content) == source.digest
            val stripped = if (matchesDigest) content.withoutCommentBodies(fact.comments) else content
            val names = InteractiveNames.extract(stripped)
            if (cached != null && matchesDigest) {
                rememberStatNames(path, cached.stamp, CachedInteractiveNames(fact.comments, names), context.worker)
            }
            names
        }
    }

    @Synchronized
    private fun rememberStatNames(
        path: Path,
        stamp: SourceFileStamp,
        cachedNames: CachedInteractiveNames,
        worker: WorkerSession,
    ) {
        if (owner.get() === worker) statCache.rememberNames(path, stamp, cachedNames)
    }

    private fun observeSources(
        paths: List<Path>,
        open: Map<Path, String>,
        worker: WorkerSession,
        checkCancelled: () -> Unit,
    ): ReadOutcome {
        var remaining = MAX_SOURCE_CHARS
        val result = LinkedHashMap<Path, ObservedSource>(paths.size)
        for (path in paths) {
            checkCancelled()
            when (val step = observePath(path, open[path], remaining, worker, checkCancelled)) {
                is ClosedSourceRead.Ready -> {
                    remaining -= step.chars
                    result[path] = step.source
                }

                is ClosedSourceRead.Stop -> return step.outcome
            }
        }
        return ReadOutcome.Loaded(result)
    }

    private fun observePath(
        path: Path,
        openText: String?,
        remaining: Long,
        worker: WorkerSession,
        checkCancelled: () -> Unit,
    ): ClosedSourceRead {
        if (openText != null) {
            return if (openText.length > remaining) {
                ClosedSourceRead.Stop(ReadOutcome.OverBudget)
            } else {
                ClosedSourceRead.Ready(ObservedSource(path, contentHash(openText), openText), openText.length)
            }
        }
        if (readWithAttrs == null) {
            val text = readSource(path, remaining, checkCancelled)
            return when {
                text == null -> ClosedSourceRead.Stop(ReadOutcome.Missing)
                text.length > remaining -> ClosedSourceRead.Stop(ReadOutcome.OverBudget)
                else -> ClosedSourceRead.Ready(ObservedSource(path, contentHash(text), text), text.length)
            }
        }
        val attrs = readRegularFileAttributes(path)
        return if (attrs == null) {
            synchronized(this) { statCache.evict(path) }
            ClosedSourceRead.Stop(ReadOutcome.Missing)
        } else {
            observeRegularFile(path, attrs, remaining, worker, checkCancelled)
        }
    }

    private fun observeRegularFile(
        path: Path,
        attrs: BasicFileAttributes,
        remaining: Long,
        worker: WorkerSession,
        checkCancelled: () -> Unit,
    ): ClosedSourceRead {
        val stamp = SourceFileStamp.of(attrs)
        val hit = lookupStatHit(path, stamp, worker)
        if (hit != null) {
            val (cached, fact) = hit
            return if (cached.sourceChars > remaining) {
                ClosedSourceRead.Stop(ReadOutcome.OverBudget)
            } else {
                ClosedSourceRead.Ready(
                    ObservedSource(path, cached.digest, text = null, cachedStat = cached, preloadedFact = fact),
                    cached.sourceChars,
                )
            }
        }
        val read = readOrMissing(path, attrs, remaining, checkCancelled, checkNotNull(readWithAttrs))
        return when {
            !read.present -> {
                synchronized(this) { statCache.evict(path) }
                ClosedSourceRead.Stop(ReadOutcome.Missing)
            }

            read.text == null || read.text.length > remaining -> ClosedSourceRead.Stop(ReadOutcome.OverBudget)

            else -> {
                val digest = contentHash(read.text)
                val stored = CachedSourceStat(stamp, digest, read.text.length)
                storeStat(path, stored, worker)
                ClosedSourceRead.Ready(ObservedSource(path, digest, read.text, cachedStat = stored), read.text.length)
            }
        }
    }

    @Synchronized
    private fun lookupStatHit(
        path: Path,
        stamp: SourceFileStamp,
        worker: WorkerSession,
    ): Pair<CachedSourceStat, SourceFact?>? {
        if (owner.get() !== worker) return null
        val cached = statCache.get(path, stamp) ?: return null
        return cached to entries[Key(path, cached.digest)]
    }

    @Synchronized
    private fun storeStat(path: Path, entry: CachedSourceStat, worker: WorkerSession) {
        if (owner.get() === worker) statCache.put(path, entry)
    }

    private fun declarations(
        observed: Map<Path, ObservedSource>,
        worker: WorkerSession,
        checkCancelled: () -> Unit,
    ): Facts? {
        val keys = observed.values.map { Key(it.path, it.digest) }
        val cached = synchronized(this) {
            if (owner.get() === worker) {
                keys.associateWith { key -> observed[key.path]?.preloadedFact ?: entries[key] }
            } else {
                null
            }
        }
        if (cached == null || cached.values.count { it == null } > MAX_FRESH_CONVERSIONS) return null
        val facts = keys.associate { key ->
            checkCancelled()
            val fact = cached[key] ?: convertObserved(key, observed.getValue(key.path), worker, checkCancelled)
                ?: return null
            key.path to fact
        }
        return Facts(facts, keys.associate { it.path to it.digest })
    }

    private fun remember(key: Key, fact: SourceFact) {
        if ((fact.declared?.weight() ?: 0) <= MAX_FACT_WEIGHT) entries[key] = fact
    }

    private fun convertObserved(
        key: Key,
        source: ObservedSource,
        worker: WorkerSession,
        checkCancelled: () -> Unit,
    ): SourceFact? {
        val text = source.text
            ?: readClosedText(key.path, readSource, checkCancelled)?.takeIf { contentHash(it) == key.digest }
            ?: return null
        val parsed = worker.parse(ParseRequest(uri = key.path.toUri(), content = text, checkCancelled = checkCancelled))
        val fact = try {
            parsed.toSourceFact(text)
        } finally {
            parsed.compilationUnit.classLoader.close()
        } ?: return null
        checkCancelled()
        synchronized(this) {
            if (owner.get() === worker) remember(key, fact)
        }
        return fact
    }

    internal companion object {
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
        const val MAX_FACT_ENTRIES = 1_024
        const val MAX_FACT_WEIGHT = 16_384

        /** Test seam that keeps the stat cache active while observing actual disk reads via [readSource]. */
        fun withReaderForTest(readSource: (Path, Long, () -> Unit) -> String?): InteractiveSourceFacts =
            InteractiveSourceFacts(readSource) { path, _, limit, check -> readSource(path, limit, check) }
    }
}

private fun parseSelected(
    selected: Selection,
    worker: WorkerSession,
    onSelection: (Map<Path, String>, Set<Path>) -> Unit,
): ParseResult {
    if (selected.scriptShaped) onSelection(selected.closedDigests, selected.observedPaths)
    val result = worker.parse(selected.request)
    return if (selected.excluded.isEmpty()) {
        result
    } else {
        val resultOutcome = result.outcome
        result.copy(outcome = resultOutcome.copy(excludedSources = selected.excluded + resultOutcome.excludedSources))
    }
}

private fun readClosedText(
    path: Path,
    readSource: (Path, Long, () -> Unit) -> String?,
    checkCancelled: () -> Unit,
): String? = sourceReader.read(checkCancelled) { check ->
    runSuspendCatching { readSource(path, MAX_SOURCE_CHARS, check) }.getOrNull()
}

private fun readOrMissing(
    path: Path,
    attrs: BasicFileAttributes,
    remaining: Long,
    checkCancelled: () -> Unit,
    reader: (Path, BasicFileAttributes, Long, () -> Unit) -> String?,
): MissingAwareRead = try {
    MissingAwareRead(present = true, text = reader(path, attrs, remaining, checkCancelled))
} catch (_: NoSuchFileException) {
    MissingAwareRead(present = false, text = null)
}

/**
 * Jenkins dispatches step calls through vars. Keep the whole
 * dependency closure and freshness proof, but let the compiler request the script itself on demand.
 * In particular a value use, import, type, constructor or possible redirect keeps the input eager.
 */
private fun ParseRequest.deferCalledSteps(
    target: Path,
    facts: Map<Path, SourceFact>,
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
private fun ParseRequest.supportsStepLookup(directory: Path?, target: SourceFact): Boolean =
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

private fun List<Path>.stepCandidates(directory: Path, facts: Map<Path, SourceFact>): MutableMap<String, Path> {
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

private fun ParseResult.toSourceFact(text: String): SourceFact? {
    if (outcome.isDegraded) return null
    val declared = ast?.classes?.let(DeclaredClasses::of)
    val error = diagnostics.firstOrNull { it.severity == ParserSeverity.ERROR }?.message
    if (declared == null && error == null) return null
    val only = ast?.classes?.singleOrNull()
    val scriptName = only?.takeIf { it.superClass?.name == "groovy.lang.Script" }?.name
    val comments = if (error == null) lineCommentBodies(text) else emptyList()
    return SourceFact(declared, error?.let(ParseOutcome::truncate), scriptName, only?.isScript == true, comments)
}

private fun DeclaredClasses.weight(): Int = packageName.length +
    topLevelNames.sumOf(String::length) + classNames.sumOf(String::length) +
    supertypes.entries.sumOf { (name, types) -> name.length + types.sumOf(String::length) } +
    redirecting.sumOf(String::length)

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
    val attrs = readRegularFileAttributes(path) ?: return null
    return readWithinAttributes(path, attrs, limit, checkCancelled)
}

internal fun sameRegularFile(path: Path, original: BasicFileAttributes): Boolean {
    val current = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    val identity = current.isRegularFile && current.fileKey() == original.fileKey()
    return identity && current.size() == original.size() && current.lastModifiedTime() == original.lastModifiedTime()
}
