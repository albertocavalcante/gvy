// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.worker.InProcessWorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

class InteractiveCommentSelectionTest {
    @TempDir
    lateinit var root: Path

    private val facts = InteractiveSourceFacts()
    private val delegate = InProcessWorkerSession(GroovyParserFacade())
    private lateinit var selected: List<Path>
    private var withTokens = true
    private val worker = facts.captureWorker(
        WorkerSessionManager(
            object : WorkerSession {
                override fun parse(request: ParseRequest): ParseResult {
                    if (request.parseMode == ParseMode.WORKSPACE) selected = request.workspaceSources
                    val result = delegate.parse(request)
                    return if (withTokens) result else result.copy(tokenIndex = null)
                }
            },
        ) { error("unused") },
    )

    private fun companions(text: String): List<String> {
        val target = root.resolve("Target.groovy")
        val helper = Files.writeString(root.resolve("Helper.groovy"), "class Helper {}")
        val extra = Files.writeString(root.resolve("Extra.groovy"), "class Extra {}")
        val request = ParseRequest(
            uri = target.toUri(),
            content = text,
            parseMode = ParseMode.WORKSPACE,
            workspaceSources = listOf(target, helper, extra),
        )
        facts.parse(request, worker).compilationUnit.classLoader.close()
        return selected.map { it.fileName.toString() }
    }

    @Test
    fun `line comments do not pull in companions and real references survive edits`() {
        val text = "def x = '😀'\r\n// reused in Extra\r\nnew Helper()"
        assertEquals(listOf("Helper.groovy"), companions(text))
        assertEquals(listOf("Helper.groovy", "Extra.groovy"), companions("$text\r\nnew Extra()"))
        assertEquals(listOf("Helper.groovy"), companions(text))
    }

    @Test
    fun `a dependency mentioned only in a companion comment stays out of the compilation`() {
        val bridge = root.resolve("Bridge.groovy")
        val extra = Files.writeString(root.resolve("Extra.groovy"), "class Extra {}")
        val text = "// reused by Extra\nclass Bridge {}"
        Files.writeString(bridge, text)
        val indexed = worker.parse(ParseRequest(uri = bridge.toUri(), content = text))
        indexed.compilationUnit.classLoader.use {
            facts.seed(bridge, contentHash(text), worker, indexed, text)
        }
        val request = ParseRequest(
            uri = root.resolve("Target.groovy").toUri(),
            content = "new Bridge()",
            parseMode = ParseMode.WORKSPACE,
            workspaceSources = listOf(bridge, extra),
        )
        facts.parse(request, worker).compilationUnit.classLoader.close()
        assertEquals(listOf(bridge), selected)
        Files.writeString(bridge, "class Bridge { Extra value }")
        facts.parse(request, worker).compilationUnit.classLoader.close()
        assertEquals(listOf(bridge, extra), selected)
    }

    @Test
    fun `strings and block comments keep the conservative scan`() {
        assertEquals(listOf("Extra.groovy"), companions("def url = 'https://Extra'"))
        assertEquals(listOf("Extra.groovy"), companions("/* // Extra */\nprintln 1"))
        assertEquals(listOf("Extra.groovy"), companions("def message = $/ // Extra /$"))
    }

    @Test
    fun `escaped Unicode and excessive comment counts retain uncertain edges`() {
        assertEquals(listOf("Extra.groovy"), companions("// Extra\\u000a\nprintln 1"))
        assertEquals(listOf("Extra.groovy"), companions("// Extra\n".repeat(200) + "println 1"))
    }

    @Test
    fun `a delimiter in a multiline string cannot hide a name`() {
        val source = "def example = '''\n// Extra\n'''\n// Helper"
        assertEquals(listOf("Extra.groovy"), companions(source))
    }

    @Test
    fun `missing token evidence keeps all potential names`() {
        withTokens = false
        assertEquals(listOf("Extra.groovy"), companions("// Extra\nprintln 1"))
    }
}
