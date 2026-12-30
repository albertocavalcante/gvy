// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.gls.utils.runSuspendCatching
import com.github.albertocavalcante.gvy.semantics.native.DeclaredClasses
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText

private val logger = KotlinLogging.logger {}

// Sorting wins only for very sparse closures. Avoid an extra map entirely for small workspaces.
private const val SOURCES_PER_SPARSE_MEMBER = 128

/** Pre-extracted identifier sets for an interactive source, split into non-call and call-only lowercase names. */
internal class InteractiveNames(val nonCall: Set<String>, val calledOnly: Set<String>) {
    val weight: Int get() = nonCall.sumOf(String::length) + calledOnly.sumOf(String::length)

    companion object {
        fun extract(source: String): InteractiveNames {
            val calls = HashSet<String>()
            val nonCall = NamesInText(source, includeCalledNames = false, skippedCalls = calls).simple
            return InteractiveNames(nonCall, calls)
        }
    }
}

/**
 * Which workspace files each file has to be compiled with (#1571).
 *
 * A file needs those declaring a class it may refer to, those they need in turn, and those that may redirect its calls
 * without being named (see [Redirections]). The compiler gets the whole set at once, as it got the whole workspace
 * before: a set that grows while it compiles would show the missing libraries of each new file one round later, and
 * rounds are limited.
 *
 * References are found by name in the text, not by resolving them. That may add a file for nothing, for a name in a
 * comment say. It relies on a class not being usable without its name, or the name of a class that inherits or encloses
 * it, appearing in the file or in one it needs.
 */
