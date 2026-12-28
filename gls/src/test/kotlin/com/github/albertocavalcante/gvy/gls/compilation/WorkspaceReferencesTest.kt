// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.gvy.semantics.native.DeclaredClasses
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Finding, from its text, the files a source has to be compiled with (#1571). */
class WorkspaceReferencesTest {
    private val texts = LinkedHashMap<Path, String>()
    private val declared = LinkedHashMap<Path, DeclaredClasses>()

    @ParameterizedTest
    @ValueSource(
        strings = [
            "import util.deep.Tool\nclass Uses extends Tool { }",
            "import util.deep.*\nclass Uses extends Tool { }",
            "import util.deep.Tool as T\nclass Uses extends T { }",
            "import static util.deep.Tool.*\nuse()",
            "import static util.deep.Tool.use\nuse()",
            "class Uses { util.deep.Tool tool }",
            "def tool = new util.deep.Tool()",
            "import util.deep.*\n@Tool class Uses { }",
            "import util.deep.*\nprintln \"\$Tool\"",
            "util.deep\n    .Tool.use()",
            "def tool = new util . deep . Tool()",
            "def map = [\n  package : util.deep.Tool]",
            "println \"\$util.deep.Tool.K\"",
            "util./* c */deep // d\n  .Tool.use()",
            "def tool = new /* c */ util.deep.Tool()",
            "def a = 'target/*'\nutil.deep.Tool.use()\ndef b = '**/.git'",
            "def a = 'x//' + util.deep.Tool.use()\n  .toString()",
            "\\u0075til.deep.T\\u006fol.use()",
        ],
    )
    fun `a class of another package is found however it is named`(text: String) {
        val tool = file("util/deep/Tool.groovy", "util.deep", "Tool")
        val uses = file("Uses.groovy", "", "Uses", text = text)

        assertEquals(listOf(tool), references().neededBy(uses))
    }

    @Test
    fun `a star import of a one-word package is found`() {
        val tool = file("util/Tool.groovy", "util", "Tool")
        val uses = file("Uses.groovy", "", "Uses", text = "import util.*\nclass Uses { def tool = new Tool() }")

        assertEquals(listOf(tool), references().neededBy(uses))
    }

    @Test
    fun `a class of a package that is not mentioned is left out`() {
        file("other/Tool.groovy", "other", "Tool")
        val near = file("util/Tool.groovy", "util", "Tool")
        val uses = file("util/Uses.groovy", "util", "Uses", text = "package util\nclass Uses { Tool tool }")

        assertEquals(listOf(near), references().neededBy(uses))
    }

    @Test
    fun `a script used as a variable is found, one that is only called is not`() {
        val utils = file("utils.groovy", "", "utils")
        file("build.groovy", "", "build")
        file("sh.groovy", "", "sh")
        val uses = file("uses.groovy", "", "uses", text = "utils.run()\nbuild('job')\nsh script: 'ls'")

        assertEquals(listOf(utils), references().neededBy(uses))
    }

    @Test
    fun `a lower-case class is found as the type of a loop variable`() {
        val item = file("Items.groovy", "", "item")
        val uses = file("Uses.groovy", "", "Uses", text = "for (item i : all) { i.run() }")

        assertEquals(listOf(item), references().neededBy(uses))
    }

    @Test
    fun `a lower-case class is found when a comment follows new`() {
        val helper = file("Things.groovy", "", "helper")
        val uses = file("Uses.groovy", "", "Uses", text = "def h = new /* c */ helper()\ndef i = new // d\n helper()")

        assertEquals(listOf(helper), references().neededBy(uses))
    }

    /** A combining mark is part of the name in Groovy, as in Java. */
    @Test
    fun `a name written with combining marks is found`() {
        val name = "Cafe\u0301Bar"
        val cafe = file("Things.groovy", "", name)
        val uses = file("Uses.groovy", "", "Uses", text = "class Uses { $name bar }")

        assertEquals(listOf(cafe), references().neededBy(uses))
    }

    @Test
    fun `an error while reading a file is not taken for a file that names nothing`() {
        val tool = file("Tool.groovy", "", "Tool")
        val uses = file("Uses.groovy", "", "Uses", text = "class Uses { Tool tool }")
        var failing = true
        val references = WorkspaceReferences(texts.keys.toList(), declared) {
            if (failing) throw OutOfMemoryError("test") else texts.getValue(it)
        }
        assertFailsWith<OutOfMemoryError> { references.neededBy(uses) }
        failing = false

        assertEquals(listOf(tool), references.neededBy(uses))
    }

    @Test
    fun `a class of a package Groovy imports by default is found`() {
        val gadget = file("Things.groovy", "groovy.util", "Gadget")
        val uses = file("Uses.groovy", "", "Uses", text = "class Uses { Gadget gadget }")

        assertEquals(listOf(gadget), references().neededBy(uses))
    }

    @Test
    fun `a file outside the workspace sources finds the classes of its package`() {
        val tool = file("util/Things.groovy", "util.deep", "Tool")
        val outside = Path.of("/elsewhere/Uses.groovy")
        val references = WorkspaceReferences(texts.keys.toList(), declared) {
            texts[it] ?: "package util.deep // here\nclass Uses { Tool tool }"
        }

        assertEquals(listOf(tool), references.neededBy(outside))
    }

    @Test
    fun `what a needed file needs is needed too, and cycles end`() {
        val c = file("C.groovy", "", "C", text = "class C { A a }")
        val b = file("B.groovy", "", "B", text = "class B extends C { }")
        val a = file("A.groovy", "", "A", text = "class A extends B { }")
        file("D.groovy", "", "D")

        assertEquals(listOf(c, b), references().neededBy(a))
    }

    @Test
    fun `a file that may redirect calls is needed by those using its supertype, with what it needs`() {
        val box = file("Box.groovy", "", "Box")
        val loud = file("Loud.groovy", "", "Loud", text = "class Loud extends Box { Horn horn }", redirects = "Box")
        val horn = file("Horn.groovy", "", "Horn")
        val uses = file("Uses.groovy", "", "Uses", text = "class Uses { Box box }")
        val sibling = file("Sibling.groovy", "", "Sibling", text = "class Sibling extends Box { }")
        val other = file("Other.groovy", "", "Other")

        assertEquals(listOf(box, loud, horn), references().neededBy(uses))
        assertEquals(listOf(loud, horn), references().neededBy(box), "Box itself can be the type of `this`")
        assertEquals(listOf(box), references().neededBy(sibling))
        assertEquals(emptyList(), references().neededBy(other))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "def k = Foo.class\nBox b = mk()",
            "// a class\nBox b = mk()",
            "// what this extends\nBox b = mk()",
            "class Uses extends Base<String> { Box b }",
        ],
    )
    fun `a type used after a word that looks like a header still counts as used`(text: String) {
        val box = file("Box.groovy", "", "Box")
        val loud = file("Loud.groovy", "", "Loud", text = "class Loud extends Box { }", redirects = "Box")
        val uses = file("Uses.groovy", "", "Uses", text = text)

        assertEquals(listOf(box, loud), references().neededBy(uses))
    }

    @Test
    fun `sparse cycles stay in workspace order without scanning the source list on each lookup`() {
        val first = file("First.groovy", "", "First", text = "class First { Last back }")
        repeat(576) { file("F$it.groovy", "", "F$it") }
        val last = file("Last.groovy", "", "Last", text = "class Last { First first }")
        val target = file("Target.groovy", "", "Target", text = "class Target { Last last }")
        val paths = texts.keys.toList()
        var reads = 0
        val sources = object : AbstractList<Path>() {
            override val size = paths.size
            override fun get(index: Int): Path = paths[index].also { reads++ }
        }
        val references = WorkspaceReferences(sources, declared, read = texts::getValue)
        reads = 0
        repeat(3) { assertEquals(listOf(first, last), references.neededBy(target)) }
        assertEquals(0, reads, "sparse queries should only visit reached paths")
    }

    @Test
    fun `ordering preserves duplicate paths and ignores declarations outside the source list`() {
        val outside = file("Outside.groovy", "", "Outside")
        val target = file("Target.groovy", "", "Target", text = "class Target { First a; Outside b }")
        val first = file("First.groovy", "", "First")
        repeat(576) { file("F$it.groovy", "", "F$it") }
        val sources = texts.keys.filter { it != outside }
        assertEquals(listOf(first), WorkspaceReferences(sources, declared, read = texts::getValue).neededBy(target))
        val repeated = WorkspaceReferences(sources + listOf(first), declared, read = texts::getValue)
        assertEquals(listOf(first, first), repeated.neededBy(target))
    }

    @Test
    fun `interactive links retain namesakes and calls across cycles without package filtering`() {
        val main = file("Main.groovy", "", "Main", text = "one.Tool.go()\nstep()")
        val first = file("one/Tool.groovy", "one", "Tool", text = "Main.start()")
        val second = file("two/Tool.groovy", "two", "Tool", text = "Helper.run()")
        val helper = file("Helper.groovy", "", "Helper")
        val step = file("step.groovy", "", "step")
        val interactive = WorkspaceReferences(texts.keys.toList(), declared, interactive = true, read = texts::getValue)

        assertEquals(listOf(first, second, helper, step), interactive.neededBy(main))
        assertEquals(listOf(first), references().neededBy(main))
    }

    @Test
    fun `interactive links distinguish calls from mixed uses without reading a source twice`() {
        val main = file(
            "Main.groovy",
            "",
            "Main",
            text = "deploy()\nship region: 'us'\nrunIt()\nnew /* note */ runIt()\nprintln \"\$value\"\n\\u0061pply()",
        )
        val names = listOf("deploy", "ship", "runIt", "value", "apply")
        val steps = names.map { file("vars/$it.groovy", "", it) }
        val reads = mutableListOf<Path>()
        val references = WorkspaceReferences(texts.keys.toList(), declared, interactive = true, trackStepUses = true) {
            reads.add(it)
            texts.getValue(it)
        }

        assertEquals(steps, references.neededBy(main))
        assertEquals(setOf("runIt", "value"), references.namesOutsideCalls(main))
        assertEquals(1, reads.count { it == main })
    }

    @Test
    fun `consecutive matches classify only their own call suffix`() {
        val text = "ship () ship value pack key: flag Deploy() done"
        val calls = linkedSetOf<String>()

        val tracked = NamesInText(text, skippedCalls = calls)

        assertEquals(listOf("ship", "pack"), calls.toList())
        assertEquals(listOf("ship", "value", "key", "flag", "Deploy", "done"), tracked.simple.toList())
        assertEquals(tracked.simple, NamesInText(text).simple)
        assertEquals(
            listOf("ship", "value", "pack", "key", "flag", "Deploy", "done"),
            NamesInText(text, includeCalledNames = true).simple.toList(),
        )
    }

    @Test
    fun `step tracking requires interactive lookup`() {
        assertFailsWith<IllegalArgumentException> {
            WorkspaceReferences(emptyList(), emptyMap(), trackStepUses = true)
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "a\$b()",
            "println \"\$deploy()\"",
            "println \"\${deploy()}\"",
            "\\u0064eploy()",
            "a\u0301()\nnew /* gap */ deploy()",
            "deploy region: 'us'\ndeploy value",
        ],
    )
    fun `tracking calls preserves the closure and ordinary name scan`(text: String) {
        val main = file("Main.groovy", "", "Main", text = text)
        val names = setOf("a", "b", "a\$b", "deploy", "a\u0301")
        names.forEach { file("vars/$it.groovy", "", it) }
        val sources = texts.keys.toList()
        val ordinary = WorkspaceReferences(sources, declared, interactive = true, read = texts::getValue)
        val tracked = WorkspaceReferences(
            sources,
            declared,
            interactive = true,
            trackStepUses = true,
            read = texts::getValue,
        )

        assertEquals(ordinary.neededBy(main), tracked.neededBy(main))
        assertEquals(NamesInText(text).simple intersect names, tracked.namesOutsideCalls(main))
    }

    private fun file(
        path: String,
        packageName: String,
        name: String,
        text: String = "",
        redirects: String? = null,
    ): Path = Path.of("/workspace", path).also {
        texts[it] = text
        declared[it] = redirects.let { supertype ->
            if (supertype == null) return@let DeclaredClasses(packageName, setOf(name))
            val supertypes = mapOf(name to setOf(supertype))
            DeclaredClasses(packageName, setOf(name), supertypes = supertypes, redirecting = setOf(name))
        }
    }

    private fun references() = WorkspaceReferences(texts.keys.toList(), declared) { texts.getValue(it) }
}
