// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.CodeFence
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceHeader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceTag
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SemanticNote
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SignatureBlock
import org.eclipse.lsp4j.Range
import java.util.TimeZone

private const val CRON_FIELD_COUNT = 5
private const val MINUTE_MAX = 59
private const val HOUR_MAX = 23
private const val DOM_MAX = 31
private const val MONTH_MAX = 12
private const val DOW_MAX = 7
private const val MINUTES_PER_HOUR = 60
private const val HOURS_PER_DAY = 24
private const val DOM_HASH_WIDTH = 28
private const val DOW_HASH_WIDTH = 7
private const val MAX_SUMMARIZED_LINES = 3
private const val MAX_PREVIEW_LENGTH = 256
private const val MAX_CRON_LIST_ITEMS = 32
private const val MAX_CRON_SUMMARY_LENGTH = 300
private const val MAX_ERROR_TOKEN_LENGTH = 64
private const val MAX_RAW_EXPANSION_FACTOR = 6
private const val TWO_DIGIT_THRESHOLD = 10
private const val DISABLED_SCHEDULE_SUMMARY = "No active schedules (disabled)"

private val CRON_TRIGGER_NAMES = setOf("cron", "pollSCM")
private val WHITESPACE_SPLIT_REGEX = Regex("""\s+""")
private val VALID_TIMEZONE_IDS: Set<String> = TimeZone.getAvailableIDs().toHashSet()
private val CRON_ALIASES = mapOf(
    "@yearly" to "Once a year (hash-distributed)",
    "@annually" to "Once a year (hash-distributed)",
    "@monthly" to "Once a month (hash-distributed)",
    "@weekly" to "Once a week (hash-distributed)",
    "@daily" to "Once a day (hash-distributed)",
    "@midnight" to "Once a day (hash-distributed)",
    "@hourly" to "Once an hour (hash-distributed)",
)

private val MONTH_LABELS = listOf(
    "",
    "Jan",
    "Feb",
    "Mar",
    "Apr",
    "May",
    "Jun",
    "Jul",
    "Aug",
    "Sep",
    "Oct",
    "Nov",
    "Dec",
)

private val DOW_LABELS = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

private const val HASH_EXPLANATION = "Hash (H) spreads execution across the interval to avoid load spikes"

/**
 * Injected hover provider explaining Jenkins `cron('...')` and `pollSCM('...')` schedule expressions.
 */
object JenkinsCronInjectedHover : InjectedHoverProvider {
    const val MAX_CRON_EXPRESSION_LENGTH = 2048

    override suspend fun provideHover(context: InjectedHoverContext): HoverModel? {
        if (!context.isJenkinsFile || !context.isInString || context.isInComment) return null
        val literal = extractEnclosingStringLiteral(context) ?: return null
        val isSlashy = literal.delimiter == StringDelimiterKind.SLASHY ||
            literal.delimiter == StringDelimiterKind.DOLLAR_SLASHY
        if (isSlashy || !isCronTriggerArgument(context, literal)) return null

        val range = Range(
            context.textIndex.positionOf(literal.start),
            context.textIndex.positionOf(literal.end),
        )
        val rawLimit = MAX_CRON_EXPRESSION_LENGTH * MAX_RAW_EXPANSION_FACTOR
        return if (literal.rawInnerLength > rawLimit) {
            val preview = sliceBoundedPreview(
                context.sourceText,
                literal.innerStart,
                literal.innerEnd,
                MAX_PREVIEW_LENGTH,
            )
            buildSkippedCronCard(preview, range)
        } else {
            evaluateCronExpression(literal.unescapedContent(context.sourceText), range)
        }
    }
}

private fun evaluateCronExpression(rawExpr: String, range: Range): HoverModel {
    val preview = truncateCronText(rawExpr.trim().ifEmpty { "(empty)" }, MAX_PREVIEW_LENGTH)
    if (rawExpr.length > JenkinsCronInjectedHover.MAX_CRON_EXPRESSION_LENGTH) {
        return buildSkippedCronCard(preview, range)
    }
    return when (val result = JenkinsCronParser.parse(rawExpr)) {
        is CronParseResult.Valid -> buildValidCronCard(preview, result, range)
        is CronParseResult.Invalid -> buildInvalidCronCard(preview, result.reason, range)
    }
}

