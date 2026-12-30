// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URLClassLoader
import java.nio.file.Path
import kotlin.test.assertFailsWith

/**
 * Unit tests for ClasspathService.
 * Verifies that the service can load and reflect on JDK and Groovy classes.
 */
class ClasspathServiceTest {

    private lateinit var classpathService: ClasspathService

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() {
        classpathService = ClasspathService(defaultIndex())
    }

    @Test
    fun `should load java_lang_String and extract methods`() {
        val methods = classpathService.getMethods("java.lang.String")

        assertThat(methods).isNotEmpty
        assertThat(methods.map { it.name }).contains(
            "substring",
            "length",
            "toUpperCase",
            "toLowerCase",
            "indexOf",
        )

        // Verify method signatures
        val substring = methods.find { it.name == "substring" && it.parameters.size == 1 }
        assertThat(substring).isNotNull
        assertThat(substring?.returnType).isEqualTo("String")
        assertThat(substring?.isPublic).isTrue
    }

    @Test
    fun `should load java_util_List and extract methods`() {
        val methods = classpathService.getMethods("java.util.List")

        assertThat(methods).isNotEmpty
        assertThat(methods.map { it.name }).contains(
            "add",
            "get",
            "size",
            "remove",
            "clear",
        )

        // Verify 'add' method
        val add = methods.find { it.name == "add" && it.parameters.size == 1 }
        assertThat(add).isNotNull
        assertThat(add?.returnType).isEqualTo("boolean")
    }

    @Test
    fun `should include default methods like forEach for ArrayList`() {
        val methods = classpathService.getMethods("java.util.ArrayList")

        val forEach = methods.find { it.name == "forEach" }
        assertThat(forEach).isNotNull
        assertThat(forEach?.parameters).contains("Consumer")
    }

    @Test
    fun `should include default methods like forEach for List interface`() {
        val methods = classpathService.getMethods("java.util.List")

        val forEach = methods.find { it.name == "forEach" }
        assertThat(forEach).isNotNull
        assertThat(forEach?.parameters).contains("Consumer")
    }

    @Test
    fun `should distinguish static and instance methods`() {
        val methods = classpathService.getMethods("java.lang.Integer")

        // Instance method
        val toString = methods.find { it.name == "toString" && it.parameters.isEmpty() }
        assertThat(toString?.isStatic).isFalse

        // Static method
        val parseInt = methods.find { it.name == "parseInt" && it.parameters.size == 1 }
        assertThat(parseInt?.isStatic).isTrue
    }

    @Test
    fun `should return empty list for non-existent class`() {
        val methods = classpathService.getMethods("com.example.NonExistentClass")

        assertThat(methods).isEmpty()
    }

    @Test
    fun `should load class by name`() {
        val stringClass = classpathService.loadClass("java.lang.String")

        assertThat(stringClass).isNotNull
        assertThat(stringClass?.name).isEqualTo("java.lang.String")
    }

    @Test
    fun `should return null for non-existent class when loading`() {
        val nonExistent = classpathService.loadClass("com.example.NonExistentClass")

        assertThat(nonExistent).isNull()
    }

    @Test
    fun `should filter public methods only`() {
        val methods = classpathService.getMethods("java.lang.String")

        // All returned methods should be public
        assertThat(methods.filter { !it.isPublic }).isEmpty()
    }

    @Test
    fun `should index classes from classpath`(): Unit = runBlocking {
        classpathService.indexAllClasses()

        val results = classpathService.findClassesByPrefix("String")
        assertThat(results).isNotEmpty
    }

    @Test
    fun `should find classes by prefix case-insensitive`(): Unit = runBlocking {
        classpathService.indexAllClasses()

        val results = classpathService.findClassesByPrefix("str")

        assertThat(results).isNotEmpty
        assertThat(results.map { it.simpleName }).anyMatch { it.startsWith("Str", ignoreCase = true) }
    }

    @Test
    fun `should return multiple class variants for same simple name`(): Unit = runBlocking {
        classpathService.indexAllClasses()

        // Some class names appear in multiple packages (e.g., various "List", "String", etc. implementations)
        val results = classpathService.findClassesByPrefix("Assert")

        assertThat(results).isNotEmpty
        assertThat(results).hasSizeGreaterThan(1) // Multiple " Assert" classes exist
    }

    @Test
    fun `should limit results by maxResults parameter`(): Unit = runBlocking {
        classpathService.indexAllClasses()
        val results = classpathService.findClassesByPrefix("", maxResults = 10)

        assertThat(results).hasSizeLessThanOrEqualTo(10)
    }

