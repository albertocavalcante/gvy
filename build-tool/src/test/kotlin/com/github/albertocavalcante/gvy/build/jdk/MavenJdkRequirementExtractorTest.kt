// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.build.jdk

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class MavenJdkRequirementExtractorTest {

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

    @Test
    fun `should extract release from maven-compiler-plugin`() {
        writePom(
            """
                <build>
                    <plugins>
                        <plugin>
                            <groupId>org.apache.maven.plugins</groupId>
                            <artifactId>maven-compiler-plugin</artifactId>
                            <version>3.11.0</version>
                            <configuration>
                                <release>21</release>
                            </configuration>
                        </plugin>
                    </plugins>
                </build>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        assertEquals(21, found.requirement.targetVersion)
        assertEquals(RequirementSource.MAVEN_RELEASE_PROPERTY, found.requirement.source)
    }

    @Test
    fun `should extract source and target from maven-compiler-plugin`() {
        writePom(
            """
                <build>
                    <plugins>
                        <plugin>
                            <groupId>org.apache.maven.plugins</groupId>
                            <artifactId>maven-compiler-plugin</artifactId>
                            <version>3.11.0</version>
                            <configuration>
                                <source>11</source>
                                <target>17</target>
                            </configuration>
                        </plugin>
                    </plugins>
                </build>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        assertEquals(11, found.requirement.sourceVersion)
        assertEquals(17, found.requirement.targetVersion)
        assertEquals(RequirementSource.MAVEN_COMPILER_PLUGIN, found.requirement.source)
    }

    @Test
    fun `should extract from maven compiler properties`() {
        writePom(
            """
                <properties>
                    <maven.compiler.source>11</maven.compiler.source>
                    <maven.compiler.target>11</maven.compiler.target>
                </properties>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        assertEquals(11, found.requirement.sourceVersion)
        assertEquals(11, found.requirement.targetVersion)
        assertEquals(RequirementSource.MAVEN_SOURCE_TARGET_PROPERTY, found.requirement.source)
    }

    @Test
    fun `should extract from maven compiler release property`() {
        writePom(
            """
                <properties>
                    <maven.compiler.release>17</maven.compiler.release>
                </properties>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        assertEquals(17, found.requirement.targetVersion)
        assertEquals(RequirementSource.MAVEN_RELEASE_PROPERTY, found.requirement.source)
    }

    @Test
    fun `should handle 1_8 version format`() {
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
    }

    @Test
    fun `should extract from pluginManagement`() {
        writePom(
            """
                <build>
                    <pluginManagement>
                        <plugins>
                            <plugin>
                                <artifactId>maven-compiler-plugin</artifactId>
                                <configuration>
                                    <source>17</source>
                                    <target>17</target>
                                </configuration>
                            </plugin>
                        </plugins>
                    </pluginManagement>
                </build>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        assertEquals(17, found.requirement.sourceVersion)
        assertEquals(17, found.requirement.targetVersion)
    }

    @Test
    fun `should return NotConfigured when no JDK config found`() {
        writePom(
            """
                <dependencies>
                    <dependency>
                        <groupId>org.apache.groovy</groupId>
                        <artifactId>groovy</artifactId>
                        <version>4.0.0</version>
                    </dependency>
                </dependencies>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.NotConfigured)
    }

    @Test
    fun `should return NotConfigured when no pom file exists`() {
        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.NotConfigured)
    }

    @Test
    fun `plugin config should take precedence over properties`() {
        writePom(
            """
                <properties>
                    <maven.compiler.source>11</maven.compiler.source>
                    <maven.compiler.target>11</maven.compiler.target>
                </properties>
                <build>
                    <plugins>
                        <plugin>
                            <groupId>org.apache.maven.plugins</groupId>
                            <artifactId>maven-compiler-plugin</artifactId>
                            <configuration>
                                <release>21</release>
                            </configuration>
                        </plugin>
                    </plugins>
                </build>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        // Plugin release takes precedence
        assertEquals(21, found.requirement.targetVersion)
        assertEquals(RequirementSource.MAVEN_RELEASE_PROPERTY, found.requirement.source)
    }

    @Test
    fun `should find config in pluginManagement when not in direct plugins`() {
        writePom(
            """
                <build>
                    <pluginManagement>
                        <plugins>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-compiler-plugin</artifactId>
                                <configuration>
                                    <source>17</source>
                                    <target>17</target>
                                </configuration>
                            </plugin>
                        </plugins>
                    </pluginManagement>
                </build>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        assertEquals(17, found.requirement.sourceVersion)
        assertEquals(17, found.requirement.targetVersion)
        assertEquals(RequirementSource.MAVEN_COMPILER_PLUGIN, found.requirement.source)
    }

    @Test
    fun `should prefer direct plugins over pluginManagement`() {
        writePom(
            """
                <build>
                    <plugins>
                        <plugin>
                            <groupId>org.apache.maven.plugins</groupId>
                            <artifactId>maven-compiler-plugin</artifactId>
                            <configuration>
                                <source>21</source>
                                <target>21</target>
                            </configuration>
                        </plugin>
                    </plugins>
                    <pluginManagement>
                        <plugins>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-compiler-plugin</artifactId>
                                <configuration>
                                    <source>11</source>
                                    <target>11</target>
                                </configuration>
                            </plugin>
                        </plugins>
                    </pluginManagement>
                </build>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        // Should use direct plugins config (21), not pluginManagement (11)
        assertEquals(21, found.requirement.sourceVersion)
        assertEquals(21, found.requirement.targetVersion)
    }

    // Priority tests
    @Test
    fun `release property should take precedence over source and target properties`() {
        writePom(
            """
                <properties>
                    <maven.compiler.source>11</maven.compiler.source>
                    <maven.compiler.target>11</maven.compiler.target>
                    <maven.compiler.release>17</maven.compiler.release>
                </properties>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        // release should take precedence
        assertEquals(17, found.requirement.targetVersion)
        assertEquals(11, found.requirement.sourceVersion)
        assertEquals(RequirementSource.MAVEN_RELEASE_PROPERTY, found.requirement.source)
    }

    @Test
    fun `plugin release config should take precedence over property source and target`() {
        writePom(
            """
                <properties>
                    <maven.compiler.source>11</maven.compiler.source>
                    <maven.compiler.target>11</maven.compiler.target>
                </properties>
                <build>
                    <plugins>
                        <plugin>
                            <groupId>org.apache.maven.plugins</groupId>
                            <artifactId>maven-compiler-plugin</artifactId>
                            <configuration>
                                <release>21</release>
                            </configuration>
                        </plugin>
                    </plugins>
                </build>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        // Plugin release should override property source/target
        assertEquals(21, found.requirement.targetVersion)
        assertEquals(RequirementSource.MAVEN_RELEASE_PROPERTY, found.requirement.source)
    }

    @Test
    fun `plugin source and target should take precedence over properties`() {
        writePom(
            """
                <properties>
                    <maven.compiler.source>8</maven.compiler.source>
                    <maven.compiler.target>8</maven.compiler.target>
                </properties>
                <build>
                    <plugins>
                        <plugin>
                            <groupId>org.apache.maven.plugins</groupId>
                            <artifactId>maven-compiler-plugin</artifactId>
                            <configuration>
                                <source>17</source>
                                <target>17</target>
                            </configuration>
                        </plugin>
                    </plugins>
                </build>
            """.trimIndent(),
        )

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        // Plugin config should override properties
        assertEquals(17, found.requirement.sourceVersion)
        assertEquals(17, found.requirement.targetVersion)
        assertEquals(RequirementSource.MAVEN_COMPILER_PLUGIN, found.requirement.source)
    }

    // Real file from pipeline-library
    @Test
    fun `should extract from real pipeline-library pom xml`() {
        Files.writeString(tempDir.resolve("pom.xml"), PIPELINE_LIBRARY_POM)

        val result = extractor.extract(tempDir)

        assertTrue(result is JdkRequirementResult.Found)
        val found = result as JdkRequirementResult.Found
        // Should extract Java 8 from legacy 1.8 properties
        assertEquals(8, found.requirement.sourceVersion)
        assertEquals(8, found.requirement.targetVersion)
        // The source should correctly report MAVEN_SOURCE_TARGET_PROPERTY since the actual
        // values come from properties (maven.compiler.source/target), not from plugin config.
        // The plugin only has compilerId config, not source/target/release.
        assertEquals(RequirementSource.MAVEN_SOURCE_TARGET_PROPERTY, found.requirement.source)
    }

    private companion object {
        private val PIPELINE_LIBRARY_POM = """
            <?xml version="1.0" encoding="UTF-8"?>
            <project xmlns="http://maven.apache.org/POM/4.0.0"
                     xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                     xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/maven-v4_0_0.xsd">
              <modelVersion>4.0.0</modelVersion>
              <groupId>io.jenkins.infra</groupId>
              <artifactId>pipeline-library</artifactId>
              <version>0.0.1</version>
              <name>Jenkins Pipeline Shared Library</name>
              <description>Pipeline Shared Library containing utility steps.</description>
              <url>https://github.com/jenkins-infra/pipeline-library</url>

              <licenses>
                <license>
                  <name>MIT License</name>
                  <url>http://opensource.org/licenses/MIT</url>
                </license>
              </licenses>

              <scm>
                <connection>scm:git:git://github.com/jenkins-infra/pipeline-library.git</connection>
                <developerConnection>scm:git:ssh://git@github.com/jenkins-infra/pipeline-library.git</developerConnection>
              </scm>

              <properties>
                <maven.compiler.source>1.8</maven.compiler.source>
                <maven.compiler.target>1.8</maven.compiler.target>
                <!-- Dependency versions -->
                <jenkins-pipeline-unit.version>1.30</jenkins-pipeline-unit.version>
                <groovy-eclipse-compiler.version>3.7.0</groovy-eclipse-compiler.version>
              </properties>

              <dependencies>
                <dependency>
                  <groupId>org.codehaus.groovy</groupId>
                  <artifactId>groovy-all</artifactId>
                  <version>3.0.18</version>
                  <type>pom</type>
                  <scope>test</scope>
                </dependency>
              </dependencies>

              <build>
                <plugins>
                  <plugin>
                    <groupId>org.codehaus.groovy</groupId>
                    <artifactId>groovy-eclipse-compiler</artifactId>
                    <version>3.7.0</version>
                    <extensions>true</extensions>
                  </plugin>
                  <plugin>
                    <groupId>org.apache.maven.plugins</groupId>
                    <artifactId>maven-compiler-plugin</artifactId>
                    <version>3.14.1</version>
                    <configuration>
                      <compilerId>groovy-eclipse-compiler</compilerId>
                      <includes>
                        <include>src/**/*.groovy</include>
                        <include>test/**/*.groovy</include>
                        <include>vars/**.*.groovy</include>
                      </includes>
                    </configuration>
                    <dependencies>
                      <dependency>
                        <groupId>org.codehaus.groovy</groupId>
                        <artifactId>groovy-eclipse-batch</artifactId>
                        <version>3.0.8-01</version>
                      </dependency>
                      <dependency>
                        <groupId>org.codehaus.groovy</groupId>
                        <artifactId>groovy-eclipse-compiler</artifactId>
                        <version>3.7.0</version>
                      </dependency>
                    </dependencies>
                  </plugin>
                </plugins>
              </build>
            </project>
        """.trimIndent()
    }
}