private data class CronFieldSpec(
    val name: String,
    val min: Int,
    val max: Int,
    val bareHashWidth: Int,
)

private val MINUTE_SPEC = CronFieldSpec("minute", 0, MINUTE_MAX, MINUTES_PER_HOUR)
private val HOUR_SPEC = CronFieldSpec("hour", 0, HOUR_MAX, HOURS_PER_DAY)
private val DOM_SPEC = CronFieldSpec("day-of-month", 1, DOM_MAX, DOM_HASH_WIDTH)
private val MONTH_SPEC = CronFieldSpec("month", 1, MONTH_MAX, MONTH_MAX)
private val DOW_SPEC = CronFieldSpec("day-of-week", 0, DOW_MAX, DOW_HASH_WIDTH)

private sealed interface CronAtom {
    data object Wildcard : CronAtom
    data object Hash : CronAtom
    data class HashRange(val start: Int, val end: Int) : CronAtom
    data class Value(val value: Int) : CronAtom
    data class ValueRange(val start: Int, val end: Int) : CronAtom
}

private data class CronItem(val atom: CronAtom, val step: Int? = null) {
    val usesHash: Boolean get() = atom is CronAtom.Hash || atom is CronAtom.HashRange

    /**
     * Effective step for human display: `H/1` and `H(a-b)/1` pick one hashed value rather than repeating every unit.
     */
    val effectiveStep: Int? get() = if (usesHash && step == 1) null else step
}

private data class ParsedCronField(val items: List<CronItem>) {
    val isWildcard: Boolean get() = items.size == 1 && items[0].atom is CronAtom.Wildcard && items[0].step == null
    val usesHash: Boolean get() = items.any { it.usesHash }
    val isEveryIntervalMinute: Boolean
        get() {
            val item = items.singleOrNull() ?: return false
            val step = item.effectiveStep ?: return false
            return when (item.atom) {
                is CronAtom.Wildcard -> step < MINUTES_PER_HOUR && MINUTES_PER_HOUR % step == 0
                else -> true
            }
        }
}

private sealed interface FieldResult {
    data class Ok(val field: ParsedCronField) : FieldResult
    data class Err(val reason: String) : FieldResult
}

private sealed interface LineResult {
    data class Ok(val summary: String, val usesHash: Boolean) : LineResult
    data class Err(val reason: String) : LineResult
}

private sealed interface CronParseResult {
    data class Valid(val schedules: List<String>, val timezone: String?, val usesHash: Boolean) : CronParseResult
    data class Invalid(val reason: String) : CronParseResult
}

private data class CronCallSite(val nameEndExclusive: Int, val isParenthesized: Boolean)

private fun isCronTriggerArgument(context: InjectedHoverContext, literal: ExtractedStringLiteral): Boolean {
    val source = context.sourceText
    val callSite = findCallSiteBeforeArgument(context, literal.start)
    if (callSite == null || callSite.nameEndExclusive <= 0 ||
        !isCompleteArgumentEnd(context, literal.end, callSite.isParenthesized)
    ) {
        return false
    }

    var nameStart = callSite.nameEndExclusive
    while (nameStart > 0 && Character.isJavaIdentifierPart(source[nameStart - 1])) nameStart--
    val beforeName = skipWhitespaceBack(source, nameStart - 1, horizontalOnly = false)
    val isMemberCall = beforeName >= 0 && source[beforeName] == '.' && isCodeOffset(context, beforeName)
    return nameStart < callSite.nameEndExclusive &&
        isCodeOffset(context, nameStart) &&
        !isMemberCall &&
        source.substring(nameStart, callSite.nameEndExclusive) in CRON_TRIGGER_NAMES
}

