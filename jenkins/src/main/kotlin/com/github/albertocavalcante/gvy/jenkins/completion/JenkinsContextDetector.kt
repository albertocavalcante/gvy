// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.completion

import com.github.albertocavalcante.gvy.common.text.GroovyCodeCleaner
import com.github.albertocavalcante.gvy.jenkins.metadata.declarative.DeclarativePipelineSchema

/**
 * Detects the cursor context within a Jenkinsfile to provide context-aware completions.
 *
 * This detector identifies:
 * - Property access contexts (env., params., currentBuild.)
 * - Block contexts (post{}, options{}, agent{}, steps{}, etc.)
 * - Pipeline type (declarative vs scripted)
 * - Step parameter contexts
 */
object JenkinsContextDetector {

    // Patterns for property access
    private val ENV_DOT_PATTERN = Regex("""env\.(\w*)$""")
    private val PARAMS_DOT_PATTERN = Regex("""params\.(\w*)$""")
    private val CURRENT_BUILD_DOT_PATTERN = Regex("""currentBuild\.(\w*)$""")

    // Post conditions
    private val POST_CONDITIONS = setOf(
        "always", "success", "failure", "unstable",
        "changed", "fixed", "regression", "aborted", "notBuilt", "unsuccessful", "cleanup",
    )

    // Block names opened directly as `<name> {` (including post conditions and argumentless `node {`).
    private val SIMPLE_BLOCK_NAMES = setOf(
        "pipeline", "agent", "stages", "steps", "post", "options",
        "environment", "parameters", "triggers", "tools", "when",
        // `when` condition blocks: expression {} holds arbitrary Groovy, the combinators hold conditions.
        "expression", "allOf", "anyOf", "not",
        // Sub-blocks whose contents the schema models (#1290): their own entries, not the enclosing block's.
        "parallel", "matrix", "axes", "axis", "excludes", "exclude",
        "input", "docker", "dockerfile", "kubernetes", "script", "node",
    ) + POST_CONDITIONS

    // Step name pattern - matches step name followed by space or end of string
    private val STEP_PATTERN = Regex("""^\s*(\w+)(?:\s|$)""")

    /**
     * Detect context from a single line at the given cursor position.
     *
     * Used for quick inline context detection (e.g., env., params.).
     *
     * @param line The current line text
     * @param position Cursor position within the line (0-indexed)
     * @return Detected context
     */
    fun detectFromLine(line: String, position: Int): JenkinsCompletionContext {
        val textBeforeCursor = if (position <= line.length) {
            line.substring(0, position)
        } else {
            line
        }

        // Try to match property access contexts first
        val propertyContext = matchPropertyContext(textBeforeCursor)
        if (propertyContext != null) return propertyContext

        // Check for step parameter context
        val stepMatch = STEP_PATTERN.find(textBeforeCursor.trim())
        if (stepMatch != null) {
            return JenkinsCompletionContext(
                isStepParameterContext = true,
                currentStepName = stepMatch.groupValues[1],
            )
        }

        return JenkinsCompletionContext()
    }

    private fun matchPropertyContext(text: String): JenkinsCompletionContext? {
        val envMatch = ENV_DOT_PATTERN.find(text)
        val paramsMatch = PARAMS_DOT_PATTERN.find(text)
        val buildMatch = CURRENT_BUILD_DOT_PATTERN.find(text)

        val result = when {
            envMatch != null -> JenkinsCompletionContext(
                isEnvContext = true,
                partialText = envMatch.groupValues[1],
            )
            paramsMatch != null -> JenkinsCompletionContext(
                isParamsContext = true,
                partialText = paramsMatch.groupValues[1],
            )
            buildMatch != null -> JenkinsCompletionContext(
                isCurrentBuildContext = true,
                partialText = buildMatch.groupValues[1],
            )
            else -> null
        }

        return result
    }

    /**
     * Detect context from a document by analyzing enclosing blocks.
     *
     * @param lines All lines in the document
     * @param lineNumber Current line number (0-indexed)
     * @param column Current column (0-indexed)
     * @return Detected context with block information
     */
    fun detectFromDocument(lines: List<String>, lineNumber: Int, column: Int): JenkinsCompletionContext {
        if (lines.isEmpty()) {
            return JenkinsCompletionContext(isTopLevel = true)
        }

        val blockStack = analyzeBlockStructure(lines, lineNumber, column)
        val lineContext = detectCurrentLineContext(lines, lineNumber, column)

        return buildContext(blockStack, lineContext)
    }

    /**
     * Analyze block structure up to the cursor. Text after the cursor on its own line is ignored, so
     * `allOf { | }` (auto-closed by the editor) or a one-line `when { ...; | } }` keeps its blocks.
     *
     * Every `{` gets one stack slot: its block name when a tracked pattern opens it, `null` for
     * untracked braces (`if (...) {`, `timeout(...) {`). Each `}` then pops
     * exactly the brace it closes, so a child that closes inside an untracked block cannot leave a
     * stale entry behind (#1290).
     */
    private fun analyzeBlockStructure(lines: List<String>, lineNumber: Int, column: Int): List<String> {
        val braceStack = mutableListOf<String?>()
        val prefix = (0 until minOf(lineNumber + 1, lines.size)).joinToString("\n") { i ->
            if (i == lineNumber) lines[i].take(column.coerceAtLeast(0)) else lines[i]
        }
        // Strings and comments can contain `always {` or unbalanced braces (`echo '}'`), also across lines
        // (`sh '''...'''`, `/* ... */`, #1281): the whole prefix is cleaned once, keeping its lines.
        GroovyCodeCleaner.blankCommentsAndStrings(prefix).lineSequence().forEach { cleanLine ->
            for (index in cleanLine.indices) {
                when (cleanLine[index]) {
                    '{' -> braceStack.add(blockOpenerAt(cleanLine, index))
                    '}' -> braceStack.removeLastOrNull()
                }
            }
        }

        return braceStack.filterNotNull()
    }

