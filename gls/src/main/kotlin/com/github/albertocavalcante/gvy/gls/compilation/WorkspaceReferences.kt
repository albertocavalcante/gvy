// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.semantics.native.DeclaredClasses
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText

/**
 * Which workspace files each file has to be compiled with (#1571).
 *
 * A file needs those declaring a class it may refer to, those they need in turn, and the few that matter without being
 * named. The compiler gets the whole set at once, as it got the whole workspace before: a set that grows while it
 * compiles would show the missing libraries of each new file one round later, and rounds are limited.
 *
 * References are found by name in the text, not by resolving them. That may add a file for nothing, for a name in a
 * comment say, but it does not leave out one that is used: a class cannot be used without its name, or the name of a
 * class that inherits or encloses it, appearing in the file or in one it needs.
 */
internal class WorkspaceReferences(
    private val sources: List<Path>,
    private val declared: Map<Path, DeclaredClasses>,
    private val read: (Path) -> String = Path::readText,
) {
    private val declaring: Map<String, List<Path>> = declared.entries
        // A script's class is named after its file, and not every list of classes includes it.
        .flatMap { (source, classes) -> (classes.topLevelNames + source.nameWithoutExtension).map { it to source } }
        .groupBy({ it.first }, { it.second })
    private val neededByAll = declared.filterValues { it.neededByAll }.keys
    private val direct = ConcurrentHashMap<Path, Set<Path>>()

    /** Files whose classes are unknown because they do not parse. */
    val unreadable: Set<Path> = sources.filterNotTo(LinkedHashSet()) { it in declared }

    /** The other files [source] has to be compiled with, in workspace order. */
    fun neededBy(source: Path): List<Path> {
        val reached = LinkedHashSet(neededByAll)
        reached.add(source)
        val pending = ArrayDeque(reached)
        while (pending.isNotEmpty()) {
            directlyNeededBy(pending.removeFirst()).filterTo(pending, reached::add)
        }
        return sources.filter { it != source && it in reached }
    }

    private fun directlyNeededBy(source: Path): Set<Path> = direct.computeIfAbsent(source) {
        // A file deleted meanwhile refers to nothing; its own compile reports that it is gone.
        val names = runCatching { read(source) }.getOrNull()?.let(::NamesInText) ?: return@computeIfAbsent emptySet()
        val ownPackage = declared[source]?.packageName.orEmpty()
        names.simple.flatMap { declaring[it].orEmpty() }.filterTo(HashSet()) { target ->
            val targetPackage = declared.getValue(target).packageName
            targetPackage.isEmpty() || targetPackage == ownPackage || targetPackage in names.qualifiers
        }
    }
}

/** The names in a source [text] that could refer to a class of another file. */
internal class NamesInText(text: String) {
    /** Every identifier, except lower-case ones that are only called: `build(...)`, `sh script: '...'`. */
    val simple: Set<String> = buildSet {
        IDENTIFIER.findAll(text).forEach { match ->
            val name = match.groupValues[1]
            if (name.first().isLowerCase() && match.groupValues[2].isNotEmpty()) return@forEach
            add(name)
            // "$Foo" in a string is the class Foo, while Foo$Bar can be one class name.
            if ('$' in name) addAll(name.split('$').filter(String::isNotEmpty))
        }
        CREATED.findAll(text).forEach { addAll(it.groupValues[1].split('.')) }
    }

    /**
     * Every prefix of a dotted name, so `a.b` for `import a.b.C` or `import a.b.*`, except in the file's own package
     * declaration.
     */
    val qualifiers: Set<String> = DOTTED.findAll(PACKAGE.replaceFirst(text, "")).map { it.value }.toSet()
        .flatMapTo(HashSet()) { dotted ->
            dotted.indices.filter { dotted[it] == '.' }.map { dotted.substring(0, it) }
        }

    private companion object {
        const val NAME = """[\p{L}_$][\p{L}\p{N}_$]*"""

        /** A name; the second group is what shows that it is called: `(`, or a named argument. */
        val IDENTIFIER = Regex("""(?<![\p{L}\p{N}_$])($NAME)(?=([ \t]*\(|[ \t]+$NAME\s*:)?)""")

        /** `new a.b.foo(...)` and `@foo(...)` name a class although they look like calls. */
        val CREATED = Regex("""(?:\bnew\s+|@)($NAME(?:\.$NAME)*)""")
        val DOTTED = Regex("""$NAME(?:\.$NAME)*(?:\.\*)?""")
        val PACKAGE = Regex("""(?m)^\s*package\s+[^\r\n;]+""")
    }
}