private fun findCallSiteBeforeArgument(context: InjectedHoverContext, literalStart: Int): CronCallSite? {
    val source = context.sourceText
    val beforeParenArg = skipOptionalSpecLabel(context, literalStart, horizontalOnly = false)
    val openParen = skipWhitespaceBack(source, beforeParenArg - 1, horizontalOnly = false)
    if (openParen >= 0 && source[openParen] == '(' && isCodeOffset(context, openParen)) {
        val nameEnd = skipWhitespaceBack(source, openParen - 1, horizontalOnly = false) + 1
        return CronCallSite(nameEnd, isParenthesized = true)
    }
    // Without parentheses (`cron 'H 4 * * *'` or `cron spec: 'H 4 * * *'`), require horizontal whitespace only.
    val beforeUnparenArg = skipOptionalSpecLabel(context, literalStart, horizontalOnly = true)
    val horiz = skipWhitespaceBack(source, beforeUnparenArg - 1, horizontalOnly = true)
    return if (horiz >= 0 && horiz < beforeUnparenArg - 1) {
        CronCallSite(horiz + 1, isParenthesized = false)
    } else {
        null
    }
}

private data class NextSignificantToken(val index: Int, val crossedNewline: Boolean)

private fun isCompleteArgumentEnd(context: InjectedHoverContext, literalEnd: Int, isParenthesized: Boolean): Boolean {
    val source = context.sourceText
    val next = scanNextSignificantToken(source, literalEnd) ?: return true
    if (isContinuationOperator(context, next.index)) return false
    val ch = source[next.index]
    return when {
        isParenthesized -> (ch == ')' || ch == ',') && isCodeOffset(context, next.index)
        next.crossedNewline -> true
        else -> (ch == ';' || ch == ',' || ch == '}' || ch == ')') && isCodeOffset(context, next.index)
    }
}

private fun isContinuationOperator(context: InjectedHoverContext, index: Int): Boolean {
    if (!isCodeOffset(context, index)) return false
    val source = context.sourceText
    return when (source[index]) {
        '.', '+', '[' -> true
        '?', '*' -> source.getOrNull(index + 1) == '.' && isCodeOffset(context, index + 1)
        else -> false
    }
}

private fun scanNextSignificantToken(source: String, start: Int): NextSignificantToken? {
    var i = start
    var crossedNewline = false
    while (i < source.length) {
        val ch = source[i]
        when {
            ch == '\n' || ch == '\r' -> {
                crossedNewline = true
                i++
            }
            ch.isWhitespace() -> i++
            source.startsWith("//", i) -> {
                val eol = source.indexOf('\n', i + 2)
                crossedNewline = true
                i = if (eol < 0) source.length else eol + 1
            }
            source.startsWith("/*", i) -> {
                val close = source.indexOf("*/", i + 2)
                val commentHasNewline = close >= 0 &&
                    source.substring(i, close).any { it == '\n' || it == '\r' }
                if (commentHasNewline) crossedNewline = true
                i = if (close < 0) source.length else close + 2
            }
            else -> return NextSignificantToken(i, crossedNewline)
        }
    }
    return null
}

private fun skipOptionalSpecLabel(context: InjectedHoverContext, literalStart: Int, horizontalOnly: Boolean): Int {
    val source = context.sourceText
    val colon = skipWhitespaceBack(source, literalStart - 1, horizontalOnly = horizontalOnly)
    if (colon < 0 || source[colon] != ':' || !isCodeOffset(context, colon)) return literalStart
    val labelEnd = skipWhitespaceBack(source, colon - 1, horizontalOnly = horizontalOnly) + 1
    var labelStart = labelEnd
    while (labelStart > 0 && Character.isJavaIdentifierPart(source[labelStart - 1])) labelStart--
    val isSpecLabel = labelStart < labelEnd &&
        isCodeOffset(context, labelStart) &&
        source.substring(labelStart, labelEnd) == "spec"
    return if (isSpecLabel) labelStart else literalStart
}

private fun skipWhitespaceBack(source: String, from: Int, horizontalOnly: Boolean): Int {
    var i = from
    while (i >= 0) {
        val ch = source[i]
        val isWs = if (horizontalOnly) ch == ' ' || ch == '\t' else ch.isWhitespace()
        if (!isWs) break
        i--
    }
    return i
}