    @Test
    fun `returns the first maxResults classes ordered by simple name then qualified name`(): Unit = runBlocking {
        val service = ClasspathService(widgetVariants())

        assertThat(namesOf(service.findClassesByPrefix("Widget", maxResults = 3))).containsExactly(
            "com.one.WidgetA",
            "com.two.WidgetA",
            "com.one.WidgetB",
        )
    }

    @Test
    fun `qualified lookups return the first maxResults classes by qualified name`(): Unit = runBlocking {
        val service = ClasspathService(widgetVariants())

        assertThat(namesOf(service.findClassesByQualifiedPrefix("com.", maxResults = 3))).containsExactly(
            "com.one.WidgetA",
            "com.one.WidgetB",
            "com.one.WidgetC",
        )
    }

    @Test
    fun `should return sorted results by simple name`(): Unit = runBlocking {
        classpathService.indexAllClasses()

        val results = classpathService.findClassesByPrefix("String")

        // Results should be sorted alphabetically
        val names = results.map { it.simpleName }
        assertThat(names).isSorted
    }

    @Test
    fun `should return deterministic class variants`() {
        val index = ClassNameIndex.of(
            listOf(
                IndexedClass("List", "java.util.List"),
                IndexedClass("List", "java.awt.List"),
                IndexedClass("List", "java.util.List"),
                IndexedClass("Map", "java.util.Map"),
            ),
        )

        assertThat(namesOf(index.findBySimpleNamePrefix("List", 50))).containsExactly(
            "java.awt.List",
            "java.util.List",
        )
        assertThat(namesOf(index.findBySimpleNamePrefix("Map", 50))).containsExactly("java.util.Map")
    }

    @Test
    fun `uses provided classpath index`(): Unit = runBlocking {
        val fakeIndex = FakeClasspathIndex(
            listOf(
                IndexedClass("Fake", "com.example.Fake"),
                IndexedClass("Fake", "com.example.Fake"),
                IndexedClass("Fake", "com.other.Fake"),
            ),
        )
        val service = ClasspathService(fakeIndex)

        val results = service.findClassesByPrefix("Fake")

        assertThat(results.map { it.fullName }).containsExactly(
            "com.example.Fake",
            "com.other.Fake",
        )
    }

    @Test
    fun `passes classpath entries to indexer`(): Unit = runBlocking {
        val root = tempDir.resolve("entries")
        val first = root.resolve("first")
        val second = root.resolve("second")

        root.toFile().mkdirs()
        first.toFile().mkdirs()
        second.toFile().mkdirs()

        val fakeIndex = RecordingClasspathIndex()
        val service = ClasspathService(fakeIndex)

        service.updateClasspath(listOf(first, second))
        service.indexAllClasses()

        assertThat(fakeIndex.entries).containsExactly(first.toString(), second.toString())
    }

    @Test
    fun `a failed class index build is retried by the next lookup`(): Unit = runBlocking {
        val service = ClasspathService(FailingOnceClasspathIndex(listOf(IndexedClass("Fake", "com.example.Fake"))))

        assertThat(service.findClassesByPrefix("Fake")).isEmpty()
        assertThat(namesOf(service.findClassesByPrefix("Fake"))).containsExactly("com.example.Fake")
    }

    @Test
    fun `a cancelled class index build propagates CancellationException and retries on the next lookup`(): Unit =
        runBlocking {
            val service = ClasspathService(
                CancellingOnceClasspathIndex(listOf(IndexedClass("Fake", "com.example.Fake"))),
            )

            assertFailsWith<CancellationException> {
                service.findClassesByPrefix("Fake")
            }
            assertThat(namesOf(service.findClassesByPrefix("Fake"))).containsExactly("com.example.Fake")
        }

    @Test
    fun `uses classloader urls when classpath entries are empty`(): Unit = runBlocking {
        val root = tempDir.resolve("loader")
        val first = root.resolve("first")
        val second = root.resolve("second")

        root.toFile().mkdirs()
        first.toFile().mkdirs()
        second.toFile().mkdirs()

        val fakeIndex = RecordingClasspathIndex()
        val loader = object : URLClassLoader(arrayOf(first.toUri().toURL(), second.toUri().toURL()), null) {
            var closeCount = 0
            override fun close() {
                closeCount++
                super.close()
            }
        }
        val service = ClasspathService.withInitialLoader(fakeIndex, loader)
        try {
            service.indexAllClasses()
            assertThat(fakeIndex.entries).containsExactly(first.toString(), second.toString())
            assertThat(loader.closeCount).isZero()
        } finally {
            service.close()
        }
        assertThat(loader.closeCount).isEqualTo(1)
    }

