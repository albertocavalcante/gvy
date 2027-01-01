// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.sources

import com.github.albertocavalcante.gvy.build.SourceArtifactResolver
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/**
 * Tests for SourceNavigationService.
 */
class SourceNavigationServiceTest {

    @TempDir
    lateinit var tempDir: Path

    @Nested
    inner class StatisticsTest {

        @Test
        fun `getStatistics returns expected keys`() {
            val service = SourceNavigationService()

            val stats = service.getStatistics()

            assertTrue(stats.containsKey("extractorStats"), "Should contain extractorStats key")
        }

        @Test
        fun `getStatistics returns correct types`() {
            val service = SourceNavigationService()

            val stats = service.getStatistics()

            assertTrue(stats["extractorStats"] is Map<*, *>, "extractorStats should be Map")
        }

        @Test
        fun `getStatistics starts with zero extracted jars`() {
            val service = SourceNavigationService()

            val stats = service.getStatistics()
            val extractorStats = stats["extractorStats"] as Map<*, *>

            assertTrue((extractorStats["extractedJars"] as Int) == 0, "Should start with 0 extracted jars")
        }
    }

    @Nested
    inner class SourceResultTest {

        @Test
        fun `SourceResult SourceLocation holds all data`() {
            val uri = URI.create("file:///test/Foo.java")
            val result = SourceNavigator.SourceResult.SourceLocation(
                uri = uri,
                className = "com.example.Foo",
                lineNumber = 42,
            )

            assertTrue(result.uri == uri)
            assertTrue(result.className == "com.example.Foo")
            assertTrue(result.lineNumber == 42)
        }

        @Test
        fun `SourceResult SourceLocation with default lineNumber`() {
            val uri = URI.create("file:///test/Bar.java")
            val result = SourceNavigator.SourceResult.SourceLocation(
                uri = uri,
                className = "com.example.Bar",
            )

            assertEquals(null, result.lineNumber, "Default lineNumber should be null")
        }

        @Test
        fun `SourceResult BinaryOnly includes reason`() {
            val uri = URI.create("jar:file:///test.jar!/Foo.class")
            val result = SourceNavigator.SourceResult.BinaryOnly(
                uri = uri,
                className = "com.example.Foo",
                reason = "No source available",
            )

            assertTrue(result.reason.isNotBlank())
            assertEquals("com.example.Foo", result.className)
        }
    }

