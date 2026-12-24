// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.syntax

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeatures
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersion
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFindingKind
import com.github.albertocavalcante.groovyparser.test.ParserTestFixture
import com.github.albertocavalcante.nativeapi.ParseResult
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readLines
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Keeps the compiler-free feature table equal to what the real compilers do.
 *
 * The oracle (`tools/groovy_oracle`) compiled every file of `tests/corpus/groovy-syntax/` on Groovy 2.4, 2.5, 3.0,
 * 4.0, 5.0 and 6.0 and recorded the result in each case's `case.toml`. This test reads those recorded values, not the
 * compilers, so it runs anywhere the corpus is checked out. It fails when
 *
 * - a table feature has no corpus case, or its `compilesSince` or `meaningSince` differs from a case's;
 * - the checker finds no use of a table feature in a case's source, or reports the wrong kind (error or warning)
 *   at a target;
 * - a case that Groovy 4.0.33 can parse and that tells the versions apart has no table feature and is not listed
 *   in [NOT_DETECTED] with a reason;
 * - the set of cases that Groovy 4.0.33 cannot parse is not exactly [NOT_PARSEABLE].
 */
class VersionSyntaxOracleAgreementTest {
    private val fixture = ParserTestFixture()
    private val corpus: List<CorpusFeature> = loadCorpus(corpusRoot())

    @TestFactory
    fun `each table feature agrees with its corpus case`(): List<DynamicTest> =
        GroovySyntaxFeatures.all.map { feature ->
            DynamicTest.dynamicTest(feature.id) {
                val entry = corpus.firstOrNull { it.id == feature.id }
                    ?: fail("The table lists '${feature.id}' but the corpus has no such case")
                entry.files.forEach { file ->
                    val where = "${feature.id}/${file.name}"
                    assertEquals(file.compilesSince, feature.compilesSince, "$where compilesSince")
                    assertEquals(file.meaningSince, feature.meaningSince, "$where meaningSince")
                    assertEquals(file.meaningDiffers, feature.meaningDiffersReason != null, "$where meaning_differs")
                }
            }
        }

    @TestFactory
    fun `the checker reports each table feature with the kind the oracle implies`(): List<DynamicTest> {
        val files = GroovySyntaxFeatures.all.flatMap { feature ->
            corpus.filter { it.id == feature.id }.flatMap { entry -> entry.files.map { feature.id to it } }
        }
        return files.map { (featureId, file) ->
            DynamicTest.dynamicTest("$featureId/${file.name}") {
                val result = parse(file)
                assertTrue(result.isSuccessful, "Groovy 4.0.33 must parse $featureId/${file.name}")
                val module = assertNotNull(result.ast)
                TARGETS.forEach { target ->
                    val kinds = VersionSyntaxChecker.check(module, file.source, target)
                        .filter { it.featureId == featureId }
                        .map { it.kind }
                        .toSet()
                    assertEquals(setOfNotNull(file.expectedKind(target)), kinds, "target $target")
                }
            }
        }
    }

    @Test
    fun `every case with a later meaning that Groovy 4 parses is in the table or not detected`() {
        val missing = corpus.filter { entry ->
            GroovySyntaxFeatures.find(entry.id) == null && entry.id !in NOT_DETECTED &&
                entry.files.any { it.hasLaterMeaning } && entry.files.all { parses(it) }
        }.map { it.id }

        assertEquals(emptyList(), missing, "Add these to the table, or to NOT_DETECTED with a reason")
    }

    @Test
    fun `the not detected list names only cases with a later meaning`() {
        NOT_DETECTED.forEach { (id, reason) ->
            val entry = corpus.firstOrNull { it.id == id } ?: fail("NOT_DETECTED lists unknown case '$id'")
            assertTrue(reason.isNotBlank(), id)
            assertEquals(null, GroovySyntaxFeatures.find(id), "'$id' is in the table and the list")
            assertTrue(entry.files.any { it.hasLaterMeaning }, "'$id' has no later meaning on 2.4 to 4.0")
        }
    }

    @Test
    fun `the cases Groovy 4_0_33 cannot parse are exactly the later syntax`() {
        val unparseable = corpus.filter { entry -> entry.files.any { !parses(it) } }.map { it.id }.toSet()

        assertEquals(NOT_PARSEABLE, unparseable)
        NOT_PARSEABLE.forEach { id ->
            val files = corpus.first { it.id == id }.files
            assertTrue(files.all { it.meaningSince != null && it.meaningSince >= GroovySyntaxVersion.V5_0 }, id)
        }
        NOT_PARSEABLE.forEach {
            assertEquals(null, GroovySyntaxFeatures.find(it), "'$it' cannot be in the table: no 4.0 AST to read")
        }
    }

    private val parseCache = HashMap<String, ParseResult>()

    /** Each corpus source is parsed once per test method or factory, so a failed parse logs once there. */
    private fun parse(file: CorpusFile): ParseResult = parseCache.getOrPut(file.source) { fixture.parse(file.source) }

    private fun parses(file: CorpusFile): Boolean = parse(file).isSuccessful

    /** One corpus case: a feature id and the files the oracle compiled. */
    private data class CorpusFeature(val id: String, val files: List<CorpusFile>)