    /**
     * Identifies the tracked block name (including post conditions) directly preceding `{` at [braceIndex]
     * in O(header length), matching the exact `\b<name>\s*\{`, `\bstage\s*\([^)]*\)\s*\{`, and
     * `\bnode\s*(?:\([^)]*\))?\s*\{` grammar without running 29 regex scans per line.
     */
    private fun blockOpenerAt(line: String, braceIndex: Int): String? {
        var pos = skipAsciiWhitespaceBackwards(line, braceIndex - 1)
        var hadParens = false
        if (pos >= 0 && line[pos] == ')') {
            val openParen = findOpeningParenBackwards(line, pos - 1)
            if (openParen < 0) return null
            hadParens = true
            pos = skipAsciiWhitespaceBackwards(line, openParen - 1)
        }
        val wordEnd = pos + 1
        while (pos >= 0 && isAsciiWordChar(line[pos])) {
            pos--
        }
        val wordStart = pos + 1
        if (wordStart >= wordEnd) return null
        val name = line.substring(wordStart, wordEnd)
        return when {
            hadParens -> name.takeIf { it == "stage" || it == "node" }
            name in SIMPLE_BLOCK_NAMES -> name
            else -> null
        }
    }

    private fun skipAsciiWhitespaceBackwards(line: String, from: Int): Int {
        var i = from
        while (i >= 0 && isAsciiWhitespace(line[i])) i--
        return i
    }

    private fun findOpeningParenBackwards(line: String, from: Int): Int {
        var i = from
        while (i >= 0) {
            when (line[i]) {
                '(' -> return i
                ')' -> return -1
            }
            i--
        }
        return -1
    }

    private fun isAsciiWhitespace(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\u000B' || c == '\u000C'

    private fun isAsciiWordChar(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

    /**
     * Detect context from the current line at cursor position.
     */
    private fun detectCurrentLineContext(lines: List<String>, lineNumber: Int, column: Int): JenkinsCompletionContext {
        val currentLine = lines.getOrElse(lineNumber) { "" }
        return detectFromLine(currentLine, column)
    }

    /**
     * Build final context from block stack and line context.
     */
    private fun buildContext(
        blockStack: List<String>,
        lineContext: JenkinsCompletionContext,
    ): JenkinsCompletionContext {
        val isDeclarative = "pipeline" in blockStack
        val isScripted = !isDeclarative && "node" in blockStack
        val postCondition = blockStack.lastOrNull { it in POST_CONDITIONS }
        val currentBlock = determineCurrentBlock(blockStack)

        return JenkinsCompletionContext(
            // From line context
            isEnvContext = lineContext.isEnvContext,
            isParamsContext = lineContext.isParamsContext,
            isCurrentBuildContext = lineContext.isCurrentBuildContext,
            partialText = lineContext.partialText,

            // From block analysis
            isPostContext = "post" in blockStack || postCondition != null,
            isOptionsContext = "options" in blockStack,
            isAgentContext = "agent" in blockStack,
            isStageContext = "stage" in blockStack,
            isStepsContext = "steps" in blockStack,
            isWhenContext = "when" in blockStack,
            isEnvironmentContext = "environment" in blockStack,
            isParametersContext = "parameters" in blockStack,
            isTriggersContext = "triggers" in blockStack,
            isToolsContext = "tools" in blockStack,
            isScriptContext = "script" in blockStack,

            // Pipeline type
            isDeclarativePipeline = isDeclarative,
            isScriptedPipeline = isScripted,
            isInNode = "node" in blockStack,
            isTopLevel = blockStack.isEmpty(),

            // Additional info
            postCondition = postCondition,
            enclosingBlocks = blockStack,
            currentBlock = currentBlock,

            // Step context
            isStepParameterContext = lineContext.isStepParameterContext,
            currentStepName = lineContext.currentStepName,
        )
    }

    private fun determineCurrentBlock(blockStack: List<String>): String? = blockStack.asReversed().firstOrNull {
        // Text alone cannot tell a braced Declarative node agent from a scripted node call.
        it != "node" && DeclarativePipelineSchema.containsBlock(it)
    }
}

/**
 * Represents the detected context at the cursor position in a Jenkinsfile.
 *
 * This information is used to filter and customize completions.
 */
data class JenkinsCompletionContext(
    // Property access contexts
    val isEnvContext: Boolean = false,
    val isParamsContext: Boolean = false,
    val isCurrentBuildContext: Boolean = false,

    // Block contexts
    val isPostContext: Boolean = false,
    val isOptionsContext: Boolean = false,
    val isAgentContext: Boolean = false,
    val isStageContext: Boolean = false,
    val isStepsContext: Boolean = false,
    val isWhenContext: Boolean = false,
    val isEnvironmentContext: Boolean = false,
    val isParametersContext: Boolean = false,
    val isTriggersContext: Boolean = false,
    val isToolsContext: Boolean = false,
    val isScriptContext: Boolean = false,

    // Pipeline type
    val isDeclarativePipeline: Boolean = false,
    val isScriptedPipeline: Boolean = false,
    val isInNode: Boolean = false,
    val isTopLevel: Boolean = false,

    // Step parameter context
    val isStepParameterContext: Boolean = false,
    val currentStepName: String? = null,

    // Additional info
    val partialText: String = "",
    val postCondition: String? = null,
    val enclosingBlocks: List<String> = emptyList(),
    val currentBlock: String? = null,
)