private fun buildValidCronCard(preview: String, parsed: CronParseResult.Valid, range: Range): HoverModel {
    val shown = parsed.schedules.take(MAX_SUMMARIZED_LINES).joinToString("; ")
    val extra = (parsed.schedules.size - MAX_SUMMARIZED_LINES)
        .takeIf { it > 0 }
        ?.let { " (+$it more)" }
        .orEmpty()
    val summary = truncateCronText("$shown$extra", MAX_CRON_SUMMARY_LENGTH)
    val notes = listOfNotNull(
        SemanticNote("Schedule", summary),
        parsed.timezone?.let { SemanticNote("Timezone", CodeFence.inlineCode(it)) },
        SemanticNote("Note", HASH_EXPLANATION).takeIf { parsed.usesHash },
    )
    return HoverModel(
        kind = HoverSymbolKind.JENKINS_DECLARATIVE_DIRECTIVE,
        provenance = ProvenanceHeader(
            container = "Jenkins trigger",
            tags = listOf(ProvenanceTag("cron", BadgeTone.ORIGIN_PILL)),
        ),
        signature = SignatureBlock(preview, language = "text"),
        semanticNotes = notes,
        range = range,
    )
}

private fun buildSkippedCronCard(preview: String, range: Range): HoverModel = HoverModel(
    kind = HoverSymbolKind.JENKINS_DECLARATIVE_DIRECTIVE,
    provenance = ProvenanceHeader(
        container = "Jenkins trigger",
        tags = listOf(ProvenanceTag("cron", BadgeTone.ORIGIN_PILL)),
    ),
    signature = SignatureBlock(preview, language = "text"),
    semanticNotes = listOf(
        SemanticNote(
            "Status",
            "Validation skipped (cron expression exceeds ${JenkinsCronInjectedHover.MAX_CRON_EXPRESSION_LENGTH} chars)",
        ),
    ),
    range = range,
)

private fun buildInvalidCronCard(preview: String, reason: String, range: Range): HoverModel = HoverModel(
    kind = HoverSymbolKind.JENKINS_DECLARATIVE_DIRECTIVE,
    provenance = ProvenanceHeader(
        container = "Jenkins trigger",
        tags = listOf(ProvenanceTag("invalid cron", BadgeTone.WARNING)),
    ),
    signature = SignatureBlock(preview, language = "text"),
    semanticNotes = listOf(SemanticNote("Syntax error", reason)),
    range = range,
)

private fun formatErrorToken(raw: String): String =
    CodeFence.inlineCode(truncateCronText(raw.replace('\n', ' ').replace('\r', ' ').trim(), MAX_ERROR_TOKEN_LENGTH))

private fun truncateCronText(text: String, maxLength: Int): String =
    if (text.length > maxLength) "${text.take(maxLength)}…" else text

private object JenkinsCronParser {

    fun parse(rawExpr: String): CronParseResult {
        var timezone: String? = null
        var usesHash = false
        val schedules = mutableListOf<String>()
        val lines = rawExpr.replace("\r\n", "\n").replace('\r', '\n').lines()

        lines.forEachIndexed { lineIndex, rawLine ->
            val line = rawLine.trim()
            when {
                line.isEmpty() || line.startsWith("#") -> Unit
                line.startsWith("TZ=") -> {
                    val zone = line.removePrefix("TZ=").trim()
                    val tzError = if (lineIndex != 0) {
                        "TZ= header must appear on the first line"
                    } else {
                        validateZoneId(zone)
                    }
                    if (tzError != null) return CronParseResult.Invalid(tzError)
                    timezone = zone
                }
                else -> when (val lineResult = parseScheduleLine(line)) {
                    is LineResult.Ok -> {
                        schedules += lineResult.summary
                        usesHash = usesHash || lineResult.usesHash
                    }
                    is LineResult.Err -> return CronParseResult.Invalid(lineResult.reason)
                }
            }
        }
        return if (schedules.isEmpty()) {
            CronParseResult.Valid(listOf(DISABLED_SCHEDULE_SUMMARY), timezone, usesHash = false)
        } else {
            CronParseResult.Valid(schedules, timezone, usesHash)
        }
    }