    /** A source file of a case and the oracle's verdict, as recorded in `case.toml`. */
    private data class CorpusFile(
        val name: String,
        val source: String,
        val compilesSince: GroovySyntaxVersion?,
        val meaningSince: GroovySyntaxVersion?,
        val meaningDiffers: Boolean,
    ) {
        /** The construct gets its meaning after 2.4, so some target in 2.4 to 4.0 can be warned or blocked. */
        val hasLaterMeaning: Boolean get() = meaningSince != null && meaningSince > GroovySyntaxVersion.V2_4

        /** The finding a project on [target] should get, derived from the oracle's values and not from the table. */
        fun expectedKind(target: GroovySyntaxVersion): VersionSyntaxFindingKind? = when {
            compilesSince != null && target < compilesSince -> VersionSyntaxFindingKind.UNSUPPORTED
            meaningSince != null && target < meaningSince -> VersionSyntaxFindingKind.MEANING_DIFFERS
            else -> null
        }
    }

    companion object {
        private const val SUITE = "tests/corpus/groovy-syntax"

        private val TARGETS = listOf(
            GroovySyntaxVersion.V2_4,
            GroovySyntaxVersion(2, 5),
            GroovySyntaxVersion.V3_0,
            GroovySyntaxVersion.V4_0,
        )

        /**
         * Cases with a later meaning that Groovy 4.0.33 parses and the checker does not detect, each with the reason.
         * Adding a case here is a decision to leave an error undetected; give the reason a reader can check.
         */
        private val NOT_DETECTED: Map<String, String> = mapOf(
            "async-await" to "Groovy 4 parses `async`/`await` as ordinary names and calls, with the same tree as any " +
                "method call; the keywords exist only from 6.0.",
            "defer" to "Groovy 4 parses `defer { }` as a call to a method named defer with a closure; the statement " +
                "exists only from 6.0.",
            "val-declaration" to "Groovy 4 reads `val x = 1` as a declaration of type `val`, the same tree as any " +
                "type name; only 6.0 gives `val` a meaning, so the AST and tokens cannot tell the cases apart.",
        )

        /**
         * Cases of 5.0 and 6.0 syntax. Groovy 4.0.33 rejects the source, so there is no AST to read and the checker
         * is never run on it (gvy gives such a file a syntax error before it reaches the checker).
         */
        private val NOT_PARSEABLE: Set<String> = setOf(
            "array-multi-dimensional",
            "destructuring-map",
            "destructuring-rest-head",
            "destructuring-rest-tail",
            "for-await",
            "for-loop-index",
            "implication-operator",
            "import-module",
            "instanceof-pattern",
            "interface-private-method",
            "underscore-placeholder",
            "yield-return",
        )

        /** The checkout root: the nearest parent of the working directory that holds the corpus. */
        private fun corpusRoot(): Path {
            var dir: Path? = Path.of("").toAbsolutePath()
            while (dir != null) {
                if (dir.resolve("$SUITE/suite.toml").exists()) return dir.resolve(SUITE)
                dir = dir.parent
            }
            fail(
                "$SUITE/suite.toml is not above ${Path.of("").toAbsolutePath()}. Gradle runs tests in the module " +
                    "directory and Bazel in the runfiles root; the Bazel target must list the corpus as data.",
            )
        }

        private fun loadCorpus(root: Path): List<CorpusFeature> = root.listDirectoryEntries()
            .filter { it.isDirectory() && it.resolve("case.toml").exists() }
            .sortedBy { it.name }
            .map { dir ->
                val files = parseFiles(dir.resolve("case.toml").readLines().map { it.trim() })
                    .map { toml -> toCorpusFile(dir, toml) }
                assertTrue(files.isNotEmpty(), "${dir.name}/case.toml lists no files")
                val onDisk = dir.listDirectoryEntries("*.groovy").map { it.name }.toSet()
                assertEquals(onDisk, files.map { it.name }.toSet(), "${dir.name}: case.toml files vs *.groovy")
                CorpusFeature(dir.name, files)
            }

        private fun toCorpusFile(dir: Path, toml: Map<String, String>): CorpusFile {
            val name = toml.getValue("name")
            return CorpusFile(
                name = name,
                source = Files.readString(dir.resolve(name)),
                compilesSince = version(toml.getValue("compiles_since")),
                meaningSince = version(toml.getValue("meaning_since")),
                meaningDiffers = "meaning_differs" in toml,
            )
        }

        private fun version(text: String): GroovySyntaxVersion? =
            if (text == "none") null else GroovySyntaxVersion.parse(text)

        private val FILE_HEADER = Regex("""^\[file\."([^"]+)"]$""")
        private val STRING_OR_BOOLEAN = Regex("""^([a-z_]+) = (?:"(.*)"|(true|false))$""")

        /**
         * Reads the `key = "value"` lines under each `[file."name"]` header of a `case.toml`. Sub-tables such as
         * `[file."name".expect]` end the section. This is not a TOML parser: it knows only the corpus's layout.
         */
        private fun parseFiles(lines: List<String>): List<Map<String, String>> {
            val files = mutableListOf<MutableMap<String, String>>()
            var current: MutableMap<String, String>? = null
            lines.forEach { line ->
                val header = FILE_HEADER.matchEntire(line)
                when {
                    header != null -> {
                        current = mutableMapOf("name" to header.groupValues[1]).also { files += it }
                    }
                    line.startsWith("[file.") && !line.contains(".expect]") ->
                        fail("Unrecognised file header in case.toml: $line")
                    line.startsWith("[") -> current = null
                    else -> STRING_OR_BOOLEAN.matchEntire(line)?.let {
                        current?.set(it.groupValues[1], it.groupValues[2].ifEmpty { it.groupValues[3] })
                    }
                }
            }
            return files
        }
    }
}
