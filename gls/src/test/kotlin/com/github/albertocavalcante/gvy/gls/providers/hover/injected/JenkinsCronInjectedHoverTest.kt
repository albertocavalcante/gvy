// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover.injected

import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JenkinsCronInjectedHoverTest {

    private suspend fun hoverCron(
        code: String,
        marker: String,
        isJenkinsFile: Boolean = true,
    ): com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel? {
        val offset = code.indexOf(marker)
        require(offset >= 0) { "Marker '$marker' not found in: $code" }
        val index = TextIndex(code)
        val context = InjectedHoverContext(
            sourceText = code,
            utf16Offset = offset,
            position = index.positionOf(offset),
            isInComment = false,
            isInString = true,
            isJenkinsFile = isJenkinsFile,
            textIndex = index,
        )
        return JenkinsCronInjectedHover.provideHover(context)
    }

    @Test
    fun `aliases @daily, @hourly, and @weekly produce valid schedule cards`(): Unit = runTest {
        val daily = assertNotNull(hoverCron("triggers { cron('@daily') }", "@daily"))
        assertEquals(HoverSymbolKind.JENKINS_DECLARATIVE_DIRECTIVE, daily.kind)
        assertEquals("Jenkins trigger", daily.provenance?.container)
        assertEquals("cron", daily.provenance?.tags?.single()?.label)
        assertEquals(BadgeTone.ORIGIN_PILL, daily.provenance?.tags?.single()?.tone)
        assertEquals("text", daily.signature.language)
        assertContains(daily.semanticNotes.single { it.label == "Schedule" }.value.lowercase(), "day")

        val hourly = assertNotNull(hoverCron("triggers { cron('@hourly') }", "@hourly"))
        assertContains(hourly.semanticNotes.single { it.label == "Schedule" }.value.lowercase(), "hour")

        val weekly = assertNotNull(hoverCron("triggers { cron('@weekly') }", "@weekly"))
        assertContains(weekly.semanticNotes.single { it.label == "Schedule" }.value.lowercase(), "week")
    }

    @Test
    fun `Jenkins hash syntax H, H_slash_15, and H range with step explain schedules and note hash behavior`(): Unit =
        runTest {
            val weekday = assertNotNull(hoverCron("triggers { cron('H 4 * * 1-5') }", "H 4"))
            val weekdaySchedule = weekday.semanticNotes.single { it.label == "Schedule" }.value
            assertContains(weekdaySchedule, "04:00")
            assertContains(weekdaySchedule, "Mon")
            assertContains(weekdaySchedule, "Fri")
            assertTrue(
                weekday.semanticNotes.any { it.value.contains("Hash (H) spreads execution") },
                "Expected hash explanation note in ${weekday.semanticNotes}",
            )

            val poll = assertNotNull(hoverCron("triggers { pollSCM('H/15 * * * *') }", "H/15"))
            val pollSchedule = poll.semanticNotes.single { it.label == "Schedule" }.value
            assertContains(pollSchedule, "15 minutes")
            assertTrue(poll.semanticNotes.any { it.value.contains("Hash (H) spreads execution") })

            val complex = assertNotNull(hoverCron("triggers { cron('H(0-29)/10 9-17 * * 1-5') }", "H(0-29)"))
            val complexSchedule = complex.semanticNotes.single { it.label == "Schedule" }.value
            assertContains(complexSchedule, "10 minutes")
            assertContains(complexSchedule, "09:00")
            assertContains(complexSchedule, "17")
            assertContains(complexSchedule, "Mon")
            assertContains(complexSchedule, "Fri")
        }

    @Test
    fun `multi-line triple-quoted cron with TZ header on first line and comments is parsed accurately`(): Unit =
        runTest {
            val code = """
                triggers {
                    cron('''TZ=America/New_York
                        # Nightly build in Eastern Time
                        H 4 * * 1-5
                        H 12 * * 6,7
                    ''')
                }
            """.trimIndent()

            val model = assertNotNull(hoverCron(code, "H 4 * * 1-5"))
            assertEquals("cron", model.provenance?.tags?.single()?.label)
            assertEquals("`America/New_York`", model.semanticNotes.single { it.label == "Timezone" }.value)
            val schedule = model.semanticNotes.single { it.label == "Schedule" }.value
            assertContains(schedule, "04:00")
            assertContains(schedule, "12:00")
        }

    @Test
    fun `invalid field count, out-of-range hour, bad step, and invalid alias produce invalid cron cards`(): Unit =
        runTest {
            val badFieldCount = assertNotNull(hoverCron("triggers { cron('0 4 * *') }", "0 4"))
            assertEquals("invalid cron", badFieldCount.provenance?.tags?.single()?.label)
            assertEquals(BadgeTone.WARNING, badFieldCount.provenance?.tags?.single()?.tone)
            assertContains(badFieldCount.semanticNotes.single { it.label == "Syntax error" }.value, "5 fields")

            val badHour = assertNotNull(hoverCron("triggers { cron('0 25 * * *') }", "25"))
            assertEquals("invalid cron", badHour.provenance?.tags?.single()?.label)
            assertContains(badHour.semanticNotes.single { it.label == "Syntax error" }.value.lowercase(), "hour")

            val badStep = assertNotNull(hoverCron("triggers { cron('*/0 * * * *') }", "*/0"))
            assertEquals("invalid cron", badStep.provenance?.tags?.single()?.label)
            assertContains(badStep.semanticNotes.single { it.label == "Syntax error" }.value.lowercase(), "step")

            val badAlias = assertNotNull(hoverCron("triggers { cron('@bogus') }", "@bogus"))
            assertEquals("invalid cron", badAlias.provenance?.tags?.single()?.label)
            assertContains(badAlias.semanticNotes.single { it.label == "Syntax error" }.value, "@bogus")
        }

    @Test
    fun `non-cron strings and non-Jenkins files return null`(): Unit = runTest {
        assertNull(hoverCron("triggers { echo('H 4 * * 1-5') }", "H 4"))
        assertNull(hoverCron("def s = 'H 4 * * 1-5'", "H 4"))
        assertNull(hoverCron("triggers { cron('H 4 * * 1-5') }", "H 4", isJenkinsFile = false))
    }

    @Test
    fun `reversed ranges, invalid timezone, and multi-line cap at three schedules are handled`(): Unit = runTest {
        val reversed = assertNotNull(hoverCron("triggers { cron('0 17-9 * * *') }", "17-9"))
        assertEquals("invalid cron", reversed.provenance?.tags?.single()?.label)

        val badTz = assertNotNull(hoverCron("triggers { cron('''TZ=Not/AZone\n@daily''') }", "@daily"))
        assertEquals("invalid cron", badTz.provenance?.tags?.single()?.label)
        assertContains(badTz.semanticNotes.single { it.label == "Syntax error" }.value.lowercase(), "timezone")

        val fourLines = """
            triggers {
                cron('''
                    0 1 * * *
                    0 2 * * *
                    0 3 * * *
                    0 4 * * *
                ''')
            }
        """.trimIndent()
        val capped = assertNotNull(hoverCron(fourLines, "0 2 * * *"))
        val schedule = capped.semanticNotes.single { it.label == "Schedule" }.value
        assertContains(schedule, "01:00")
        assertContains(schedule, "03:00")
        assertContains(schedule, "+1 more")
    }

    @Test
    fun `strict ASCII digits, boundary checks, Jenkins hash widths, and numeric-only fields`(): Unit = runTest {
        val invalidInputs = listOf(
            "+0 4 * * *",
            "*/+5 * * * *",
            "\u0660 4 * * *",
            "H(50-10) * * * *",
            "H/0 * * * *",
            "H(0-5)/10 * * * *",
            "0/0 * * * *",
            "5/10 * * * *",
            "60 4 * * *",
            "0 4 32 * *",
            "0 4 * 13 *",
            "0 4 * * 8",
            "0 0 H/29 * *",
            "0 0 * * H/8",
            "0 4 * * MON-FRI",
            "0 4 * JAN *",
            "@DAILY",
        )
        for (expr in invalidInputs) {
            val res = assertNotNull(hoverCron("triggers { cron('$expr') }", expr), "Expected card for $expr")
            assertEquals("invalid cron", res.provenance?.tags?.single()?.label, "Expected invalid for $expr")
        }

        val domHashMax = assertNotNull(hoverCron("triggers { cron('0 0 H/28 * *') }", "H/28"))
        assertEquals("cron", domHashMax.provenance?.tags?.single()?.label)

        val dowHashMax = assertNotNull(hoverCron("triggers { cron('0 0 * * H/7') }", "H/7"))
        assertEquals("cron", dowHashMax.provenance?.tags?.single()?.label)

        val monSun = assertNotNull(hoverCron("triggers { cron('0 4 * * 1-7') }", "1-7"))
        assertEquals("cron", monSun.provenance?.tags?.single()?.label)
        assertContains(monSun.semanticNotes.single { it.label == "Schedule" }.value, "Mon–Sun")

        val rangeStep = assertNotNull(hoverCron("triggers { cron('5-59/10 * * * *') }", "5-59/10"))
        assertEquals("cron", rangeStep.provenance?.tags?.single()?.label)

        val exactHashWidth = assertNotNull(hoverCron("triggers { cron('H(0-5)/6 * * * *') }", "H(0-5)/6"))
        assertEquals("cron", exactHashWidth.provenance?.tags?.single()?.label)
    }

    @Test
    fun `field-relative step descriptions, hash step 1, and stepped hour ranges render accurately`(): Unit = runTest {
        val wideWildcardStep = assertNotNull(hoverCron("triggers { cron('*/100 * * * *') }", "*/100"))
        assertEquals(
            "At minute 00, every hour",
            wideWildcardStep.semanticNotes.single { it.label == "Schedule" }.value,
        )

        val unevenMinStep = assertNotNull(hoverCron("triggers { cron('*/45 * * * *') }", "*/45"))
        assertEquals(
            "At minutes 00, 45, every hour",
            unevenMinStep.semanticNotes.single { it.label == "Schedule" }.value,
        )

        val unevenHourStep = assertNotNull(hoverCron("triggers { cron('0 */10 * * *') }", "*/10"))
        assertEquals(
            "At minute 00, at hours 00, 10, 20, every day",
            unevenHourStep.semanticNotes.single { it.label == "Schedule" }.value,
        )

        val wideHourStep = assertNotNull(hoverCron("triggers { cron('0 */25 * * *') }", "*/25"))
        assertEquals(
            "At minute 00, at hour 00, every day",
            wideHourStep.semanticNotes.single { it.label == "Schedule" }.value,
        )

        val evenHourStep = assertNotNull(hoverCron("triggers { cron('0 */6 * * *') }", "*/6"))
        assertEquals(
            "At minute 00, every 6 hours, every day",
            evenHourStep.semanticNotes.single { it.label == "Schedule" }.value,
        )

        val hourly = assertNotNull(hoverCron("triggers { cron('0 * * * *') }", "0 *"))
        assertEquals("At minute 00, every hour", hourly.semanticNotes.single { it.label == "Schedule" }.value)

        val hashStepOne = assertNotNull(hoverCron("triggers { cron('H/1 * * * *') }", "H/1"))
        assertEquals("At hashed minute, every hour", hashStepOne.semanticNotes.single { it.label == "Schedule" }.value)

        val hashHourStepOne = assertNotNull(hoverCron("triggers { cron('0 H/1 * * *') }", "H/1"))
        assertEquals(
            "At minute 00, at a hashed hour, every day",
            hashHourStepOne.semanticNotes.single { it.label == "Schedule" }.value,
        )

        val wildcardStepOne = assertNotNull(hoverCron("triggers { cron('*/1 * * * *') }", "*/1"))
        assertEquals("Every minute", wildcardStepOne.semanticNotes.single { it.label == "Schedule" }.value)

        val steppedHour = assertNotNull(hoverCron("triggers { cron('0 9-17/2 * * *') }", "9-17/2"))
        val steppedSchedule = steppedHour.semanticNotes.single { it.label == "Schedule" }.value
        assertContains(steppedSchedule, "09:00")
        assertContains(steppedSchedule, "17:59")
        assertContains(steppedSchedule, "2 hours")
    }

    @Test
    fun `TZ placement and TimeZone validation, Groovy escapes, and parenthesis-free named spec`(): Unit = runTest {
        val estTz = assertNotNull(hoverCron("triggers { cron('TZ=EST\\n@daily') }", "@daily"))
        assertEquals("cron", estTz.provenance?.tags?.single()?.label)
        assertEquals("`EST`", estTz.semanticNotes.single { it.label == "Timezone" }.value)

        val offsetTz = assertNotNull(hoverCron("triggers { cron('TZ=+05:30\\n@daily') }", "@daily"))
        assertEquals("invalid cron", offsetTz.provenance?.tags?.single()?.label)

        val commentBeforeTz = assertNotNull(hoverCron("triggers { cron('# comment\\nTZ=UTC\\n@daily') }", "@daily"))
        assertEquals("invalid cron", commentBeforeTz.provenance?.tags?.single()?.label)

        val blankBeforeTz = assertNotNull(hoverCron("triggers { cron('\\nTZ=UTC\\n@daily') }", "@daily"))
        assertEquals("invalid cron", blankBeforeTz.provenance?.tags?.single()?.label)

        val dupTz = assertNotNull(hoverCron("triggers { cron('TZ=UTC\\nTZ=EST\\n@daily') }", "@daily"))
        assertEquals("invalid cron", dupTz.provenance?.tags?.single()?.label)

        val afterSchedTz = assertNotNull(hoverCron("triggers { cron('@daily\\nTZ=UTC') }", "@daily"))
        assertEquals("invalid cron", afterSchedTz.provenance?.tags?.single()?.label)

        // Groovy `\s` and octal `\110` ('H') escapes
        val slashS = assertNotNull(hoverCron("""triggers { cron('H\s4\s*\s*\s*') }""", "4"))
        assertEquals("cron", slashS.provenance?.tags?.single()?.label)
        assertContains(slashS.semanticNotes.single { it.label == "Schedule" }.value, "04:00")

        val octalH = assertNotNull(hoverCron("""triggers { cron('\110 4 * * *') }""", "110"))
        assertEquals("cron", octalH.provenance?.tags?.single()?.label)
        assertContains(octalH.semanticNotes.single { it.label == "Schedule" }.value, "04:00")

        // Parenthesis-free named call `cron spec: '...'`
        val unparenSpec = assertNotNull(hoverCron("triggers { cron spec: 'H 4 * * *' }", "H 4"))
        assertEquals("cron", unparenSpec.provenance?.tags?.single()?.label)
        assertNull(hoverCron("triggers { cron\nspec: 'H 4 * * *' }", "H 4"))
    }

    @Test
    fun `call-site guards, parenthesis-less cron, named spec, oversized guard, and link neutralization`(): Unit =
        runTest {
            val noParens = assertNotNull(hoverCron("triggers { cron 'H 4 * * *' }", "H 4"))
            assertEquals("cron", noParens.provenance?.tags?.single()?.label)

            val namedSpec = assertNotNull(hoverCron("triggers { cron(spec: 'H 4 * * *') }", "H 4"))
            assertEquals("cron", namedSpec.provenance?.tags?.single()?.label)

            assertNull(hoverCron("foo.cron('H 4 * * *')", "H 4"))
            assertNull(hoverCron("scheduler.\ncron('H 4 * * *')", "H 4"))
            assertNull(hoverCron("// note cron\n'H 4 * * *'", "H 4"))
            assertNull(hoverCron("cron\n'H 4 * * *'", "H 4"))

            val hugeCron = "# " + "a".repeat(JenkinsCronInjectedHover.MAX_CRON_EXPRESSION_LENGTH + 10) + "\n@daily"
            val skipped = assertNotNull(hoverCron("triggers { cron('''$hugeCron''') }", "aaa"))
            assertEquals("cron", skipped.provenance?.tags?.single()?.label)
            assertContains(skipped.semanticNotes.single { it.label == "Status" }.value, "2048")

            val tzInject = assertNotNull(
                hoverCron("triggers { cron('''TZ=[Click](https://evil.example)\n@daily''') }", "@daily"),
            )
            val tzErr = tzInject.semanticNotes.single { it.label == "Syntax error" }.value
            assertContains(tzErr, "`[Click](https://evil.example)`")

            val aliasInject = assertNotNull(hoverCron("triggers { cron('@[Click](https://evil.example)') }", "Click"))
            val aliasErr = aliasInject.semanticNotes.single { it.label == "Syntax error" }.value
            assertContains(aliasErr, "`@[Click](https://evil.example)`")
        }

    @Test
    fun `partial argument expressions return null while empty and comment-only schedules show disabled`(): Unit =
        runTest {
            assertNull(hoverCron("triggers { cron('H ' + hour + ' * * *') }", "H "))
            assertNull(hoverCron("triggers { cron('H '.trim()) }", "H "))
            assertNull(hoverCron("triggers { cron('H '?.trim()) }", "H "))
            assertNull(hoverCron("triggers { cron('H '[0..3]) }", "H "))
            assertNull(hoverCron("triggers { cron 'H ' + hour }", "H "))
            assertNull(hoverCron("triggers { cron 'H '.trim() }", "H "))
            assertNull(hoverCron("triggers { cron ''\n  .concat('H 4 * * *') }", "''"))

            val trailingComment = assertNotNull(hoverCron("triggers { cron('H 4 * * *' /* nightly */) }", "H 4"))
            assertEquals("cron", trailingComment.provenance?.tags?.single()?.label)

            val multilineAfterCall = assertNotNull(hoverCron("triggers { cron('H 4 * * *') /* multi\nline */ }", "H 4"))
            assertEquals("cron", multilineAfterCall.provenance?.tags?.single()?.label)

            val multilineInsideParen =
                assertNotNull(hoverCron("triggers { cron('H 4 * * *' /* multi\nline */) }", "H 4"))
            assertEquals("cron", multilineInsideParen.provenance?.tags?.single()?.label)

            val multilineUnparen = assertNotNull(
                hoverCron("triggers {\n  cron 'H 4 * * *' /* multi\nline */\n  echo 'done'\n}", "H 4"),
            )
            assertEquals("cron", multilineUnparen.provenance?.tags?.single()?.label)

            val emptyPoll = assertNotNull(hoverCron("triggers { pollSCM('') }", "''"))
            assertEquals("cron", emptyPoll.provenance?.tags?.single()?.label)
            assertEquals(
                "No active schedules (disabled)",
                emptyPoll.semanticNotes.single { it.label == "Schedule" }.value,
            )

            val blankCron = assertNotNull(hoverCron("triggers { cron('   ') }", "   "))
            assertEquals("cron", blankCron.provenance?.tags?.single()?.label)
            assertEquals(
                "No active schedules (disabled)",
                blankCron.semanticNotes.single { it.label == "Schedule" }.value,
            )

            val commentOnly = assertNotNull(hoverCron("triggers { cron('# disabled\\n# H 4 * * *') }", "disabled"))
            assertEquals("cron", commentOnly.provenance?.tags?.single()?.label)
            assertEquals(
                "No active schedules (disabled)",
                commentOnly.semanticNotes.single { it.label == "Schedule" }.value,
            )

            val tzCommentOnly = assertNotNull(hoverCron("triggers { cron('TZ=UTC\\n# disabled') }", "disabled"))
            assertEquals("cron", tzCommentOnly.provenance?.tags?.single()?.label)
            assertEquals(
                "No active schedules (disabled)",
                tzCommentOnly.semanticNotes.single { it.label == "Schedule" }.value,
            )
            assertEquals("`UTC`", tzCommentOnly.semanticNotes.single { it.label == "Timezone" }.value)
        }
}