internal class WorkspaceReferences(
    private val sources: List<Path>,
    private val declared: Map<Path, DeclaredClasses>,
    private val interactive: Boolean = false,
    private val trackStepUses: Boolean = false,
    private val read: (Path) -> String = Path::readText,
    private val readInteractiveNames: ((Path) -> InteractiveNames?)? = null,
) {
    init {
        require(!trackStepUses || interactive) { "Step tracking requires interactive workspace references" }
    }

    /** What the text of a file says: the files it needs, and the types it uses that a [Redirections] is about. */
    private class Links(val files: Set<Path>, val redirected: Set<String>, val namesOutsideCalls: Set<String>? = null)

    /** Interactive workspace names that must stay eager. A failed read cannot justify deferral. */
    fun namesOutsideCalls(source: Path): Set<String>? = linksOf(source).namesOutsideCalls

    private val declaring: Map<String, List<Path>> = declared.entries
        // A script's class is named after its file, and not every list of classes includes it.
        .flatMap { (source, classes) -> (classes.topLevelNames + source.nameWithoutExtension).map { it to source } }
        .groupBy({ it.first }, { it.second })
    private val redirectors = redirectingSubtypes(declared)
    private val redirections = if (interactive) null else Redirections(declared, redirectors)
    private val links = ConcurrentHashMap<Path, Links>()

    // Reuse workspace order across all queries on this snapshot. A duplicate needs the original scan
    // so that both occurrences are emitted, even when the dependency graph reaches the path just once.
    private val ordinals = sources.takeIf { it.size >= SOURCES_PER_SPARSE_MEMBER }
        ?.withIndex()?.associate { it.value to it.index }?.takeIf { it.size == sources.size }

    /** Files whose classes are unknown because they do not parse. */
    val unreadable: Set<Path> = sources.filterNotTo(LinkedHashSet()) { it in declared }

    /** The other files [source] has to be compiled with, in workspace order. */
    fun neededBy(source: Path): List<Path> {
        val reached = linkedSetOf(source)
        addNeeded(reached, from = listOf(source))
        val redirecting = if (redirections == null) {
            // Interactive lookups may involve supertypes from libraries outside the workspace.
            redirectors.keys
        } else {
            val used = reached.flatMapTo(HashSet()) { linksOf(it).redirected } + ownClasses(source)
            redirections.of(used)
        }
        addNeeded(reached, from = redirecting.filter(reached::add))
        reached.remove(source)
        if (reached.isEmpty()) return emptyList()
        val order = ordinals
        return if (order != null && reached.size <= sources.size / SOURCES_PER_SPARSE_MEMBER) {
            reached.filter(order::containsKey).sortedBy(order::getValue)
        } else {
            sources.filter(reached::contains)
        }
    }

    private fun addNeeded(reached: MutableSet<Path>, from: Collection<Path>) {
        val pending = ArrayDeque(from)
        while (pending.isNotEmpty()) linksOf(pending.removeFirst()).files.filterTo(pending, reached::add)
    }

    /** The type of `this` in [source] is one of its own classes, whether or not the text names it again. */
    private fun ownClasses(source: Path): Set<String> =
        declared[source]?.classNames.orEmpty() + source.nameWithoutExtension

    private fun linksOf(source: Path): Links = links.computeIfAbsent(source) {
        if (interactive && readInteractiveNames != null) {
            return@computeIfAbsent interactiveLinksOf(source, readInteractiveNames)
        }
        val calls = if (trackStepUses) HashSet<String>() else null
        val names = runSuspendCatching {
            read(source)
        }.map {
            NamesInText(it, includeCalledNames = interactive && calls == null, skippedCalls = calls)
        }.getOrElse { error ->
            // A file deleted meanwhile refers to nothing; its own compile reports that it is gone.
            logger.warn(error) { "Cannot read what $source refers to" }
            return@computeIfAbsent Links(emptySet(), emptySet())
        }
        // A file that is not one of the workspace's sources is not in the declarations.
        val ownPackage = declared[source]?.packageName ?: names.packageName
        val files = names.simple.flatMap { declaring[it].orEmpty() }.filterTo(HashSet()) { target ->
            // Strategy-provided imports need not appear in the text. Let Groovy resolve all namesakes.
            if (interactive) return@filterTo true
            val targetPackage = declared.getValue(target).packageName
            targetPackage.isEmpty() || targetPackage == ownPackage || targetPackage in names.qualifiers ||
                targetPackage in DeclaredClasses.DEFAULT_PACKAGES
        }
        val types = redirections?.types.orEmpty()
        // Retain only names with a workspace declaration, never the full identifier set.
        val eager = if (calls == null) null else names.simple.filterTo(HashSet(), declaring::containsKey)
        calls?.forEach { files.addAll(declaring[it].orEmpty()) }
        Links(files, if (types.isEmpty()) emptySet() else names.types intersect types, eager)
    }

    private fun interactiveLinksOf(source: Path, provider: (Path) -> InteractiveNames?): Links {
        val extracted = runSuspendCatching { provider(source) }.getOrElse { error ->
            // A file deleted meanwhile refers to nothing; its own compile reports that it is gone.
            logger.warn(error) { "Cannot read what $source refers to" }
            null
        } ?: return Links(emptySet(), emptySet())
        val files = HashSet<Path>()
        extracted.nonCall.forEach { files.addAll(declaring[it].orEmpty()) }
        extracted.calledOnly.forEach { files.addAll(declaring[it].orEmpty()) }
        val eager = if (trackStepUses) extracted.nonCall.filterTo(HashSet(), declaring::containsKey) else null
        return Links(files, emptySet(), eager)
    }
}

/**
 * A class can inherit `each` from a base and introduce an unrelated interface such as Iterable.
 * Follow workspace inheritance down from every possible provider. An inherited method only
 * introduces a new redirect where two parent paths meet. With a single parent, the parent
 * already accounts for every redirect on that path. Extra star import candidates are safe.
 *
 * Like [Redirections], keep namesakes together. Visit each name once even for cycles and diamonds.
 */
