// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxFeatures
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersion
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFinding
import com.github.albertocavalcante.groovyparser.api.syntax.VersionSyntaxFindingKind
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Over the whole table: a warning is surfaced only for a construct recorded to change its meaning. */
class VersionMeaningTableTest {
    @Test
    fun `every feature with a reason is classified`() {
        val (changing, other) = GroovySyntaxFeatures.all
            .filter { it.meaningDiffersReason != null }
            .partition { it.changesMeaning }

        assertEquals(setOf("var-declaration", "record"), changing.map { it.id }.toSet())
        assertEquals(setOf("inner-class-new"), other.map { it.id }.toSet())
    }

    @Test
    fun `a finding is reportable when the target rejects it or reads it differently`() {
        val targets = listOf(GroovySyntaxVersion.V2_4, GroovySyntaxVersion.V3_0, GroovySyntaxVersion.V4_0)
        GroovySyntaxFeatures.all.forEach { feature ->
            targets.forEach { target ->
                val kind = feature.kindFor(target) ?: return@forEach
                val finding = VersionSyntaxFinding(
                    featureId = feature.id,
                    kind = kind,
                    compilesSince = feature.compilesSince,
                    meaningSince = feature.meaningSince,
                    meaningDiffersReason = feature.meaningDiffersReason,
                    startLine = 1,
                    startColumn = 1,
                    endLine = 1,
                    endColumn = 2,
                )
                val expected = kind == VersionSyntaxFindingKind.UNSUPPORTED || feature.changesMeaning

                assertEquals(expected, finding.isReportable(), "${feature.id} on $target")
            }
        }
    }
}