    private fun validateZoneId(zone: String): String? = when {
        zone.isEmpty() -> "Missing timezone identifier after TZ="
        zone !in VALID_TIMEZONE_IDS -> "Invalid timezone ${formatErrorToken(zone)}"
        else -> null
    }

    private fun parseScheduleLine(line: String): LineResult {
        if (line.startsWith("@")) {
            val aliasSummary = CRON_ALIASES[line]
                ?: return LineResult.Err("Unknown cron alias ${formatErrorToken(line)}")
            return LineResult.Ok(aliasSummary, usesHash = true)
        }

        val parts = line.split(WHITESPACE_SPLIT_REGEX)
        if (parts.size != CRON_FIELD_COUNT) {
            return LineResult.Err(
                "Expected $CRON_FIELD_COUNT fields (minute hour day-of-month month day-of-week), found ${parts.size}",
            )
        }

        val specs = listOf(MINUTE_SPEC, HOUR_SPEC, DOM_SPEC, MONTH_SPEC, DOW_SPEC)
        val parsed = mutableListOf<ParsedCronField>()
        for (idx in specs.indices) {
            when (val res = parseCronField(parts[idx], specs[idx])) {
                is FieldResult.Ok -> parsed += res.field
                is FieldResult.Err -> return LineResult.Err(res.reason)
            }
        }
        val fields = parsed.iterator()
        val summary = CronScheduleDescriber.describe(
            minute = fields.next(),
            hour = fields.next(),
            dom = fields.next(),
            month = fields.next(),
            dow = fields.next(),
        )
        return LineResult.Ok(summary, usesHash = parsed.any { it.usesHash })
    }

    private fun parseCronField(token: String, spec: CronFieldSpec): FieldResult {
        val rawItems = token.split(',')
        val structuralError = when {
            rawItems.size > MAX_CRON_LIST_ITEMS ->
                "Too many items in ${spec.name} field (maximum $MAX_CRON_LIST_ITEMS)"
            rawItems.any { it.isEmpty() } ->
                "Empty list element in ${spec.name} field ${formatErrorToken(token)}"
            else -> null
        }
        if (structuralError != null) return FieldResult.Err(structuralError)

        val items = mutableListOf<CronItem>()
        for (rawItem in rawItems) {
            val item = parseCronItem(rawItem, spec) ?: return FieldResult.Err(describeItemError(rawItem, spec))
            items += item
        }
        return FieldResult.Ok(ParsedCronField(items))
    }

    private fun parseCronItem(rawItem: String, spec: CronFieldSpec): CronItem? {
        val slashParts = rawItem.split('/')
        val atom = if (slashParts.size <= 2) parseCronAtom(slashParts[0], spec) else null
        if (atom == null) return null
        return if (slashParts.size == 2) {
            parseAsciiNonNegativeInt(slashParts[1])
                ?.takeIf { isValidStep(atom, it, spec) }
                ?.let { CronItem(atom, it) }
        } else {
            CronItem(atom, step = null)
        }
    }

    private fun isValidStep(atom: CronAtom, step: Int, spec: CronFieldSpec): Boolean = when (atom) {
        is CronAtom.Value -> false
        is CronAtom.Wildcard,
        is CronAtom.ValueRange,
        -> step >= 1
        is CronAtom.Hash -> step in 1..spec.bareHashWidth
        is CronAtom.HashRange -> step in 1..(atom.end - atom.start + 1)
    }

    private fun parseCronAtom(base: String, spec: CronFieldSpec): CronAtom? = when {
        base == "*" -> CronAtom.Wildcard
        base == "H" -> CronAtom.Hash
        base.startsWith("H(") && base.endsWith(")") -> parseRangeBounds(base.substring(2, base.length - 1), spec)
            ?.let { (lo, hi) -> CronAtom.HashRange(lo, hi) }
        '-' in base -> parseRangeBounds(base, spec)?.let { (lo, hi) -> CronAtom.ValueRange(lo, hi) }
        else -> parseFieldValue(base, spec)?.let { CronAtom.Value(it) }
    }