    @Nested
    inner class NavigateToSourceTest {

        @Test
        fun `returns BinaryOnly for invalid jar URI scheme`(): Unit = runBlocking {
            val service = SourceNavigationService()

            // file: scheme is not a jar: URI
            val fileUri = URI.create("file:///some/path/Class.java")
            val result = service.navigateToSource(fileUri, "SomeClass")

            assertTrue(result is SourceNavigator.SourceResult.BinaryOnly)
            val binaryResult = result as SourceNavigator.SourceResult.BinaryOnly
            assertTrue(binaryResult.reason.contains("extract JAR path") || binaryResult.reason.contains("JDK"))
        }

        @Test
        fun `handles jrt URI for JDK classes`(): Unit = runBlocking {
            val service = SourceNavigationService()

            val jrtUri = URI.create("jrt:/java.base/java/util/Date.class")
            val result = service.navigateToSource(jrtUri, "java.util.Date")

            // Should delegate to JdkSourceResolver - result depends on src.zip availability
            assertNotNull(result)
            assertTrue(
                result is SourceNavigator.SourceResult.SourceLocation ||
                    result is SourceNavigator.SourceResult.BinaryOnly,
            )
        }

        @Test
        fun `returns BinaryOnly when jar path does not exist`(): Unit = runBlocking {
            val service = SourceNavigationService()

            val nonExistentJar = URI.create("jar:file:///nonexistent/lib.jar!/com/example/Foo.class")
            val result = service.navigateToSource(nonExistentJar, "com.example.Foo")

            assertTrue(result is SourceNavigator.SourceResult.BinaryOnly)
        }

        @Test
        fun `finds adjacent source JAR for local dependencies`(): Unit = runBlocking {
            // Create binary JAR and matching source JAR
            val libDir = tempDir.resolve("libs")
            Files.createDirectories(libDir)

            val binaryJar = libDir.resolve("mylib.jar")
            val sourceJar = libDir.resolve("mylib-sources.jar")

            createMinimalJar(binaryJar)
            createSourceJar(sourceJar, "com/example/MyClass.java", "package com.example; public class MyClass {}")

            val extractionDir = tempDir.resolve("extracted")
            val extractor = SourceJarExtractor(extractionDir)
            val service = SourceNavigationService(
                sourceExtractor = extractor,
            )

            val jarUri = URI.create("jar:file://${binaryJar.toAbsolutePath()}!/com/example/MyClass.class")
            val result = service.navigateToSource(jarUri, "com.example.MyClass")

            assertTrue(result is SourceNavigator.SourceResult.SourceLocation) {
                "Expected SourceLocation but got: $result"
            }
        }

        @Test
        fun `returns SourceLocation for groovy sources`(): Unit = runBlocking {
            val libDir = tempDir.resolve("libs")
            Files.createDirectories(libDir)

            val binaryJar = libDir.resolve("mylib.jar")
            val sourceJar = libDir.resolve("mylib-sources.jar")

            createMinimalJar(binaryJar)

            val groovySource = """
                package com.example

                class MyGroovy {
                }
            """.trimIndent()
            createSourceJar(sourceJar, "com/example/MyGroovy.groovy", groovySource)

            val extractionDir = tempDir.resolve("extracted")
            val extractor = SourceJarExtractor(extractionDir)
            val service = SourceNavigationService(sourceExtractor = extractor)

            val jarUri = URI.create("jar:file://${binaryJar.toAbsolutePath()}!/com/example/MyGroovy.class")
            val result = service.navigateToSource(jarUri, "com.example.MyGroovy")

            assertTrue(result is SourceNavigator.SourceResult.SourceLocation) {
                "Expected SourceLocation but got: $result"
            }
            val location = result as SourceNavigator.SourceResult.SourceLocation
            assertTrue(location.uri.toString().endsWith("MyGroovy.groovy"))
            assertEquals(3, location.lineNumber)
        }

        @Test
        fun `derives maven coordinates from gradle cache paths`(): Unit = runBlocking {
            val resolver = RecordingSourceArtifactResolver()
            val service = SourceNavigationService(sourceResolver = resolver)

            val jarPath = Paths.get(
                tempDir.toString(),
                ".gradle",
                "caches",
                "modules-2",
                "files-2.1",
                "com.lesfurets.jenkins.unit",
                "jenkins-pipeline-unit",
                "1.9",
                "abcdef",
                "jenkins-pipeline-unit-1.9.jar",
            )
            val jarUri = URI.create(
                "jar:file://${jarPath.toAbsolutePath()}!/com/lesfurets/jenkins/unit/DeclarativePipelineTest.class",
            )

            service.navigateToSource(jarUri, "com.lesfurets.jenkins.unit.declarative.DeclarativePipelineTest")

            assertEquals("com.lesfurets.jenkins.unit", resolver.groupId)
            assertEquals("jenkins-pipeline-unit", resolver.artifactId)
            assertEquals("1.9", resolver.version)
        }
    }