    @Test
    fun `leasing rejects a non-generation-aware custom reflection provider`() {
        val reflection = RecordingClasspathReflection()
        val service = ClasspathService(defaultIndex(), reflection)
        try {
            assertThat(
                org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) {
                    service.acquireClasspath()
                }.message,
            ).contains("custom reflection provider")
        } finally {
            service.close()
        }
    }

    @Test
    fun `uses provided reflection for methods`() {
        val reflection = RecordingClasspathReflection()
        val service = ClasspathService(defaultIndex(), reflection)

        service.getMethods("java.lang.String")

        assertThat(reflection.methodCalls).containsExactly("java.lang.String")
    }

    @Test
    fun `uses provided reflection for class loading`() {
        val reflection = RecordingClasspathReflection().apply {
            loadResult = String::class.java
        }
        val service = ClasspathService(defaultIndex(), reflection)

        val loaded = service.loadClass("java.lang.String")

        assertThat(loaded).isEqualTo(String::class.java)
        assertThat(reflection.loadCalls).containsExactly("java.lang.String")
    }

    @Test
    fun `findClassesByPrefix returns classes in deterministic order across multiple calls`(): Unit = runBlocking {
        val fakeIndex = FakeClasspathIndex(
            listOf(
                IndexedClass("List", "java.util.List"),
                IndexedClass("List", "java.awt.List"),
                IndexedClass("List", "org.example.List"),
                IndexedClass("String", "java.lang.String"),
                IndexedClass("String", "com.example.String"),
            ),
        )
        val service = ClasspathService(fakeIndex)

        // Call findClassesByPrefix multiple times and verify order is always the same
        val firstCall = service.findClassesByPrefix("List")
        val secondCall = service.findClassesByPrefix("List")
        val thirdCall = service.findClassesByPrefix("List")

        // Verify all calls return the same order
        assertThat(firstCall).isEqualTo(secondCall)
        assertThat(secondCall).isEqualTo(thirdCall)

        // Verify the order is alphabetically sorted by fully qualified name
        val fullNames = firstCall.map { it.fullName }
        assertThat(fullNames).containsExactly(
            "java.awt.List",
            "java.util.List",
            "org.example.List",
        )
    }

    @Test
    fun `findClassesByPrefix returns classes alphabetically sorted by fully qualified name`(): Unit = runBlocking {
        val fakeIndex = FakeClasspathIndex(
            listOf(
                IndexedClass("Map", "java.util.Map"),
                IndexedClass("Map", "java.awt.image.renderable.RenderableImageProducer.Map"),
                IndexedClass("Map", "com.example.Map"),
                IndexedClass("String", "java.lang.String"),
                IndexedClass("String", "org.example.String"),
                IndexedClass("String", "com.acme.String"),
            ),
        )
        val service = ClasspathService(fakeIndex)

        val mapResults = service.findClassesByPrefix("Map")
        val stringResults = service.findClassesByPrefix("String")

        // Verify Map classes are sorted alphabetically by fully qualified name
        assertThat(mapResults.map { it.fullName }).containsExactly(
            "com.example.Map",
            "java.awt.image.renderable.RenderableImageProducer.Map",
            "java.util.Map",
        )

        // Verify String classes are sorted alphabetically by fully qualified name
        assertThat(stringResults.map { it.fullName }).containsExactly(
            "com.acme.String",
            "java.lang.String",
            "org.example.String",
        )
    }

    @Test
    fun `ClassNameIndex sorts class variants for deterministic iteration`() {
        // Classes in random order
        val index = ClassNameIndex.of(
            listOf(
                IndexedClass("List", "java.util.List"),
                IndexedClass("List", "org.example.List"),
                IndexedClass("List", "java.awt.List"),
                IndexedClass("List", "com.acme.List"),
                IndexedClass("Map", "java.util.Map"),
                IndexedClass("Map", "com.example.Map"),
            ),
        )

        // Verify List variants are sorted alphabetically
        assertThat(namesOf(index.findBySimpleNamePrefix("List", 50))).containsExactly(
            "com.acme.List",
            "java.awt.List",
            "java.util.List",
            "org.example.List",
        )

        // Verify Map variants are sorted alphabetically
        assertThat(namesOf(index.findBySimpleNamePrefix("Map", 50))).containsExactly(
            "com.example.Map",
            "java.util.Map",
        )

        // Verify qualified names are sorted alphabetically
        assertThat(namesOf(index.findByQualifiedPrefix("java.", 50))).containsExactly(
            "java.awt.List",
            "java.util.List",
            "java.util.Map",
        )
    }

    @Test
    fun `binary-search prefix lookups match case-insensitive natural ordering across mixed-case names`() {
        val entries = listOf(
            IndexedClass("STRING_CONST", "com.z.STRING_CONST"),
            IndexedClass("StringBuilder", "java.lang.StringBuilder"),
            IndexedClass("String", "java.lang.String"),
            IndexedClass("stringHelper", "com.a.stringHelper"),
            IndexedClass("str_util", "com.b.str_util"),
            IndexedClass("Stream", "java.util.stream.Stream"),
            IndexedClass("Alpha", "com.a.Alpha"),
            IndexedClass("alpha_beta", "com.b.alpha_beta"),
            IndexedClass("Zeta", "org.z.Zeta"),
        )
        val index = ClassNameIndex.of(entries)

        assertThat(namesOf(index.findBySimpleNamePrefix("str", 50))).containsExactly(
            "com.z.STRING_CONST",
            "java.util.stream.Stream",
            "java.lang.String",
            "java.lang.StringBuilder",
            "com.b.str_util",
            "com.a.stringHelper",
        )
        assertThat(namesOf(index.findBySimpleNamePrefix("STR", 2))).containsExactly(
            "com.z.STRING_CONST",
            "java.util.stream.Stream",
        )
        assertThat(namesOf(index.findBySimpleNamePrefix("missing", 50))).isEmpty()
        assertThat(namesOf(index.findByQualifiedPrefix("COM.", 3))).containsExactly(
            "com.a.Alpha",
            "com.a.stringHelper",
            "com.b.alpha_beta",
        )
        assertThat(namesOf(index.findByQualifiedPrefix("", 2))).containsExactly(
            "com.a.Alpha",
            "com.a.stringHelper",
        )
    }
}