    private fun parseRangeBounds(text: String, spec: CronFieldSpec): Pair<Int, Int>? {
        val dashParts = text.split('-')
        if (dashParts.size != 2) return null
        val lo = parseFieldValue(dashParts[0], spec)
        val hi = parseFieldValue(dashParts[1], spec)
        return if (lo != null && hi != null && lo <= hi) lo to hi else null
    }

    private fun parseFieldValue(token: String, spec: CronFieldSpec): Int? =
        parseAsciiNonNegativeInt(token)?.takeIf { it in spec.min..spec.max }

    private fun parseAsciiNonNegativeInt(token: String): Int? =
        if (token.isEmpty() || !token.all { it in '0'..'9' }) null else token.toIntOrNull()

    private fun describeItemError(rawItem: String, spec: CronFieldSpec): String {
        val slashParts = rawItem.split('/')
        if (slashParts.size == 2) {
            val atom = parseCronAtom(slashParts[0], spec)
            val step = parseAsciiNonNegativeInt(slashParts[1])
            val stepError = when {
                atom is CronAtom.Value ->
                    "Step is not allowed on a single ${spec.name} value ${formatErrorToken(rawItem)}"
                step == null || step < 1 ->
                    "Invalid step ${formatErrorToken(slashParts[1])} in ${spec.name} field (expected >= 1)"
                atom is CronAtom.Hash && step > spec.bareHashWidth ->
                    "Invalid step ${formatErrorToken(slashParts[1])} in ${spec.name} field " +
                        "(exceeds hash range width ${spec.bareHashWidth})"
                atom is CronAtom.HashRange && step > atom.end - atom.start + 1 ->
                    "Invalid step ${formatErrorToken(slashParts[1])} in ${spec.name} field " +
                        "(exceeds range width ${atom.end - atom.start + 1})"
                else -> null
            }
            if (stepError != null) return stepError
        }
        return "Invalid ${spec.name} value ${formatErrorToken(rawItem)} (expected ${spec.min}..${spec.max})"
    }
}

private object CronScheduleDescriber {

    fun describe(
        minute: ParsedCronField,
        hour: ParsedCronField,
        dom: ParsedCronField,
        month: ParsedCronField,
        dow: ParsedCronField,
    ): String {
        val timePart = describeTime(minute, hour)
        val dateParts = listOfNotNull(
            if (dom.isWildcard) null else "on day ${formatFieldList(dom) { it.toString() }} of the month",
            if (month.isWildcard) null else "in ${formatFieldList(month) { MONTH_LABELS[it] }}",
            if (dow.isWildcard) null else formatFieldList(dow) { DOW_LABELS[it] },
        )
        return when {
            dateParts.isNotEmpty() -> "$timePart, ${dateParts.joinToString(", ")}"
            hour.isWildcard && minute.isEveryIntervalMinute -> timePart
            hour.isWildcard && !minute.isWildcard -> "$timePart, every hour"
            else -> "$timePart, every day"
        }
    }

    private fun describeTime(minute: ParsedCronField, hour: ParsedCronField): String {
        val singleMin = minute.items.singleOrNull()?.takeIf { it.effectiveStep == null }
        val singleHour = hour.items.singleOrNull()?.takeIf { it.effectiveStep == null }
        if (singleMin != null && singleHour != null) {
            val minAtom = singleMin.atom
            val hourAtom = singleHour.atom
            if (minAtom is CronAtom.Value && hourAtom is CronAtom.Value) {
                return "At ${pad2(hourAtom.value)}:${pad2(minAtom.value)}"
            }
            if (minAtom is CronAtom.Hash && hourAtom is CronAtom.Value) {
                return "At hashed minute past ${pad2(hourAtom.value)}:00"
            }
        }
        val minDesc = describeMinuteField(minute)
        val hourDesc = describeHourField(hour)
        return if (hourDesc == null) minDesc else "$minDesc, $hourDesc"
    }

