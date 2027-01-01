// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.compilation

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.gvy.gls.indexing.WorkspaceSymbolIndex
import com.github.albertocavalcante.gvy.gls.worker.WorkerSession
import com.github.albertocavalcante.gvy.gls.worker.WorkerSessionManager
import com.github.albertocavalcante.gvy.semantics.db.GroovySemanticDB
import com.github.albertocavalcante.nativeapi.DEFAULT_MAX_NESTING
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseOutcome
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.lang.ref.Reference
import java.lang.ref.WeakReference
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The workspace compile gives each file the sources it refers to, not the whole workspace (#1571). */
class WorkspaceCompileScopeTest {
    @TempDir
    lateinit var root: Path

    private val open = ConcurrentHashMap.newKeySet<URI>()
    private val worker = RecordingSession()
    private val workers = WorkerSessionManager(worker) { worker }
    private val workspace = WorkspaceManager()
    private val ownership = ArtifactOwnership()
    private val symbols = SymbolIndexingService(
        workerSessionManager = workers,
        workspaceManager = workspace,
        ownership = ownership,
        isOpen = { it in open },
    )
    private val index = WorkspaceSymbolIndex(GroovySemanticDB())
    private val compiler = WorkspaceCompiler(
        workers,
        workspace,
        SemanticIndexer(index, isOpen = { it in open }),
        ownership = ownership,
        symbolIndexer = symbols,
    )

    private val redirectBase = """
        class Other { def ping() { 42 } }
        class Base {
            def each(Closure action) {
                action.delegate = new Other()
                action.resolveStrategy = Closure.DELEGATE_ONLY
                action()
            }
        }
    """.trimIndent()
    private val iterableUse = "class Uses { def ping() {} ; def go(Iterable b) { b.each { ping() } } }"
    private val iterableImplementation = "implements Iterable { Iterator iterator() { [].iterator() } }"

    @Test
    fun `a subtype can inherit a redirect from a base outside the receiver hierarchy`(): Unit = runBlocking {
        val uses = write(
            "Uses.groovy",
            "$redirectBase\nclass Loud extends Base $iterableImplementation\n$iterableUse",
        )
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        val owner = assertNotNull(index.getDocument(uses)).symbols.single { it.name == "ping" && "Uses#" in it.symbol }
        val references = index.findReferences(owner.symbol) - index.findDefinition(owner.symbol)
        assertTrue(references.isEmpty(), references.toString())
    }

    @Test
    fun `workspace and interactive selection follow inherited redirects through aliases`(): Unit = runBlocking {
        val base = write("Base.groovy", redirectBase)
        val mid = write("Mid.groovy", "import Base as Parent\nclass Mid extends Parent {}")
        val loud = write("Loud.groovy", "class Loud extends Mid $iterableImplementation")
        val unused = write("Unused.groovy", "class Unused { def each(Closure action) { action() } }")
        val uses = write("Uses.groovy", iterableUse)
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertEquals(emptySet(), filesReferencing("ping", uses))
        val expected = setOf(uses, base, mid, loud)
        assertEquals(expected, worker.sourcesCompiledWith(uses))

        val facts = InteractiveSourceFacts()
        val request = ParseRequest(
            uri = uses,
            content = iterableUse,
            parseMode = ParseMode.WORKSPACE,
            compilePhase = Phases.SEMANTIC_ANALYSIS,
            workspaceSources = listOf(uses, base, mid, loud, unused).map(Path::of),
        )
        worker.compiles.clear()
        facts.parse(request, facts.captureWorker(workers)).compilationUnit.classLoader.close()
        assertEquals(expected, worker.sourcesCompiledWith(uses))
    }

    @Test
    fun `an unrelated method alone does not redirect calls on an iterable`(): Unit = runBlocking {
        write("Base.groovy", redirectBase)
        write("Plain.groovy", "class Plain $iterableImplementation")
        val uses = write("Uses.groovy", iterableUse)
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertEquals(setOf(uses), filesReferencing("ping", uses))
        assertEquals(setOf(uses), worker.sourcesCompiledWith(uses))
    }

    @Test
    fun `a file compiles with the classes it refers to and nothing else`(): Unit = runBlocking {
        val sources = pairs(PAIRS)

        compiler.compileWorkspace()

        sources.forEach { (base, user) ->
            assertEquals(setOf(base), worker.sourcesCompiledWith(base), "a class that refers to no other")
            assertEquals(setOf(base, user), worker.sourcesCompiledWith(user), "a class and its superclass")
        }
    }

    @Test
    fun `the sources compiled grow with the workspace, not with its square`(): Unit = runBlocking {
        pairs(PAIRS)
        compiler.compileWorkspace()
        val small = worker.sourcesCompiled()

        pairs(PAIRS * GROWTH)
        worker.compiles.clear()
        compiler.compileWorkspace()

        assertEquals(small * GROWTH, worker.sourcesCompiled())
    }

    @Test
    fun `a call to a class in a file with another name is still found`(): Unit = runBlocking {
        val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertTrue(calling in filesReferencing("area", declaring))
    }

    @Test
    fun `a call to a class in a file of the same name is still found`(): Unit = runBlocking {
        val declaring = write("Circle.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        workspace.initializeWorkspace(root)

        val result = compiler.compileWorkspace()

        assertEquals(emptyList(), result.errors)
        assertTrue(calling in filesReferencing("area", declaring))
    }

    /**
     * An open file is indexed by its own compile, so its classes can be missing from the index for a while. That is the
     * usual case at startup: the others must still see it, without it joining every compile.
     */
    @Test
    fun `an open file that is not indexed yet joins only the compiles that refer to it`(): Unit = runBlocking {
        val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        val other = write("Other.groovy", "class Other {}\n")
        open.add(declaring)
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertEquals(setOf(calling, declaring), worker.sourcesCompiledWith(calling))
        assertEquals(setOf(other), worker.sourcesCompiledWith(other))
    }

    @Test
    fun `a file that does not parse is not added to the compiles of the others`(): Unit = runBlocking {
        val broken = write("Broken.groovy", "class Broken { this is not groovy }")
        val good = write("Good.groovy", "class Good {}")
        workspace.initializeWorkspace(root)

        val result = compiler.compileWorkspace()

        assertEquals(setOf(good), worker.sourcesCompiledWith(good))
        assertEquals(setOf(broken), result.errors.map { it.uri }.toSet())
    }

    /** Each file adds a missing library of its own, which must not use up the rounds that stub missing classes. */
    @Test
    fun `a long chain of files that miss libraries keeps its types`(): Unit = runBlocking {
        val first = write("u/L1.groovy", "package u\nimport lib.M1\nclass L1 { L2 next\n M1 m\n def m1() { } }\n")
        (2..CHAIN).forEach { i ->
            write("u/L$i.groovy", "package u\nimport lib.M$i\nclass L$i { L${i % CHAIN + 1} next\n M$i m\n}\n")
        }
        val own = write(
            "Own.groovy",
            "import lib.Gone\nimport u.L1\nclass Own { Gone g\n def go() { def l = new L1(); l.m1() } }\n",
        )
        workspace.initializeWorkspace(root)

        val result = compiler.compileWorkspace()

        assertEquals(emptyMap(), worker.withoutTypes())
        assertTrue(own in filesReferencing("m1", first))
        assertTrue(
            result.errors.any {
                it.uri == own && "lib.Gone" in it.message
            },
            "its own missing import is reported",
        )
    }

    @Test
    fun `a file that does not parse leaves the types of those using it`(): Unit = runBlocking {
        write("Helper.groovy", "class Helper {\n")
        val declaring = write("Good.groovy", "class Good { def area() { } }\n")
        val calling = write("Uses.groovy", "class Uses extends Helper { def go() { new Good().area() } }\n")
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertEquals(emptyMap(), worker.withoutTypes())
        assertTrue(calling in filesReferencing("area", declaring))
    }

    /** The compiler can stall on such a file, so no other compile may read it from disk (#3152, #3179). */
    @Test
    fun `a closed file that nests too deeply joins no other compile`(): Unit = runBlocking {
        val nested = "(".repeat(DEFAULT_MAX_NESTING + 1) + "1" + ")".repeat(DEFAULT_MAX_NESTING + 1)
        val deep = write("Deep.groovy", "class Deep { def go() { $nested } }\n")
        val declaring = write("Good.groovy", "class Good { def area() { } }\n")
        val calling = write("Uses.groovy", "class Uses extends Deep { def run() { new Good().area() } }\n")
        workspace.initializeWorkspace(root)

        val result = compiler.compileWorkspace()

        assertTrue(deep !in worker.sourcesCompiledWith(calling))
        assertTrue(calling in filesReferencing("area", declaring))
        assertTrue(result.errors.any { it.uri == deep }, "the deep file itself is reported")
    }

    /** `Uses` never names `LoudBox`, but `b` may hold one, and it answers `ping()` with another object. */
    @Test
    fun `a call in a closure is not credited when an unnamed subclass may redirect it`(): Unit = runBlocking {
        write("a.groovy", "class Box implements Iterable<String> { Iterator<String> iterator() { null } }\n")
        write(
            "loud.groovy",
            "class LoudBox extends Box { def each(Closure c) { c.delegate = new Other(); c() } }\n" +
                "class Other { def ping() { } }\n",
        )
        val uses = write("Uses.groovy", "class Uses { def ping() { }\n def go(Box b) { b.each { ping() } } }\n")
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertEquals(emptySet(), filesReferencing("ping", uses))
    }

    /** As above, but `LoudBox` gets its `each` from a delegate, through an annotation imported under another name. */
    @Test
    fun `a call in a closure is not credited when an alias hides what redirects it`(): Unit = runBlocking {
        write("a.groovy", "class Box implements Iterable<String> { Iterator<String> iterator() { null } }\n")
        write(
            "loud.groovy",
            "import groovy.lang.Delegate as Forward\nclass LoudBox extends Box { @Forward Other other }\n" +
                "class Other { def ping() { }\n def each(Closure c) { c.delegate = this; c() } }\n",
        )
        val uses = write("Uses.groovy", "class Uses { def ping() { }\n def go(Box b) { b.each { ping() } } }\n")
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertEquals(emptySet(), filesReferencing("ping", uses))
    }

    /** Each header is another way for the class redirecting the call to be of the type `Uses` names. */
    @ParameterizedTest
    @CsvSource(
        "List,extends ArrayList<String>",
        "Number,extends BigDecimal",
        "Number,extends BigInteger",
        "Iterable,extends java.util.concurrent.CopyOnWriteArrayList<String>",
        "Box,extends Middle",
        "Box,extends Named",
    )
    fun `a call in a closure is not credited when a distant subclass may redirect it`(
        used: String,
        header: String,
    ): Unit = runBlocking {
        write("a.groovy", "class Box implements Iterable<String> { Iterator<String> iterator() { null } }\n")
        write("middle.groovy", "class Middle extends Box { }\n")
        write(
            "loud.groovy",
            "import Box as Named\n" +
                "class Loud $header { def each(Closure c) { c.delegate = new Other(); c() } }\n" +
                "class Other { def ping() { } }\n",
        )
        val uses = write("Uses.groovy", "class Uses { def ping() { }\n def go($used b) { b.each { ping() } } }\n")
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertEquals(emptySet(), filesReferencing("ping", uses))
    }

    /** The type of `this` is the nested class, which the text only names where it declares it. */
    @Test
    fun `a call on this in a nested class is not credited when a subclass may redirect it`(): Unit = runBlocking {
        val uses = write(
            "Uses.groovy",
            "class Uses { static class In { def ping() { }\n def go() { this.each { ping() } } } }\n",
        )
        write(
            "loud.groovy",
            "class Loud extends Uses.In { def each(Closure c) { c.delegate = new Other(); c() } }\n" +
                "class Other { def ping() { } }\n",
        )
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertEquals(emptySet(), filesReferencing("ping", uses))
    }

    /** Test classes often have a `find` or a `count` of their own; adding each to every compile is #1571 again. */
    @Test
    fun `a class that may redirect calls joins only the compiles that use its supertype`(): Unit = runBlocking {
        write("Base.groovy", "class Base implements Serializable { }\n")
        val counting = write("Counting.groovy", "class Counting extends Base { def count() { 1 } }\n")
        val sibling = write("Sibling.groovy", "class Sibling extends Base { def go() { [1].each { } } }\n")
        val using = write("Using.groovy", "class Using { def go(Base b) { b.count { } } }\n")
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertTrue(counting !in worker.sourcesCompiledWith(sibling))
        assertTrue(counting in worker.sourcesCompiledWith(using))
    }

    @Test
    fun `a call in a closure is credited when no subclass may redirect it`(): Unit = runBlocking {
        write("a.groovy", "class Box implements Iterable<String> { Iterator<String> iterator() { null } }\n")
        val uses = write("Uses.groovy", "class Uses { def ping() { }\n def go(Box b) { b.each { ping() } } }\n")
        workspace.initializeWorkspace(root)

        compiler.compileWorkspace()

        assertEquals(setOf(uses), filesReferencing("ping", uses))
    }

    @Test
    fun `a file may refer to any number of others`(): Unit = runBlocking {
        val declaring = (0 until MANY).map { i -> write("file$i.groovy", "class Part$i { def run$i() { } }\n") }
        val calls = (0 until MANY).joinToString("\n") { "new Part$it().run$it()" }
        val uses = write("Uses.groovy", "class Uses { def go() {\n$calls\n} }\n")
        workspace.initializeWorkspace(root)

        val result = compiler.compileWorkspace()

        assertEquals(emptyList(), result.errors)
        declaring.forEachIndexed { i, file -> assertEquals(setOf(uses), filesReferencing("run$i", file)) }
    }

    @Test
    fun `a method inherited through many files is found`(): Unit = runBlocking {
        val last = MANY - 1
        val files = (0 until MANY).map { i ->
            val body = if (i == last) "def rootMethod() { }" else "def use$i() { rootMethod() }"
            write("link$i.groovy", "class C$i ${if (i == last) "" else "extends C${i + 1} "}{ $body }\n")
        }
        workspace.initializeWorkspace(root)

        val result = compiler.compileWorkspace()

        assertEquals(emptyList(), result.errors)
        assertEquals(files.dropLast(1).toSet(), filesReferencing("rootMethod", files.last()))
    }

    /** The others compile against the disk, where the class still has its old name. */
    @Test
    fun `an unsaved rename does not hide the class on disk`(): Unit = runBlocking {
        val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        workspace.initializeWorkspace(root)
        val renamed = "class Disc {\n    def area() { 1 }\n}\n"
        val buffer = worker.parse(ParseRequest(uri = declaring, content = renamed, classpath = emptyList()))
        symbols.install(declaring, symbols.prepare(renamed, buffer.astModel))
        open.add(declaring)

        compiler.compileWorkspace()

        assertEquals(setOf(calling, declaring), worker.sourcesCompiledWith(calling))
    }

    /** The watcher reports the file using a renamed class first; the declaring one still has its old index. */
    @Test
    fun `a changed file finds a class renamed in a file not reported yet`(): Unit = runBlocking {
        val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        workspace.initializeWorkspace(root)
        compiler.compileWorkspace()
        write("Shapes.groovy", "class Disc {\n    def area() { 1 }\n}\n")
        write("Uses.groovy", "class Uses {\n    def run() { new Disc().area() }\n}\n")

        listOf(calling, declaring).forEach { changed ->
            symbols.indexAllWorkspaceSources(listOf(changed))
            compiler.refreshFromDisk(listOf(changed))
        }

        assertEquals(setOf(calling), filesReferencing("area", declaring))
    }

    /** The workspace compile takes minutes on a large workspace; what the files declare can change meanwhile. */
    @Test
    fun `a class renamed while the workspace compiles is found`(): Unit = runBlocking {
        val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Disc().area() }\n}\n")
        workspace.initializeWorkspace(root)
        worker.beforeCompile(calling) { write("Shapes.groovy", "class Disc {\n    def area() { 1 }\n}\n") }

        compiler.compileWorkspace()

        assertEquals(setOf(calling), filesReferencing("area", declaring))
    }

    /** A pull moves a class to a new file and changes its method; the file calling it stays the same. */
    @Test
    fun `an unchanged file follows a class that moved to a new file`(): Unit = runBlocking {
        val old = write("Shapes.groovy", "class Circle {\n    def area(a) { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area(1) }\n}\n")
        val other = write("Other.groovy", "class Other { }\n")
        workspace.initializeWorkspace(root)
        compiler.compileWorkspace()
        worker.compiles.clear()
        Files.delete(Path.of(old))
        val moved = write("Geometry.groovy", "class Circle {\n    def area(int a) { 1 }\n}\n")
        workspace.applySourceChanges(created = listOf(Path.of(moved)), deleted = listOf(Path.of(old)))
        symbols.invalidate(old)

        compiler.refreshFromDisk(listOf(moved))

        assertEquals(setOf(calling), filesReferencing("area", moved))
        assertTrue(other !in worker.compiles.keys, "a file that does not need the class")
    }

    @Test
    fun `a file follows the deletion of a class it needs`(): Unit = runBlocking {
        val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        val other = write("Other.groovy", "class Other { }\n")
        workspace.initializeWorkspace(root)
        compiler.compileWorkspace()
        val area = assertNotNull(index.getDocument(declaring)).symbols.first { it.name == "area" }.symbol
        assertEquals(setOf(calling), filesReferencing("area", declaring), "precondition")
        worker.compiles.clear()
        Files.delete(Path.of(declaring))
        workspace.applySourceChanges(created = emptyList(), deleted = listOf(Path.of(declaring)))
        symbols.invalidate(declaring)

        compiler.refreshFromDisk(emptyList())

        assertTrue(index.findReferences(area).none { it.uri == calling.toString() }, "the class is gone")
        assertTrue(calling in worker.compiles.keys)
        assertTrue(other !in worker.compiles.keys, "a file that does not need the class")
    }

    /** The class moves twice; the refresh for the first move must not undo what the second one found. */
    @Test
    fun `an older refresh does not replace the result of a newer one`(): Unit = runBlocking {
        val first = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        workspace.initializeWorkspace(root)
        compiler.compileWorkspace()
        fun move(from: URI, name: String): URI {
            Files.delete(Path.of(from))
            val to = write(name, "class Circle {\n    def area() { 1 }\n}\n")
            workspace.applySourceChanges(created = listOf(Path.of(to)), deleted = listOf(Path.of(from)))
            symbols.invalidate(from)
            return to
        }
        val second = move(first, "Geometry.groovy")
        val third = root.resolve("src/Plane.groovy").toUri()
        // The first refresh has read the list of files, but compiled nothing, when the second one starts.
        worker.beforeParse(second) {
            move(second, "Plane.groovy")
            val newer = async(Dispatchers.Default) { compiler.refreshFromDisk(listOf(second, third)) }
            runBlocking { withTimeoutOrNull(OVERLAP) { newer.join() } }
        }

        async(Dispatchers.Default) { compiler.refreshFromDisk(listOf(first, second)) }.join()
        coroutineContext.job.children.toList().joinAll()

        assertEquals(setOf(calling), filesReferencing("area", third))
    }

    @Test
    fun `a cancelled refresh does not keep the next one waiting`(): Unit = runBlocking {
        val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses { }\n")
        workspace.initializeWorkspace(root)
        compiler.compileWorkspace()
        write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        val cancelled = launch(Dispatchers.Default, CoroutineStart.LAZY) { compiler.refreshFromDisk(listOf(calling)) }
        worker.beforeParse(calling) { cancelled.cancel() }
        cancelled.join()
        assertTrue(cancelled.isCancelled, "precondition")

        withTimeout(OVERLAP) { compiler.refreshFromDisk(listOf(calling)) }

        assertEquals(setOf(calling), filesReferencing("area", declaring))
    }

    @Test
    fun `many changed files compile only themselves`(): Unit = runBlocking {
        val sources = pairs(PAIRS)
        compiler.compileWorkspace()
        worker.compiles.clear()
        val changed = sources.map { (_, user) ->
            user.also { Files.writeString(Path.of(it), "// changed\n" + Files.readString(Path.of(it))) }
        } + (0 until PAIRS).map { write("new$it.groovy", "class New$it extends Base$it { def go() { step() } }\n") }
        workspace.applySourceChanges(created = changed.drop(PAIRS).map(Path::of), deleted = emptyList())

        compiler.refreshFromDisk(changed)

        assertEquals(changed.toSet(), worker.compiles.keys.toSet())
        val (base, user) = sources.first()
        assertEquals(setOf(user, changed[PAIRS]), filesReferencing("step", base))
    }

    @Test
    fun `closed caller is refreshed when closed method signature changes on disk`(): Unit = runBlocking {
        val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        val unrelated = write("Other.groovy", "class Other {}\n")
        workspace.initializeWorkspace(root)
        compiler.compileWorkspace()
        worker.compiles.clear()

        write("Shapes.groovy", "class Circle {\n    def area(int scale = 1) { scale }\n}\n")
        compiler.refreshFromDisk(listOf(declaring))

        assertEquals(setOf(calling), filesReferencing("area", declaring))
        assertTrue(calling in worker.compiles.keys, "dependent closed file must be recompiled")
        assertTrue(unrelated !in worker.compiles.keys, "unrelated closed file must not be recompiled")
    }

    @Test
    fun `closed caller is refreshed when closed class is renamed on disk`(): Unit = runBlocking {
        val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        workspace.initializeWorkspace(root)
        compiler.compileWorkspace()
        val oldArea = assertNotNull(index.getDocument(declaring)).symbols.first { it.name == "area" }.symbol
        assertEquals(setOf(calling), filesReferencing("area", declaring), "precondition")
        worker.compiles.clear()

        write("Shapes.groovy", "class Disc {\n    def area() { 1 }\n}\n")
        compiler.refreshFromDisk(listOf(declaring))

        assertTrue(calling in worker.compiles.keys, "closed dependent must recompile after class rename")
        assertTrue(index.findReferences(oldArea).none { it.uri == calling.toString() }, "stale reference must clear")
        assertEquals(emptySet(), filesReferencing("area", declaring))
    }

    @Test
    fun `closed caller waiting for renamed class resolves once declaring file is renamed on disk`(): Unit =
        runBlocking {
            val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
            val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
            workspace.initializeWorkspace(root)
            compiler.compileWorkspace()

            // Step 1: caller switches to Disc first (unresolved; before.references.neededBy(Uses) drops Shapes).
            write("Uses.groovy", "class Uses {\n    def run() { new Disc().area() }\n}\n")
            compiler.refreshFromDisk(listOf(calling))
            assertEquals(emptySet(), filesReferencing("area", declaring), "precondition: Disc is unresolved")

            // Step 2: Shapes renames Circle -> Disc; afterChanged.references.neededBy(Uses) brings Uses back.
            worker.compiles.clear()
            write("Shapes.groovy", "class Disc {\n    def area() { 1 }\n}\n")
            compiler.refreshFromDisk(listOf(declaring))

            assertTrue(calling in worker.compiles.keys, "caller must recompile via post-rename neededBy")
            assertEquals(setOf(calling), filesReferencing("area", declaring))
        }

    @Test
    fun `body-only and comment-only edits in closed file do not recompile closed dependents`(): Unit = runBlocking {
        val declaring = write("Shapes.groovy", "class Circle {\n    def area() { 1 }\n}\n")
        val calling = write("Uses.groovy", "class Uses {\n    def run() { new Circle().area() }\n}\n")
        workspace.initializeWorkspace(root)
        compiler.compileWorkspace()

        worker.compiles.clear()
        write("Shapes.groovy", "class Circle {\n    def area() {\n        def doubled = 2\n        doubled\n    }\n}\n")
        compiler.refreshFromDisk(listOf(declaring))
        assertEquals(setOf(declaring), worker.compiles.keys.toSet())
        assertEquals(setOf(calling), filesReferencing("area", declaring))

        worker.compiles.clear()
        write(
            "Shapes.groovy",
            "// comment-only change\n" +
                "class Circle {\n    def area() {\n        def doubled = 2\n        doubled\n    }\n}\n",
        )
        compiler.refreshFromDisk(listOf(declaring))
        assertEquals(setOf(declaring), worker.compiles.keys.toSet())
        assertEquals(setOf(calling), filesReferencing("area", declaring))
    }

    @Test
    fun `the result does not keep the compiled modules alive`(): Unit = runBlocking {
        pairs(PAIRS)

        val result = compiler.compileWorkspace()

        assertEquals(PAIRS * 2, result.compiled.size)
        val modules = worker.modules.toList()
        assertTrue(modules.isNotEmpty())
        // One collection need not clear every reference; a module that is really held stays until the deadline.
        val deadline = System.nanoTime() + GC_DEADLINE.inWholeNanoseconds
        while (modules.any { it.get() != null } && System.nanoTime() < deadline) {
            System.gc()
            Thread.sleep(GC_PAUSE_MS)
        }
        assertEquals(0, modules.count { it.get() != null }, "modules still reachable after the compile")
        Reference.reachabilityFence(result)
        Reference.reachabilityFence(index)
    }

    /** [count] pairs of files: a class, and one extending it from a file not named after either. */
    private fun pairs(count: Int): List<Pair<URI, URI>> {
        val written = (0 until count).map { i ->
            write("base$i.groovy", "class Base$i {\n    def step() { 1 }\n}\n") to
                write("user$i.groovy", "class User$i extends Base$i {\n    def go() { step() }\n}\n")
        }
        workspace.initializeWorkspace(root)
        return written
    }

    private fun write(name: String, content: String): URI {
        val file = root.resolve("src").resolve(name)
        Files.createDirectories(file.parent)
        return Files.writeString(file, content).toUri()
    }

    /** The files using [method], not counting its declaration. */
    private fun filesReferencing(method: String, declaredIn: URI): Set<URI> {
        val id = assertNotNull(index.getDocument(declaredIn)).symbols.first { it.name == method }.symbol
        return (index.findReferences(id) - index.findDefinition(id)).filterNotNull().map { URI.create(it.uri) }.toSet()
    }

    /** Parses for real and records, for each semantic compile, the sources its unit ended up holding. */
    private class RecordingSession : WorkerSession {
        private val parser = GroovyParserFacade()
        val compiles = ConcurrentHashMap<URI, Set<URI>>()
        val modules = ConcurrentLinkedQueue<WeakReference<Any>>()
        private val outcomes = ConcurrentHashMap<URI, ParseOutcome>()
        private val hooks = ConcurrentHashMap<URI, () -> Unit>()
        private val parseHooks = ConcurrentHashMap<URI, () -> Unit>()

        /** Runs [action] once, just before [uri] first compiles. */
        fun beforeCompile(uri: URI, action: () -> Unit) {
            hooks[uri] = action
        }

        /** Runs [action] once, just before [uri] is first parsed for any purpose. */
        fun beforeParse(uri: URI, action: () -> Unit) {
            parseHooks[uri] = action
        }

        override fun parse(request: ParseRequest): ParseResult {
            parseHooks.remove(request.uri)?.invoke()
            if (request.compilePhase == Phases.SEMANTIC_ANALYSIS) hooks.remove(request.uri)?.invoke()
            val result = parser.parse(request)
            if (request.compilePhase == Phases.SEMANTIC_ANALYSIS) {
                outcomes[request.uri] = result.outcome
                compiles[request.uri] = result.compilationUnit.iterator().asSequence()
                    .mapTo(HashSet()) { source -> asUri(source.name) }
                result.ast?.let { modules.add(WeakReference(it)) }
            }
            return result
        }

        fun sourcesCompiledWith(uri: URI): Set<URI> = compiles.getValue(uri)

        /** Why each file that lost its types did. */
        fun withoutTypes(): Map<URI, String> =
            outcomes.filterValues { it.typesUnresolved }.mapValues { it.value.fallbackReason.orEmpty() }

        fun sourcesCompiled(): Int = compiles.values.sumOf { it.size }

        private fun asUri(name: String): URI =
            if (name.startsWith("file:")) Path.of(URI.create(name)).toUri() else Path.of(name).toUri()
    }

    private companion object {
        const val PAIRS = 6
        const val GROWTH = 3
        const val CHAIN = 6
        const val MANY = 40
        val GC_DEADLINE = 20.seconds
        const val GC_PAUSE_MS = 20L

        /** Long enough for a refresh of two files; refreshes that take turns wait it out. */
        val OVERLAP = 5.seconds
    }
}
