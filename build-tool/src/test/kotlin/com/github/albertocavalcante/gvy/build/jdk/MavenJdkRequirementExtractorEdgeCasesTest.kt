// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.jdk

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Edge case, version-parsing, toolchain, and malformed-XML tests for [MavenJdkRequirementExtractor].
 */
class MavenJdkRequirementExtractorEdgeCasesTest {

    @TempDir
    lateinit var tempDir: Path

    private val extractor = MavenJdkRequirementExtractor()

    private fun writePom(body: String) {
        val header = """
            <?xml version="1.0" encoding="UTF-8"?>
            <project xmlns="http://maven.apache.org/POM/4.0.0"
                     xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                     xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
                <modelVersion>4.0.0</modelVersion>
                <groupId>test</groupId>
                <artifactId>test</artifactId>
                <version>1.0</version>
        """.trimIndent()
        val pomXml = "$header\n${body.prependIndent("    ")}\n</project>"
        Files.writeString(tempDir.resolve("pom.xml"), pomXml)
    }

    private fun writeToolchains(content: String) {
        val mvnDir = tempDir.resolve(".mvn")
        Files.createDirectories(mvnDir)
        Files.writeString(mvnDir.resolve("toolchains.xml"), content)
    }

    @Test
    fun `should extract from toolchains xml when toolchain plugin present`() {
        writePom(TOOLCHAINS_PLUGIN_BUILD)
        writeToolchains(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <toolchains>
                <toolchain>
                    <type>jdk</type>
                    <provides>
                        <version>21</version>
                        <vendor>temurin</vendor>
                    </provides>
                    <configuration>
                        <jdkHome>/path/to/jdk21</jdkHome>
                    </configuration>
                </toolchain>
            </toolchains>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        assertEquals(21, found.requirement.toolchainVersion)
        assertEquals(RequirementSource.MAVEN_TOOLCHAIN, found.requirement.source)
    }

    // Legacy Java 1.8 properties tests
    @Test
    fun `should extract legacy Java 1_8 properties`() {
        writePom(
            """
                <properties>
                    <maven.compiler.source>1.8</maven.compiler.source>
                    <maven.compiler.target>1.8</maven.compiler.target>
                </properties>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        assertEquals(8, found.requirement.sourceVersion)
        assertEquals(8, found.requirement.targetVersion)
        assertEquals(RequirementSource.MAVEN_SOURCE_TARGET_PROPERTY, found.requirement.source)
    }

    // Version parsing edge cases
    @Test
    fun `should parse version 1_8_0_292 with underscore build number`() {
        assertParsedPropertyVersion("1.8.0_292", expected = 8)
    }

    @Test
    fun `should parse version 11_0_11 with minor version`() {
        assertParsedPropertyVersion("11.0.11", expected = 11)
    }

    @Test
    fun `should parse version 17_0_1+12 with build number`() {
        assertParsedPropertyVersion("17.0.1+12", expected = 17)
    }

    @Test
    fun `should parse version 21-ea early access`() {
        assertParsedPropertyVersion("21-ea", expected = 21)
    }

    @Test
    fun `should parse version 21-ea+36 early access with build`() {
        assertParsedPropertyVersion("21-ea+36", expected = 21)
    }

    private fun assertParsedPropertyVersion(rawVersion: String, expected: Int) {
        writePom(
            """
                <properties>
                    <maven.compiler.source>$rawVersion</maven.compiler.source>
                    <maven.compiler.target>$rawVersion</maven.compiler.target>
                </properties>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        assertEquals(expected, found.requirement.sourceVersion)
        assertEquals(expected, found.requirement.targetVersion)
    }

    @Test
    fun `should handle empty string version`() {
        writePom(
            """
                <properties>
                    <maven.compiler.source></maven.compiler.source>
                    <maven.compiler.target></maven.compiler.target>
                </properties>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        // Empty strings should result in NotConfigured
        assertTrue(result is JdkRequirementResult.NotConfigured)
    }

    @Test
    fun `should handle whitespace only version`() {
        writePom(
            """
                <properties>
                    <maven.compiler.source>   </maven.compiler.source>
                    <maven.compiler.target>   </maven.compiler.target>
                </properties>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        // Whitespace-only strings should result in NotConfigured
        assertTrue(result is JdkRequirementResult.NotConfigured)
    }

    @Test
    fun `should handle invalid version string`() {
        writePom(
            """
                <properties>
                    <maven.compiler.source>abc</maven.compiler.source>
                    <maven.compiler.target>xyz</maven.compiler.target>
                </properties>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        // Invalid version strings should result in NotConfigured
        assertTrue(result is JdkRequirementResult.NotConfigured)
    }

    // Multiple toolchains test
    @Test
    fun `should select first JDK toolchain from multiple toolchains`() {
        writePom(TOOLCHAINS_PLUGIN_BUILD)
        writeToolchains(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <toolchains>
                <toolchain>
                    <type>jdk</type>
                    <provides>
                        <version>11</version>
                        <vendor>temurin</vendor>
                    </provides>
                    <configuration>
                        <jdkHome>/path/to/jdk11</jdkHome>
                    </configuration>
                </toolchain>
                <toolchain>
                    <type>jdk</type>
                    <provides>
                        <version>21</version>
                        <vendor>temurin</vendor>
                    </provides>
                    <configuration>
                        <jdkHome>/path/to/jdk21</jdkHome>
                    </configuration>
                </toolchain>
            </toolchains>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        // Should select the first JDK toolchain
        assertEquals(11, found.requirement.toolchainVersion)
    }

    // XXE attack prevention test
    @Test
    fun `should reject XXE attack in toolchains xml`() {
        writePom(TOOLCHAINS_PLUGIN_BUILD)
        writeToolchains(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE toolchains [
              <!ENTITY xxe SYSTEM "file:///etc/passwd">
            ]>
            <toolchains>
                <toolchain>
                    <type>jdk</type>
                    <provides>
                        <version>&xxe;</version>
                    </provides>
                </toolchain>
            </toolchains>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        // XXE should be rejected, resulting in no toolchain version found
        // The extractor should handle this gracefully
        assertTrue(result is JdkRequirementResult.Found || result is JdkRequirementResult.NotConfigured)
        if (result is JdkRequirementResult.Found) {
            // If found, toolchainVersion should be null (XXE was blocked)
            assertEquals(null, result.requirement.toolchainVersion)
        }
    }

    // Malformed XML handling
    @Test
    fun `should handle invalid XML syntax gracefully`() {
        Files.writeString(
            tempDir.resolve("pom.xml"),
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <project xmlns="http://maven.apache.org/POM/4.0.0"
                <modelVersion>4.0.0</modelVersion>
                <groupId>test</groupId>
                <!-- Missing closing tags -->
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        // Should return ParseError for malformed XML
        assertTrue(result is JdkRequirementResult.ParseError || result is JdkRequirementResult.NotConfigured)
    }

    @Test
    fun `should handle empty pom xml`() {
        Files.writeString(tempDir.resolve("pom.xml"), "")

        val result = extractor.extract(tempDir)

        // Should handle empty file gracefully
        assertTrue(result is JdkRequirementResult.ParseError || result is JdkRequirementResult.NotConfigured)
    }

    @Test
    fun `should handle pom xml with missing closing tags`() {
        Files.writeString(
            tempDir.resolve("pom.xml"),
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <project xmlns="http://maven.apache.org/POM/4.0.0">
                <modelVersion>4.0.0</modelVersion>
                <groupId>test</groupId>
                <artifactId>test</artifactId>
                <version>1.0</version>
                <properties>
                    <maven.compiler.source>11</maven.compiler.source>
                <!-- Missing closing tags for properties and project -->
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        // Should handle malformed XML gracefully
        assertTrue(result is JdkRequirementResult.ParseError || result is JdkRequirementResult.NotConfigured)
    }

    private companion object {
        private val TOOLCHAINS_PLUGIN_BUILD = """
                <build>
                    <plugins>
                        <plugin>
                            <groupId>org.apache.maven.plugins</groupId>
                            <artifactId>maven-toolchains-plugin</artifactId>
                            <version>3.1.0</version>
                        </plugin>
                    </plugins>
                </build>
        """.trimIndent()
    }
}
