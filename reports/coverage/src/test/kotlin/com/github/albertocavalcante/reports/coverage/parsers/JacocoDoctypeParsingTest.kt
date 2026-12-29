// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.reports.coverage.parsers

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class JacocoDoctypeParsingTest {

    @Test
    fun `parseReportFile parses real JaCoCo XML containing DOCTYPE declaration`(@TempDir tempDir: Path) {
        val srcFile = tempDir.resolve("src/main/groovy/com/example/Foo.groovy")
        Files.createDirectories(srcFile.parent)
        Files.writeString(srcFile, "package com.example\nclass Foo { int bar() { 1 } }\n")

        val reportXml = tempDir.resolve("jacoco.xml")
        Files.writeString(
            reportXml,
            """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <!DOCTYPE report PUBLIC "-//JACOCO//DTD Report 1.1//EN" "report.dtd">
            <report name="sample">
              <package name="com/example">
                <sourcefile name="Foo.groovy">
                  <line nr="2" mi="0" ci="1" mb="0" cb="0"/>
                </sourcefile>
              </package>
            </report>
            """.trimIndent(),
        )

        val coverage = JacocoParser.parseReportFile(reportXml.toFile(), tempDir.toFile())

        assertEquals(1, coverage.size, "Real JaCoCo XML with DOCTYPE must parse cleanly")
        assertEquals(listOf(2), coverage.single().lines.filter { it.covered }.map { it.line })
    }
}