    @Nested
    inner class NavigateToMethodSourceTest {

        @Test
        fun `navigates to method line number in Java source`(): Unit = runBlocking {
            // Create a JAR with source code
            val libDir = tempDir.resolve("libs")
            Files.createDirectories(libDir)

            val binaryJar = libDir.resolve("mylib.jar")
            val sourceJar = libDir.resolve("mylib-sources.jar")

            createMinimalJar(binaryJar)

            // Create Java source with a method at a specific line
            val javaSource = """
                package com.example;

                public class MyClass {
                    public void doSomething() {
                        // Method body
                    }

                    public int calculate(int x) {
                        return x * 2;
                    }
                }
            """.trimIndent()
            createSourceJar(sourceJar, "com/example/MyClass.java", javaSource)

            val extractionDir = tempDir.resolve("extracted")
            val extractor = SourceJarExtractor(extractionDir)
            val service = SourceNavigationService(sourceExtractor = extractor)

            val jarUri = URI.create("jar:file://${binaryJar.toAbsolutePath()}!/com/example/MyClass.class")
            val result = service.navigateToMethodSource(jarUri, "com.example.MyClass", "doSomething")

            assertTrue(result is SourceNavigator.SourceResult.SourceLocation) {
                "Expected SourceLocation but got: $result"
            }
            val location = result as SourceNavigator.SourceResult.SourceLocation
            val lineNumber = assertNotNull(location.lineNumber, "Should have line number for method")
            assertTrue(lineNumber > 3, "Method should be after class declaration")
        }

        @Test
        fun `falls back to class-level navigation when method not found`(): Unit = runBlocking {
            val libDir = tempDir.resolve("libs")
            Files.createDirectories(libDir)

            val binaryJar = libDir.resolve("mylib.jar")
            val sourceJar = libDir.resolve("mylib-sources.jar")

            createMinimalJar(binaryJar)

            val javaSource = """
                package com.example;

                public class MyClass {
                    public void existingMethod() {
                    }
                }
            """.trimIndent()
            createSourceJar(sourceJar, "com/example/MyClass.java", javaSource)

            val extractionDir = tempDir.resolve("extracted")
            val extractor = SourceJarExtractor(extractionDir)
            val service = SourceNavigationService(sourceExtractor = extractor)

            val jarUri = URI.create("jar:file://${binaryJar.toAbsolutePath()}!/com/example/MyClass.class")
            // Try to navigate to a method that doesn't exist
            val result = service.navigateToMethodSource(jarUri, "com.example.MyClass", "nonExistentMethod")

            assertTrue(result is SourceNavigator.SourceResult.SourceLocation) {
                "Should fall back to class-level navigation"
            }
            val location = result as SourceNavigator.SourceResult.SourceLocation
            // Should return class-level location (no method-specific line)
            assertEquals("com.example.MyClass", location.className, "Should preserve class name on fallback")
        }

        @Test
        fun `returns BinaryOnly when source not available for method`(): Unit = runBlocking {
            val service = SourceNavigationService()

            // Use a non-existent JAR
            val jarUri = URI.create("jar:file:///nonexistent/lib.jar!/com/example/MyClass.class")
            val result = service.navigateToMethodSource(jarUri, "com.example.MyClass", "someMethod")

            assertTrue(result is SourceNavigator.SourceResult.BinaryOnly) {
                "Expected BinaryOnly when source not available"
            }
        }

        @Test
        fun `handles method overloads by name only`(): Unit = runBlocking {
            // Note: Current implementation matches by method name only (not signature)
            val libDir = tempDir.resolve("libs")
            Files.createDirectories(libDir)

            val binaryJar = libDir.resolve("mylib.jar")
            val sourceJar = libDir.resolve("mylib-sources.jar")

            createMinimalJar(binaryJar)

            val javaSource = """
                package com.example;

                public class MyClass {
                    public void add(int x) {
                    }

                    public void add(int x, int y) {
                    }
                }
            """.trimIndent()
            createSourceJar(sourceJar, "com/example/MyClass.java", javaSource)

            val extractionDir = tempDir.resolve("extracted")
            val extractor = SourceJarExtractor(extractionDir)
            val service = SourceNavigationService(sourceExtractor = extractor)

            val jarUri = URI.create("jar:file://${binaryJar.toAbsolutePath()}!/com/example/MyClass.class")
            val result = service.navigateToMethodSource(jarUri, "com.example.MyClass", "add")

            // With overloads, JavaSourceInspector returns null (ambiguous)
            // So we should fall back to class-level navigation
            assertTrue(result is SourceNavigator.SourceResult.SourceLocation)
            val location = result as SourceNavigator.SourceResult.SourceLocation
            assertEquals("com.example.MyClass", location.className)
        }

        @Test
        fun `works with JDK classes that have source available`(): Unit = runBlocking {
            val service = SourceNavigationService()

            // Test with a JDK class - result depends on src.zip availability
            val jrtUri = URI.create("jrt:/java.base/java/util/ArrayList.class")
            val result = service.navigateToMethodSource(jrtUri, "java.util.ArrayList", "add")

            assertNotNull(result, "Should return a result for JDK method")
            // Result type depends on whether src.zip is present
            assertTrue(
                result is SourceNavigator.SourceResult.SourceLocation ||
                    result is SourceNavigator.SourceResult.BinaryOnly,
            )
        }
    }