    private fun describeMinuteField(minute: ParsedCronField): String {
        val single = minute.items.singleOrNull() ?: return "At minutes ${formatFieldList(minute) { it.toString() }}"
        val step = single.effectiveStep
        if (step != null) return describeSteppedMinute(single.atom, step)
        return when (val atom = single.atom) {
            is CronAtom.Wildcard -> "Every minute"
            is CronAtom.Hash -> "At hashed minute"
            is CronAtom.HashRange -> "At hashed minute (${atom.start}–${atom.end})"
            is CronAtom.Value -> "At minute ${pad2(atom.value)}"
            is CronAtom.ValueRange -> "Minutes ${atom.start}–${atom.end}"
        }
    }

    private fun describeSteppedMinute(atom: CronAtom, step: Int): String {
        val unit = if (step == 1) "minute" else "$step minutes"
        return when (atom) {
            is CronAtom.Wildcard -> if (step < MINUTES_PER_HOUR && MINUTES_PER_HOUR % step == 0) {
                "Every $unit"
            } else {
                val values = steppedValues(0, MINUTE_MAX, step)
                if (values.size == 1) {
                    "At minute ${pad2(values[0])}"
                } else {
                    "At minutes ${values.joinToString(", ") { pad2(it) }}"
                }
            }
            is CronAtom.Hash -> "Every $unit (hashed)"
            is CronAtom.HashRange -> "Every $unit (hashed ${atom.start}–${atom.end})"
            is CronAtom.ValueRange -> "Every $unit from minute ${atom.start} to ${atom.end}"
            is CronAtom.Value -> "Every $unit starting at minute ${atom.value}"
        }
    }

    private fun describeHourField(hour: ParsedCronField): String? {
        if (hour.isWildcard) return null
        val single = hour.items.singleOrNull() ?: return "during hours ${formatFieldList(hour) { "${pad2(it)}:00" }}"
        val step = single.effectiveStep
        if (step != null) return describeSteppedHour(single.atom, step)
        return when (val atom = single.atom) {
            is CronAtom.Wildcard -> null
            is CronAtom.Hash -> "at a hashed hour"
            is CronAtom.HashRange -> "between ${pad2(atom.start)}:00 and ${pad2(atom.end)}:59 (hashed)"
            is CronAtom.Value -> "past ${pad2(atom.value)}:00"
            is CronAtom.ValueRange -> "between ${pad2(atom.start)}:00 and ${pad2(atom.end)}:59"
        }
    }

    private fun describeSteppedHour(atom: CronAtom, step: Int): String {
        val unit = if (step == 1) "hour" else "$step hours"
        return when (atom) {
            is CronAtom.Wildcard -> if (step < HOURS_PER_DAY && HOURS_PER_DAY % step == 0) {
                "every $unit"
            } else {
                val values = steppedValues(0, HOUR_MAX, step)
                if (values.size == 1) {
                    "at hour ${pad2(values[0])}"
                } else {
                    "at hours ${values.joinToString(", ") { pad2(it) }}"
                }
            }
            is CronAtom.Hash -> "every $unit (hashed)"
            is CronAtom.HashRange ->
                "every $unit between ${pad2(atom.start)}:00 and ${pad2(atom.end)}:59 (hashed)"
            is CronAtom.ValueRange ->
                "every $unit between ${pad2(atom.start)}:00 and ${pad2(atom.end)}:59"
            is CronAtom.Value -> "every $unit starting at ${pad2(atom.value)}:00"
        }
    }

    private fun steppedValues(min: Int, max: Int, step: Int): List<Int> =
        generateSequence(min) { it + step }.takeWhile { it <= max }.toList()

    private fun formatFieldList(field: ParsedCronField, labelOf: (Int) -> String): String =
        field.items.joinToString(", ") { item ->
            val base = when (val atom = item.atom) {
                is CronAtom.Wildcard -> "every"
                is CronAtom.Hash -> "hashed"
                is CronAtom.HashRange -> "hashed ${labelOf(atom.start)}–${labelOf(atom.end)}"
                is CronAtom.Value -> labelOf(atom.value)
                is CronAtom.ValueRange -> "${labelOf(atom.start)}–${labelOf(atom.end)}"
            }
            item.effectiveStep?.let { "$base/$it" } ?: base
        }

    private fun pad2(value: Int): String = if (value < TWO_DIGIT_THRESHOLD) "0$value" else value.toString()
}