private fun redirectingSubtypes(declared: Map<Path, DeclaredClasses>): Map<Path, Set<String>> {
    val providers = declared.values.flatMapTo(HashSet()) { it.redirecting }
    if (providers.isEmpty()) return emptyMap()

    val children = HashMap<String, MutableSet<String>>()
    for (classes in declared.values) {
        for ((child, parents) in classes.supertypes) {
            for (parent in parents) {
                children.getOrPut(DeclaredClasses.simpleName(parent)) { HashSet() }.add(child)
            }
        }
    }
    val pending = ArrayDeque(providers)
    while (pending.isNotEmpty()) {
        children[pending.removeFirst()]?.filterTo(pending, providers::add)
    }
    return buildMap {
        for ((source, classes) in declared) {
            val redirects = classes.supertypes.filter { (name, parents) ->
                name in classes.redirecting || (parents.size > 1 && name in providers)
            }.keys
            if (redirects.isNotEmpty()) put(source, redirects)
        }
    }
}

/**
 * The files declaring a class that may run the closure of `box.each { ping() }` in its own way, by the types `box` may
 * be declared with: the class's supertypes, in the workspace and in the JDK, through any number of steps.
 *
 * Types are compared by simple name, so two of the same name count as one. What a library class extends is not known,
 * so a class extending one is not found for, say, a `List` that the library class implements.
 */
private class Redirections(declared: Map<Path, DeclaredClasses>, redirectors: Map<Path, Set<String>>) {
    private val supertypes: Map<String, Set<String>> = declared.values.flatMap { it.supertypes.entries }
        .groupBy({ it.key }, { it.value }).mapValues { (_, names) -> names.flatMapTo(HashSet()) { it } }
    private val files: Map<String, Set<Path>> = redirectors.entries
        .flatMap { (source, classes) -> classes.flatMap(::allSupertypes).map { it to source } }
        .groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }

    /** The simple names of all types with such a subclass. */
    val types: Set<String> get() = files.keys

    init {
        if (files.isNotEmpty()) {
            val count = files.values.flatMapTo(HashSet()) { it }.size
            logger.debug {
                "$count files may redirect calls made on ${types.size} types; they join the compiles using one"
            }
        }
    }

    /** The files that may redirect a call made on one of [used]. */
    fun of(used: Set<String>): Set<Path> = used.flatMapTo(LinkedHashSet()) { files[it].orEmpty() }

    private fun allSupertypes(name: String): Set<String> {
        val found = HashSet<String>()
        val pending = ArrayDeque(listOf(name))
        while (pending.isNotEmpty()) {
            supertypes[pending.removeFirst()].orEmpty().forEach { supertype ->
                val simple = DeclaredClasses.simpleName(supertype)
                if (found.add(simple)) pending.add(simple)
                found += jdkSupertypes(supertype)
            }
        }
        return found
    }

    /** The JDK types a value of the JDK type [name] also has, by simple name; none when it is no such type. */
    private fun jdkSupertypes(name: String): Set<String> {
        val candidates = when {
            '.' in name -> listOf(name)
            name in DEFAULT_MATH_CLASSES -> listOf("java.math.$name")
            else -> DeclaredClasses.DEFAULT_PACKAGES.map { "$it.$name" }
        }
        val start = candidates.firstNotNullOfOrNull(::jdkType) ?: return emptySet()
        return generateSequence(listOf(start)) { types ->
            types.flatMap { listOfNotNull(it.superclass) + it.interfaces }.ifEmpty { null }
        }.flatten().filter { it != Any::class.java }.mapTo(HashSet()) { it.simpleName }
    }

    private fun jdkType(name: String): Class<*>? = try {
        Class.forName(name, false, ClassLoader.getPlatformClassLoader())
    } catch (_: ClassNotFoundException) {
        null
    }

    private companion object {
        /** The classes Groovy imports by themselves; the rest of their package needs an import. */
        val DEFAULT_MATH_CLASSES = setOf("BigDecimal", "BigInteger")
    }
}