private fun namesOf(classes: List<ClassInfo>): List<String> = classes.map { it.fullName }

/** Simple names `WidgetA`, `WidgetB` and `WidgetC`, two packages each, out of order. */
private fun widgetVariants(): ClasspathIndex = FakeClasspathIndex(
    listOf(
        IndexedClass("WidgetC", "com.two.WidgetC"),
        IndexedClass("WidgetA", "com.two.WidgetA"),
        IndexedClass("WidgetB", "com.one.WidgetB"),
        IndexedClass("WidgetA", "com.one.WidgetA"),
        IndexedClass("WidgetC", "com.one.WidgetC"),
        IndexedClass("WidgetB", "com.two.WidgetB"),
    ),
)

private fun defaultIndex(): ClasspathIndex = FakeClasspathIndex(
    listOf(
        IndexedClass("StringArbitrary", "com.example.StringArbitrary"),
        IndexedClass("String", "java.lang.String"),
        IndexedClass("Stringable", "com.example.Stringable"),
        IndexedClass("Assert", "org.assertj.core.api.Assert"),
        IndexedClass("Assert", "org.junit.Assert"),
    ),
)

private class FakeClasspathIndex(private val entries: List<IndexedClass>) : ClasspathIndex {
    override fun index(classpathEntries: List<String>): List<IndexedClass> = entries
}

private class FailingOnceClasspathIndex(private val entries: List<IndexedClass>) : ClasspathIndex {
    private var failed = false

    override fun index(classpathEntries: List<String>): List<IndexedClass> {
        if (!failed) {
            failed = true
            error("unreadable classpath entry")
        }
        return entries
    }
}

private class CancellingOnceClasspathIndex(private val entries: List<IndexedClass>) : ClasspathIndex {
    private var cancelled = false

    override fun index(classpathEntries: List<String>): List<IndexedClass> {
        if (!cancelled) {
            cancelled = true
            throw CancellationException("indexing cancelled")
        }
        return entries
    }
}

private class RecordingClasspathIndex : ClasspathIndex {
    val entries = mutableListOf<String>()

    override fun index(classpathEntries: List<String>): List<IndexedClass> {
        entries.clear()
        entries.addAll(classpathEntries)
        return emptyList()
    }
}

private class RecordingClasspathReflection : ClasspathReflection {
    val methodCalls = mutableListOf<String>()
    val loadCalls = mutableListOf<String>()
    var loadResult: Class<*>? = null

    override fun getMethods(className: String): List<ReflectedMethod> {
        methodCalls.add(className)
        return emptyList()
    }

    override fun getFields(className: String): List<ReflectedField> = emptyList()

    override fun loadClass(className: String): Class<*>? {
        loadCalls.add(className)
        return loadResult
    }
}
