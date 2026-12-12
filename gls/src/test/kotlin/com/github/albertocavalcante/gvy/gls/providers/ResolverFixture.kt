// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers

/** Each binding pins the whole declaration span, followed by the name and use positions (zero-based LSP). */
internal class ResolverFixture(
    val file: String,
    val source: String,
    val owners: Map<String, String>,
    val expected: List<String>,
)

private data class Binding(val name: String, val declaration: String, val positions: List<String>)

private fun binding(name: String, span: String, vararg positions: String) = Binding(name, span, positions.sorted())

private val box = """
    class Box {
        int size
        int read() { return size }
    }
    class Use extends Box {
        int total(Box box) {
            def first = box.read()
            return read() + first
        }
    }
""".trimIndent()

private val scope = """
    class Scope {
        int read() { return 1 }
        int left() {
            def value = this
            return value.read()
        }
        int right(int value) { return value }
    }
""".trimIndent()

private val boxBindings = listOf(
    binding("Box", "0:0-3:1", "0:6", "4:18", "5:14"),
    binding("size", "1:4-1:12", "1:8", "2:24"),
    binding("read", "2:4-2:30", "2:8", "6:24", "7:15"),
    binding("Use", "4:0-9:1", "4:6"),
    binding("total", "5:4-8:5", "5:8"),
    binding("box", "5:14-5:21", "5:18", "6:20"),
    binding("first", "6:12-6:17", "6:12", "7:24"),
)

private val scopeBindings = listOf(
    binding("Scope", "0:0-7:1", "0:6"),
    binding("read", "1:4-1:27", "1:8", "4:21"),
    binding("left", "2:4-5:5", "2:8"),
    binding("value", "3:12-3:17", "3:12", "4:15"),
    binding("right", "6:4-6:41", "6:8"),
    binding("value", "6:14-6:23", "6:18", "6:34"),
)

// FIXME(#2602): SemanticDB misses multiline declarations and the dynamic read call.
// See: https://github.com/albertocavalcante/gvy/issues/2602
private val indexMisses = setOf(
    "Box.groovy:0:6",
    "Box.groovy:4:6",
    "Box.groovy:5:8",
    "Scope.groovy:0:6",
    "Scope.groovy:2:8",
    "Scope.groovy:4:21",
)

// FIXME(#2406): The four providers disagree on implicit this and the variable initialized to this.
// See: https://github.com/albertocavalcante/gvy/issues/2406
// FIXME(#2603): Completion and the index omit eligible receiver members.
// See: https://github.com/albertocavalcante/gvy/issues/2603
private val calls = mapOf(
    "Box.groovy:6:24" to "Box/Box/Box/Box Box:[read, size]/[read, size]/[total] [read]/[read]",
    "Box.groovy:7:15" to "Use/Use/-/- Use:[read, size, total]/[total]/[total] []/[]",
    "Scope.groovy:4:21" to "java.lang.Object/unresolved variable: this/-/unresolved variable: this " +
        "Scope:[left, read, right]/[left, read, right]/[left, read, right] [left, read]/[left, read]",
)

private fun expected(file: String, bindings: List<Binding>): List<String> = bindings.flatMap { binding ->
    val target = binding.declaration
    val edits = binding.positions.joinToString(",")
    binding.positions.map { position ->
        val cursor = "$file:$position"
        val answers = when (cursor) {
            // FIXME(#2600): The parameter type navigates to itself, but rename targets the class.
            // See: https://github.com/albertocavalcante/gvy/issues/2600
            "Box.groovy:5:14" -> "5:14-5:21/5:14-5:21/5:14-5:21/$target $edits"
            // FIXME(#2601): Rename refuses the implicit call even though declaration rename edits it.
            // See: https://github.com/albertocavalcante/gvy/issues/2601
            "Box.groovy:7:15" ->
                "$target/$target/$target/refused(-32600) " +
                    "refused(-32600:Could not resolve symbol to definition)"
            in indexMisses -> "$target/-/$target/$target $edits"
            else -> "$target/$target/$target/$target $edits"
        }
        "$cursor ${binding.name} $answers ${calls[cursor] ?: "-"}"
    }
}

internal val resolverCorpus = listOf(
    ResolverFixture("Box.groovy", box, mapOf("6:24" to "Box", "7:15" to "Use"), expected("Box.groovy", boxBindings)),
    ResolverFixture("Scope.groovy", scope, mapOf("4:21" to "Scope"), expected("Scope.groovy", scopeBindings)),
)