/** The names in a source text that could refer to a class of another file. */
internal class NamesInText(
    source: String,
    includeCalledNames: Boolean = false,
    skippedCalls: MutableSet<String>? = null,
) {
    private val text = ESCAPE.replace(source) { it.groupValues[1].toInt(HEX).toChar().toString() }

    /** By default skip lower-case identifiers that are only called: `build(...)`, `sh script: '...'`. */
    val simple: Set<String> = simpleNames(text, includeCalledNames, skippedCalls)

    /** [simple] without the names that only appear as a supertype or as the class being declared. */
    val types: Set<String> by lazy { simpleNames(HEADER.replace(text, " ")) }

    /** The package the text declares, empty for none. */
    val packageName: String = PACKAGE.find(text)?.groupValues?.get(1).orEmpty().compact()

    /**
     * Every prefix of a dotted name, so `a.b` for `import a.b.C` or `import a.b.*`, except in the file's own package
     * declaration.
     */
    val qualifiers: Set<String> by lazy {
        DOTTED.findAll(PACKAGE.replaceFirst(text, "")).map { it.value.compact() }.toSet()
            // "$a.b.C" in a string starts with the package a, not with one named $a.
            .flatMap {
                listOf(it, it.substringBefore('.').substringAfterLast('$') + it.substring(it.indexOfOrEnd('.')))
            }
            .flatMapTo(HashSet()) { dotted ->
                dotted.indices.filter { dotted[it] == '.' }.map { dotted.substring(0, it) }
            }
    }

    private companion object {
        const val HEX = 16
        const val NAME = """\p{javaJavaIdentifierStart}\p{javaJavaIdentifierPart}*+"""

        /** Space and comments. One with a quote in it may start inside a string, so it does not count. */
        const val GAP = """(?:\s++|/\*[^'"]*?\*/|//[^'"\n]*+(?=\n))"""

        /** Names joined by dots; a chain may be split over lines, `a.b` newline `.C.run()`. */
        const val QUALIFIED = """$NAME(?:$GAP*+\.$GAP*+$NAME)*+"""
        const val SUPERTYPE = """$QUALIFIED(?:<[^<>{}]*+>)?"""
        val GAPS = Regex("$GAP+")
        val ESCAPE = Regex("""\\u+([0-9a-fA-F]{4})""")

        /** A name; the second group is what shows that it is called: `(`, or a named argument. */
        val IDENTIFIER = Regex("""(?<!\p{javaJavaIdentifierPart})($NAME)(?=([ \t]*\(|[ \t]+$NAME\s*:)?)""")

        /** `new a.b.foo(...)`, `@foo(...)` and `for (foo f : list)` name a class although they look like calls. */
        val CREATED = Regex("""(?:\bnew$GAP+|@$GAP*+|\bfor$GAP*+\($GAP*+(?:final$GAP+)?)($QUALIFIED)""")
        val DOTTED = Regex("""$QUALIFIED(?:\s*\.\s*\*)?""")
        val PACKAGE = Regex("""(?m)^\s*package\s+($QUALIFIED)""")

        /** `class A`, and `extends B<C>` or `implements B, C`, but not a `Foo.class` or a comment ending in `class`. */
        val HEADER = Regex(
            """(?<![.\w])(?:(?:class|interface|trait|enum)[ \t]+$NAME|""" +
                """(?:extends|implements)[ \t]+$SUPERTYPE(?:\s*,\s*$SUPERTYPE)*)""",
        )

        fun String.compact(): String = replace(GAPS, "")

        fun String.indexOfOrEnd(char: Char): Int = indexOf(char).let { if (it < 0) length else it }

        fun simpleNames(
            text: String,
            includeCalledNames: Boolean = false,
            skippedCalls: MutableSet<String>? = null,
        ): Set<String> = buildSet {
            // Reuse one matcher per scan. Group 2 always consumes a call suffix when present.
            val identifiers = IDENTIFIER.toPattern().matcher(text)
            while (identifiers.find()) {
                val name = identifiers.group(1)
                val called = !includeCalledNames && name.first().isLowerCase() && identifiers.start(2) != -1
                val names = if (called) skippedCalls ?: continue else this
                names.add(name)
                // "$Foo" in a string is the class Foo, while Foo$Bar can be one class name.
                if ('$' in name) names.addAll(name.split('$').filter(String::isNotEmpty))
            }
            CREATED.findAll(text).forEach { addAll(it.groupValues[1].compact().split('.')) }
        }
    }
}