    @Nested
    inner class InstanceTest {

        @Test
        fun `multiple instances are independent`() {
            val service1 = SourceNavigationService()
            val service2 = SourceNavigationService()

            val stats1 = service1.getStatistics()
            val stats2 = service2.getStatistics()

            assertTrue(service1 !== service2, "Separate instances must not be the same reference")
            assertEquals(stats1, stats2)
        }
    }

    @Nested
    inner class RegexInjectionTest {

        @Test
        fun `findGroovyClassLineNumber handles dot in class name - regex injection via inner class`(): Unit =
            runBlocking {
                // Test case: Dot (.) in regex matches ANY character, not literal dot
                // This is a realistic scenario with inner classes
                val groovySource = """
                package com.example

                class MyClass {
                    // Wrong match: FooXBar (dot matches X)
                    static class FooXBar {
                    }

                    // Correct match: Foo.Bar (literal dot from inner class syntax)
                    static class Bar {
                    }
                }
                """.trimIndent()

                val libDir = tempDir.resolve("libs")
                Files.createDirectories(libDir)
                val binaryJar = libDir.resolve("test.jar")
                val sourceJar = libDir.resolve("test-sources.jar")
                createMinimalJar(binaryJar)
                createSourceJar(sourceJar, "com/example/MyClass.groovy", groovySource)

                val extractionDir = tempDir.resolve("extracted")
                val extractor = SourceJarExtractor(extractionDir)
                extractor.extractAndIndex(sourceJar)
                val sourcePath = extractor.findSourceForClass("com.example.MyClass")

                assertNotNull(sourcePath, "Source should be extracted")

                // Call the private method via reflection to test it directly
                val service = SourceNavigationService(sourceExtractor = extractor)
                val findMethod = service.javaClass.getDeclaredMethod(
                    "findGroovyClassLineNumber",
                    Path::class.java,
                    String::class.java,
                )
                findMethod.isAccessible = true

                // Looking for "Foo.Bar" - after fix, dot should be escaped and treated literally
                // Should NOT match "FooXBar" anymore (line 5)
                val lineNumber = findMethod.invoke(service, sourcePath, "Foo.Bar") as Int?

                // FIXED: Should NOT match "FooXBar" (which would be line 5)
                // The function extracts simple name "Bar" from "Foo.Bar" and matches class "Bar" on line 9
                // This is acceptable behavior - the key is it doesn't match "FooXBar"
                assertNotNull(lineNumber, "Should find class Bar")
                assertNotEquals(5, lineNumber, "FIXED: Should NOT match FooXBar on line 5")
                assertEquals(9, lineNumber, "Finds class Bar (simple name from Foo.Bar)")
            }

        @Test
        fun `findGroovyMethodLineNumber handles dot in method name - realistic regex injection`(): Unit = runBlocking {
            // Test case: Method name with dot treated as regex wildcard
            val groovySource = """
                package com.example

                class TestClass {
                    def testXmethod() {
                        println "wrong method"
                    }

                    def "test.method"() {
                        println "correct method"
                    }
                }
            """.trimIndent()

            val libDir = tempDir.resolve("libs")
            Files.createDirectories(libDir)
            val binaryJar = libDir.resolve("test.jar")
            val sourceJar = libDir.resolve("test-sources.jar")
            createMinimalJar(binaryJar)
            createSourceJar(sourceJar, "com/example/TestClass.groovy", groovySource)

            val extractionDir = tempDir.resolve("extracted")
            val extractor = SourceJarExtractor(extractionDir)
            extractor.extractAndIndex(sourceJar)
            val sourcePath = extractor.findSourceForClass("com.example.TestClass")

            assertNotNull(sourcePath, "Source should be extracted")

            val service = SourceNavigationService(sourceExtractor = extractor)
            val findMethod = service.javaClass.getDeclaredMethod(
                "findGroovyMethodLineNumber",
                Path::class.java,
                String::class.java,
            )
            findMethod.isAccessible = true

            // Looking for method "test.method" - after fix, dot should be escaped
            // Should NOT match "testXmethod" (line 3), should match quoted "test.method" (line 7) or return null
            val lineNumber = findMethod.invoke(service, sourcePath, "test.method") as Int?

            // FIXED: With escaped regex, it should either find the literal quoted method name
            // or return null if quoted methods aren't handled by the regex
            // The key is it should NOT match "testXmethod"
            if (lineNumber != null) {
                assertNotEquals(3, lineNumber, "FIXED: Should NOT match testXmethod due to escaped dot")
            }
            // Either finds line 7 (quoted method) or null (can't match quoted names) - both are acceptable
        }

        @Test
        fun `findGroovyMethodLineNumber handles star quantifier - catastrophic backtracking risk`(): Unit =
            runBlocking {
                // Test case: Asterisk (*) is a regex quantifier meaning "zero or more"
                // This demonstrates a security vulnerability
                val groovySource = """
                package com.example

                class TestClass {
                    def testMethod() {
                        println "decoy"
                    }

                    def testAnotherMethod() {
                        println "decoy 2"
                    }

                    def "test*" () {
                        println "actual target"
                    }
                }
                """.trimIndent()

                val libDir = tempDir.resolve("libs")
                Files.createDirectories(libDir)
                val binaryJar = libDir.resolve("test.jar")
                val sourceJar = libDir.resolve("test-sources.jar")
                createMinimalJar(binaryJar)
                createSourceJar(sourceJar, "com/example/TestClass.groovy", groovySource)

                val extractionDir = tempDir.resolve("extracted")
                val extractor = SourceJarExtractor(extractionDir)
                extractor.extractAndIndex(sourceJar)
                val sourcePath = extractor.findSourceForClass("com.example.TestClass")

                assertNotNull(sourcePath, "Source should be extracted")

                val service = SourceNavigationService(sourceExtractor = extractor)
                val findMethod = service.javaClass.getDeclaredMethod(
                    "findGroovyMethodLineNumber",
                    Path::class.java,
                    String::class.java,
                )
                findMethod.isAccessible = true

                // Looking for "test*" - after fix, * should be escaped and treated literally
                // Should NOT match "testMethod" anymore
                val lineNumber = findMethod.invoke(service, sourcePath, "test*") as Int?

                // FIXED: Should NOT match "testMethod" (line 3) with escaped asterisk
                // May find quoted method "test*" or return null - both acceptable
                if (lineNumber != null) {
                    assertNotEquals(3, lineNumber, "FIXED: Should NOT match testMethod with escaped asterisk")
                }
                // Either finds line 11 (quoted method) or null (can't match quoted names) - both acceptable
            }

        @Test
        fun `findGroovyMethodLineNumber handles plus quantifier - another regex injection`(): Unit = runBlocking {
            // Test case: Plus (+) is a regex quantifier meaning "one or more"
            val groovySource = """
                package com.example

                class TestClass {
                    def testMethod() {
                        println "will be matched incorrectly"
                    }

                    def "test+"() {
                        println "actual target with literal plus"
                    }
                }
            """.trimIndent()

            val libDir = tempDir.resolve("libs")
            Files.createDirectories(libDir)
            val binaryJar = libDir.resolve("test.jar")
            val sourceJar = libDir.resolve("test-sources.jar")
            createMinimalJar(binaryJar)
            createSourceJar(sourceJar, "com/example/TestClass.groovy", groovySource)

            val extractionDir = tempDir.resolve("extracted")
            val extractor = SourceJarExtractor(extractionDir)
            extractor.extractAndIndex(sourceJar)
            val sourcePath = extractor.findSourceForClass("com.example.TestClass")

            assertNotNull(sourcePath, "Source should be extracted")

            val service = SourceNavigationService(sourceExtractor = extractor)
            val findMethod = service.javaClass.getDeclaredMethod(
                "findGroovyMethodLineNumber",
                Path::class.java,
                String::class.java,
            )
            findMethod.isAccessible = true

            // Looking for "test+" - after fix, + should be escaped and treated literally
            // Should NOT match "testMethod" anymore
            val lineNumber = findMethod.invoke(service, sourcePath, "test+") as Int?

            // FIXED: Should NOT match "testMethod" (line 3) with escaped plus
            // May find quoted method "test+" or return null - both acceptable
            if (lineNumber != null) {
                assertNotEquals(3, lineNumber, "FIXED: Should NOT match testMethod with escaped plus")
            }
            // Either finds line 7 (quoted method) or null (can't match quoted names) - both acceptable
        }

        @Test
        fun `findPatternInGroovySource handles multiple block comments on same line`(): Unit = runBlocking {
            // Test case: Multiple block comments on the same line should ALL be stripped
            // Bug scenario: `def x /* c1 */ = foo /* c2 */ bar` only removes first comment
            val groovySource = """
                package com.example

                class TestClass {
                    // This line has TWO block comments, second one contains the class name
                    def x /* first comment */ = new /* TestClass */ Object()

                    // Real class should be found here
                    class InnerClass {
                    }
                }
            """.trimIndent()

            val libDir = tempDir.resolve("libs")
            Files.createDirectories(libDir)
            val binaryJar = libDir.resolve("test.jar")
            val sourceJar = libDir.resolve("test-sources.jar")
            createMinimalJar(binaryJar)
            createSourceJar(sourceJar, "com/example/TestClass.groovy", groovySource)

            val extractionDir = tempDir.resolve("extracted")
            val extractor = SourceJarExtractor(extractionDir)
            extractor.extractAndIndex(sourceJar)
            val sourcePath = extractor.findSourceForClass("com.example.TestClass")

            assertNotNull(sourcePath, "Source should be extracted")

            val service = SourceNavigationService(sourceExtractor = extractor)
            val findMethod = service.javaClass.getDeclaredMethod(
                "findGroovyClassLineNumber",
                Path::class.java,
                String::class.java,
            )
            findMethod.isAccessible = true

            // Looking for "TestClass" - with fix, should NOT match line 5 (inside second block comment)
            // Should match line 1 (class TestClass) or line 8 (class InnerClass - though looking for TestClass)
            val lineNumber = findMethod.invoke(service, sourcePath, "TestClass") as Int?

            // FIXED: The search for TestClass should find line 3 (class TestClass {...})
            // NOT line 5 (where TestClass appears inside /* TestClass */ block comment)
            assertNotNull(lineNumber, "Should find class TestClass")
            assertEquals(
                3,
                lineNumber,
                "Should find TestClass on line 3 (class declaration), NOT line 5 (in block comment)",
            )
        }

        @Test
        fun `decodes percent-encoded jar file URIs with spaces`(): Unit = runBlocking {
            val dirWithSpace = tempDir.resolve("dir with spaces")
            Files.createDirectories(dirWithSpace)
            val binaryJar = dirWithSpace.resolve("demo-1.0.0.jar")
            val sourcesJar = dirWithSpace.resolve("demo-1.0.0-sources.jar")
            createMinimalJar(binaryJar)
            createSourceJar(
                sourcesJar,
                "com/example/Spaced.java",
                "package com.example;\npublic class Spaced {}\n",
            )

            val extractor = SourceJarExtractor(tempDir.resolve("extracted"))
            val service = SourceNavigationService(
                sourceResolver = RecordingSourceArtifactResolver(),
                sourceExtractor = extractor,
            )
            val jarUri = URI.create("jar:${binaryJar.toUri()}!/com/example/Spaced.class")

            val result = service.navigateToSource(jarUri, "com.example.Spaced")
            assertTrue(
                result is SourceNavigator.SourceResult.SourceLocation,
                "Expected SourceLocation for percent-encoded jar URI, got: $result",
            )
        }

        @Test
        fun `navigateToSource extracts only the requested class and runs blocking IO on ioDispatcher`(): Unit =
            runBlocking {
                val libDir = Files.createDirectories(tempDir.resolve("lazy-libs"))
                val binaryJar = libDir.resolve("multi-1.0.jar")
                val sourceJar = libDir.resolve("multi-1.0-sources.jar")
                createMinimalJar(binaryJar)
                java.util.jar.JarOutputStream(Files.newOutputStream(sourceJar)).use { jar ->
                    listOf(
                        "com/example/Wanted.java" to "package com.example;\npublic class Wanted {}\n",
                        "com/example/SiblingA.java" to "package com.example;\npublic class SiblingA {}\n",
                        "com/example/SiblingB.java" to "package com.example;\npublic class SiblingB {}\n",
                    ).forEach { (entryPath, content) ->
                        jar.putNextEntry(java.util.jar.JarEntry(entryPath))
                        jar.write(content.toByteArray())
                        jar.closeEntry()
                    }
                }
                val ioThreadName = AtomicReference<String>()
                val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "source-nav-io-test")
                }
                try {
                    val extractionDir = tempDir.resolve("lazy-extracted")
                    val extractor = spyk(SourceJarExtractor(extractionDir))
                    every { extractor.extractClass(any(), any()) } answers {
                        ioThreadName.set(Thread.currentThread().name)
                        callOriginal()
                    }
                    val service = SourceNavigationService(
                        sourceResolver = RecordingSourceArtifactResolver(),
                        sourceExtractor = extractor,
                        ioDispatcher = ioExecutor.asCoroutineDispatcher(),
                    )
                    val jarUri = URI.create("jar:${binaryJar.toUri()}!/com/example/Wanted.class")

                    val result = service.navigateToSource(jarUri, "com.example.Wanted")

                    assertTrue(result is SourceNavigator.SourceResult.SourceLocation)
                    val observedThread = ioThreadName.get().orEmpty()
                    assertTrue(
                        observedThread.startsWith("source-nav-io-test"),
                        "Expected extraction on ioDispatcher thread, got: $observedThread",
                    )
                    val extractedFiles = Files.walk(extractionDir).use { stream ->
                        stream.filter { Files.isRegularFile(it) }.toList()
                    }
                    assertEquals(1, extractedFiles.size, "Only Wanted.java should be extracted: $extractedFiles")
                    assertTrue(extractedFiles.single().toString().endsWith("Wanted.java"))
                } finally {
                    ioExecutor.shutdownNow()
                }
            }
    }

    @Nested
    inner class DeriveCoordinatesTest {

        private fun simulatedWindowsPath(windowsPathString: String): Path {
            val segments = windowsPathString.split('\\').filter { it.isNotEmpty() && !it.endsWith(":") }
            val segmentPaths = segments.map { segment ->
                mockk<Path> {
                    every { this@mockk.toString() } returns segment
                }
            }
            return mockk<Path> {
                every { this@mockk.toString() } returns windowsPathString
                every { normalize() } returns this
                every { fileName } returns segmentPaths.last()
                every { iterator() } answers { segmentPaths.toMutableList().iterator() }
            }
        }

        @Test
        fun `derives coordinates from Windows m2 repository path with backslash separators`() {
            val service = SourceNavigationService()
            val winPath = simulatedWindowsPath(
                "C:\\Users\\dev\\.m2\\repository\\org\\apache\\groovy\\groovy\\4.0.15\\groovy-4.0.15.jar",
            )

            val coords = service.deriveCoordinates(winPath)

            assertEquals(
                SourceNavigationService.MavenCoordinates("org.apache.groovy", "groovy", "4.0.15"),
                coords,
            )
        }

        @Test
        fun `derives coordinates from Windows gradle caches path with backslash separators`() {
            val service = SourceNavigationService()
            val winPath = simulatedWindowsPath(
                "C:\\Users\\dev\\.gradle\\caches\\modules-2\\files-2.1\\" +
                    "org.apache.groovy\\groovy\\4.0.15\\abc123\\groovy-4.0.15.jar",
            )

            val coords = service.deriveCoordinates(winPath)

            assertEquals(
                SourceNavigationService.MavenCoordinates("org.apache.groovy", "groovy", "4.0.15"),
                coords,
            )
        }

        @Test
        fun `derives coordinates from POSIX m2 and gradle cache paths`() {
            val service = SourceNavigationService()
            val m2Path = Path.of(
                "/home/dev/.m2/repository/org/apache/groovy/groovy/4.0.15/groovy-4.0.15.jar",
            )
            val gradlePath = Path.of(
                "/home/dev/.gradle/caches/modules-2/files-2.1/org.apache.groovy/groovy/4.0.15/hash/groovy-4.0.15.jar",
            )

            assertEquals(
                SourceNavigationService.MavenCoordinates("org.apache.groovy", "groovy", "4.0.15"),
                service.deriveCoordinates(m2Path),
            )
            assertEquals(
                SourceNavigationService.MavenCoordinates("org.apache.groovy", "groovy", "4.0.15"),
                service.deriveCoordinates(gradlePath),
            )
        }

        @Test
        fun `derives coordinates when group contains repository or caches segment`() {
            val service = SourceNavigationService()
            val m2Path = Path.of(
                "/home/dev/.m2/repository/com/example/caches/my-lib/2.1.0/my-lib-2.1.0.jar",
            )

            assertEquals(
                SourceNavigationService.MavenCoordinates("com.example.caches", "my-lib", "2.1.0"),
                service.deriveCoordinates(m2Path),
            )
        }

        @Test
        fun `falls back to filename coordinates outside Maven and Gradle repositories`() {
            val service = SourceNavigationService()
            val winPath = simulatedWindowsPath("C:\\libs\\demo-1.2.3.jar")

            assertEquals(
                SourceNavigationService.MavenCoordinates("demo", "demo", "1.2.3"),
                service.deriveCoordinates(winPath),
            )
        }
    }

    private fun createMinimalJar(path: Path) {
        java.util.jar.JarOutputStream(Files.newOutputStream(path)).use { jar ->
            val manifestEntry = java.util.jar.JarEntry("META-INF/MANIFEST.MF")
            jar.putNextEntry(manifestEntry)
            jar.write("Manifest-Version: 1.0\n".toByteArray())
            jar.closeEntry()
        }
    }

    private fun createSourceJar(path: Path, entryPath: String, content: String) {
        java.util.jar.JarOutputStream(Files.newOutputStream(path)).use { jar ->
            val entry = java.util.jar.JarEntry(entryPath)
            jar.putNextEntry(entry)
            jar.write(content.toByteArray())
            jar.closeEntry()
        }
    }

    private class RecordingSourceArtifactResolver : SourceArtifactResolver {
        var groupId: String? = null
        var artifactId: String? = null
        var version: String? = null
        override val cacheDir: Path = Paths.get(System.getProperty("java.io.tmpdir"))

        override suspend fun resolveSourceJar(groupId: String, artifactId: String, version: String): Path? {
            this.groupId = groupId
            this.artifactId = artifactId
            this.version = version
            return null
        }

        override fun isSourcesCached(groupId: String, artifactId: String, version: String): Boolean = false
    }
}
