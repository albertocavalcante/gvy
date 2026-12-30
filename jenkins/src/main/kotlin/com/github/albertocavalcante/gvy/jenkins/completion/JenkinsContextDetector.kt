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

    // Patterns for property access (word boundary prevents `myenv.` or `foo.env.` false positives)
    private val ENV_DOT_PATTERN = Regex("""(?<![\w$.])env\.(\w*)$""")
    private val PARAMS_DOT_PATTERN = Regex("""(?<![\w$.])params\.(\w*)$""")
    private val CURRENT_BUILD_DOT_PATTERN = Regex("""(?<![\w$.])currentBuild\.(\w*)$""")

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

    // Groovy keywords that start statements or declarations, never Jenkins pipeline steps.
    private val GROOVY_KEYWORDS = setOf(
        "if", "else", "return", "def", "for", "while", "try", "catch", "finally",
        "class", "interface", "trait", "enum", "import", "package", "switch",
        "case", "default", "throw", "new", "assert", "break", "continue",
        "public", "private", "protected", "static", "final", "void",
    )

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
        val textBeforeCursor = line.take(position.coerceAtLeast(0))
        val cleaned = GroovyCodeCleaner.blankCommentsAndStrings(textBeforeCursor)
        return detectFromCleanedLine(cleaned, rawPrefix = textBeforeCursor)
    }

    private fun detectFromCleanedLine(cleanedLine: String, rawPrefix: String): JenkinsCompletionContext {
        // Try to match property access contexts first (including inside active GString interpolations)
        val propertyContext = matchPropertyContext(cleanedLine)
            ?: GStringInterpolationScanner.extractActiveInterpolation(rawPrefix)?.let(::matchPropertyContext)
        if (propertyContext != null) return propertyContext

        // Check for step parameter context, ignoring Groovy keywords
        val stepName = STEP_PATTERN.find(cleanedLine.trim())?.groupValues?.get(1)
        if (stepName != null && stepName !in GROOVY_KEYWORDS) {
            return JenkinsCompletionContext(
                isStepParameterContext = true,
                currentStepName = stepName,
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

        val prefix = (0 until minOf(lineNumber + 1, lines.size)).joinToString("\n") { i ->
            if (i == lineNumber) lines[i].take(column.coerceAtLeast(0)) else lines[i]
        }
        // Strings and comments can contain `always {`, `env.`, or unbalanced braces (`echo '}'`), also
        // across lines (`sh '''...'''`, `/* ... */`, #1281): clean the whole prefix once, keeping newlines.
        val cleaned = GroovyCodeCleaner.blankCommentsAndStrings(prefix)
        val blockStack = analyzeBlockStructure(cleaned)
        val inBounds = lineNumber in lines.indices
        val currentLine = if (inBounds) cleaned.substringAfterLast('\n') else ""
        val lineContext = detectFromCleanedLine(currentLine, rawPrefix = if (inBounds) prefix else "")

        return buildContext(blockStack, lineContext)
    }

    /**
     * Analyze block structure over the cleaned prefix up to the cursor. Text after the cursor on its
     * own line is omitted from [cleaned], so `allOf { | }` or a one-line `when { ...; | } }` keeps
     * its blocks, and multi-line headers like `stage(\n  'Build'\n) {` or `agent\n{` resolve across lines.
     *
     * Every `{` gets one stack slot: its block name when a tracked pattern opens it, `null` for
     * untracked braces (`if (...) {`, `timeout(...) {`). Each `}` then pops
     * exactly the brace it closes, so a child that closes inside an untracked block cannot leave a
     * stale entry behind (#1290).
     */
    private fun analyzeBlockStructure(cleaned: String): List<String> {
        val braceStack = mutableListOf<String?>()
        for (index in cleaned.indices) {
            when (cleaned[index]) {
                '{' -> braceStack.add(blockOpenerAt(cleaned, index))
                '}' -> braceStack.removeLastOrNull()
            }
        }
        return braceStack.filterNotNull()
    }

    /**
     * Identifies the tracked block name (including post conditions) directly preceding `{` at [braceIndex]
     * in O(header length), matching `<name> {`, `stage(...) {` (including nested parens and newlines),
     * and `node(...) {` across the full cleaned prefix without running per-block regex scans.
     */
    private fun blockOpenerAt(text: String, braceIndex: Int): String? {
        var pos = skipAsciiWhitespaceBackwards(text, braceIndex - 1)
        var hadParens = false
        if (pos >= 0 && text[pos] == ')') {
            val openParen = findOpeningParenBackwards(text, pos - 1)
            if (openParen < 0) return null
            hadParens = true
            pos = skipAsciiWhitespaceBackwards(text, openParen - 1)
        }
        val wordEnd = pos + 1
        while (pos >= 0 && isAsciiWordChar(text[pos])) {
            pos--
        }
        val wordStart = pos + 1
        if (wordStart >= wordEnd) return null
        val name = text.substring(wordStart, wordEnd)
        return when {
            hadParens -> name.takeIf { it == "stage" || it == "node" }
            name in SIMPLE_BLOCK_NAMES -> name
            else -> null
        }
    }

    private fun skipAsciiWhitespaceBackwards(text: String, from: Int): Int {
        var i = from
        while (i >= 0 && isAsciiWhitespace(text[i])) i--
        return i
    }

    private fun findOpeningParenBackwards(text: String, from: Int): Int {
        var depth = 1
        var i = from
        while (i >= 0) {
            when (text[i]) {
                ')' -> depth++
                '(' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i--
        }
        return -1
    }

    private fun isAsciiWhitespace(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\u000B' || c == '\u000C'

    private fun isAsciiWordChar(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

    private object GStringInterpolationScanner {
        private sealed interface ScanFrame {
            data class GString(val delimiter: String) : ScanFrame

            data class Interpolation(val startOffset: Int, var braceDepth: Int = 1) : ScanFrame
        }

        private data class GStringStep(val nextIndex: Int, val bareInterpolation: String? = null)

        /**
         * When [code] ends inside an active Groovy GString interpolation (`"${...`, `"""${...`, or
         * bare `"$env.` / `"""$params.`), returns the cleaned interpolation slice so property-dot
         * contexts inside GStrings still resolve while plain string text, single-quoted strings,
         * escaped dollars, and comments stay suppressed.
         */
        fun extractActiveInterpolation(code: String): String? {
            val stack = ArrayDeque<ScanFrame>()
            var i = 0
            while (i < code.length) {
                when (val top = stack.lastOrNull()) {
                    is ScanFrame.GString -> {
                        val result = advanceInGString(code, i, top, stack)
                        if (result.bareInterpolation != null) return result.bareInterpolation
                        i = result.nextIndex
                    }
                    else -> i = advanceInCode(code, i, top as? ScanFrame.Interpolation, stack)
                }
            }
            val interp = stack.lastOrNull() as? ScanFrame.Interpolation ?: return null
            return GroovyCodeCleaner.blankCommentsAndStrings(code.substring(interp.startOffset))
        }

        private fun advanceInGString(
            code: String,
            index: Int,
            frame: ScanFrame.GString,
            stack: ArrayDeque<ScanFrame>,
        ): GStringStep = when {
            code[index] == '\\' -> GStringStep(index + 2)
            code.startsWith(frame.delimiter, index) -> {
                stack.removeLast()
                GStringStep(index + frame.delimiter.length)
            }
            frame.delimiter == "\"" && code[index] == '\n' -> {
                stack.removeLast()
                GStringStep(index + 1)
            }
            code.startsWith("\${", index) -> {
                stack.addLast(ScanFrame.Interpolation(startOffset = index + 2))
                GStringStep(index + 2)
            }
            code[index] == '$' && isBareInterpolationStart(code, index + 1) -> {
                val end = scanBareInterpolationEnd(code, index + 1)
                if (end == code.length) {
                    GStringStep(end, bareInterpolation = code.substring(index + 1))
                } else {
                    GStringStep(end)
                }
            }
            else -> GStringStep(index + 1)
        }

        private const val TRIPLE_DOUBLE_QUOTE = "\"\"\""
        private val PAIRED_NON_GSTRING_DELIMITERS = listOf(
            "/*" to "*/",
            "'''" to "'''",
            "$/" to "/$",
        )

        private fun advanceInCode(
            code: String,
            index: Int,
            interp: ScanFrame.Interpolation?,
            stack: ArrayDeque<ScanFrame>,
        ): Int {
            val skipped = skipNonGStringLiteralOrComment(code, index)
            if (skipped != null) return skipped
            return when {
                code.startsWith(TRIPLE_DOUBLE_QUOTE, index) -> {
                    stack.addLast(ScanFrame.GString(TRIPLE_DOUBLE_QUOTE))
                    index + TRIPLE_DOUBLE_QUOTE.length
                }
                code[index] == '"' -> {
                    stack.addLast(ScanFrame.GString("\""))
                    index + 1
                }
                interp != null && code[index] == '{' -> {
                    interp.braceDepth++
                    index + 1
                }
                interp != null && code[index] == '}' -> {
                    interp.braceDepth--
                    if (interp.braceDepth == 0) stack.removeLast()
                    index + 1
                }
                else -> index + 1
            }
        }

        private fun skipNonGStringLiteralOrComment(code: String, index: Int): Int? = when {
            code.startsWith("//", index) -> skipAfter(code, "\n", index + 2)
            else ->
                PAIRED_NON_GSTRING_DELIMITERS
                    .firstOrNull { (open, _) -> code.startsWith(open, index) }
                    ?.let { (open, close) -> skipAfter(code, close, index + open.length) }
                    ?: if (code[index] == '\'') skipSingleQuotedLine(code, index + 1) else null
        }

        private fun skipAfter(code: String, delimiter: String, from: Int): Int {
            val found = code.indexOf(delimiter, from)
            return if (found < 0) code.length else found + delimiter.length
        }

        private fun skipSingleQuotedLine(code: String, from: Int): Int {
            var j = from
            while (j < code.length) {
                when (code[j]) {
                    '\\' -> j += 2
                    '\'', '\n' -> return j + 1
                    else -> j++
                }
            }
            return code.length
        }

        private fun isBareInterpolationStart(code: String, index: Int): Boolean =
            index < code.length && (code[index] in 'a'..'z' || code[index] in 'A'..'Z' || code[index] == '_')

        private fun scanBareInterpolationEnd(code: String, from: Int): Int {
            var j = from
            while (j < code.length && (isAsciiWordChar(code[j]) || code[j] == '.')) {
                j++
            }
            return j
        }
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
