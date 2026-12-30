// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.groovyparser.resolution.TypeSolver
import com.github.albertocavalcante.groovyparser.resolution.declarations.ResolvedTypeDeclaration
import com.github.albertocavalcante.groovyparser.resolution.model.SymbolReference
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.TypeConstants
import com.github.albertocavalcante.gvy.semantics.calculator.TypeCalculator
import com.github.albertocavalcante.gvy.semantics.calculator.TypeCalculatorRegistry
import com.github.albertocavalcante.gvy.semantics.calculator.TypeContext
import com.github.albertocavalcante.gvy.semantics.workspace.MemberInfo
import com.github.albertocavalcante.gvy.semantics.workspace.MemberLookup
import com.github.albertocavalcante.nativeapi.ParseRequest
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.ref.Reference
import java.lang.ref.WeakReference
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class GroovySemanticsTest {

    private val parser = GroovyParserFacade()

    private val stubSolver = object : TypeSolver {
        override var parent: TypeSolver? = null
        override fun tryToSolveType(name: String): SymbolReference<ResolvedTypeDeclaration> = SymbolReference.unsolved()
    }

    @Test
    fun `resolveType for string literal`() {
        val code = """
            def x = "hello"
        """.trimIndent()

        val module = parse(code)
        val semantics = GroovySemantics(stubSolver)
        semantics.inject(module)

        // "hello" is the right expression of the declaration
        val decl = findNode<DeclarationExpression>(module)!!
        val constantExpr = decl.rightExpression as ConstantExpression

        @Suppress("DEPRECATION")
        val type = semantics.resolveType(constantExpr)
        assertEquals(TypeConstants.STRING, type)
    }

    @Test
    fun `resolveType for local variable reference`() {
        val code = """
            def x = "hello"
            def y = x
        """.trimIndent()

        val module = parse(code)
        val semantics = GroovySemantics(stubSolver)
        semantics.inject(module)

        val decls = findNodes<DeclarationExpression>(module)
        assertEquals(2, decls.size)

        val secondDecl = decls[1]
        val rhs = secondDecl.rightExpression
        assertTrue(rhs is VariableExpression)

        @Suppress("DEPRECATION")
        val type = semantics.resolveType(rhs)
        assertEquals(TypeConstants.STRING, type, "Variable 'x' should resolve to String inferred from initializer")
    }

    @Test
    fun `resolveType for declaration expression`() {
        val code = """
            String x = "hello"
        """.trimIndent()

        val module = parse(code)
        val semantics = GroovySemantics(stubSolver)
        semantics.inject(module)

        val decl = findNode<DeclarationExpression>(module)!!

        @Suppress("DEPRECATION")
        val type = semantics.resolveType(decl)

        // String x ... explicit type is String
        assertEquals(TypeConstants.STRING, type)
    }

    @Test
    fun `resolveType with module parameter uses correct context`() {
        val code = """
            def x = "hello"
        """.trimIndent()

        val module = parse(code)
        val semantics = GroovySemantics(stubSolver)

        val decl = findNode<DeclarationExpression>(module)!!
        val constantExpr = decl.rightExpression as ConstantExpression

        // Use the new module-aware API (no need to call inject separately)
        val type = semantics.resolveType(constantExpr, module)
        assertEquals(TypeConstants.STRING, type)
    }

    @Test
    fun `resolveType with multiple modules resolves independently`() {
        val code1 = """
            def x = "string value"
        """.trimIndent()

        val code2 = """
            def y = 42
        """.trimIndent()

        val module1 = parse(code1)
        val module2 = parse(code2)
        val semantics = GroovySemantics(stubSolver)

        val decl1 = findNode<DeclarationExpression>(module1)!!
        val decl2 = findNode<DeclarationExpression>(module2)!!

        val expr1 = decl1.rightExpression as ConstantExpression
        val expr2 = decl2.rightExpression as ConstantExpression

        // Resolve with respective modules - should use correct context for each
        val type1 = semantics.resolveType(expr1, module1)
        val type2 = semantics.resolveType(expr2, module2)

        assertEquals(TypeConstants.STRING, type1, "First module should resolve to String")
        assertEquals(TypeConstants.INT, type2, "Second module should resolve to int")
    }

    private fun parse(code: String): ModuleNode {
        // Use CANONICALIZATION phase for proper type resolution (e.g., String -> java.lang.String)
        val request =
            ParseRequest(
                URI.create("file:///Test.groovy"),
                code,
                compilePhase = Phases.CANONICALIZATION,
            )
        val result = parser.parse(request)
        if (!result.isSuccessful) {
            error("Parse failed: " + result.diagnostics)
        }
        return result.ast!!
    }

    private inline fun <reified T : ASTNode> findNode(module: ModuleNode): T? = findNodes<T>(module).firstOrNull()

    private inline fun <reified T : ASTNode> findNodes(module: ModuleNode): List<T> {
        val list = mutableListOf<T>()
        val block = module.statementBlock
        if (block != null) {
            visitBlock(block, list)
        }
        return list
    }

    private inline fun <reified T : ASTNode> visitBlock(block: BlockStatement, list: MutableList<T>) {
        for (stmt in block.statements) {
            if (stmt !is ExpressionStatement) continue
            val expr = stmt.expression
            if (expr is T) list.add(expr)

            if (expr is DeclarationExpression) {
                if (expr.leftExpression is T) list.add(expr.leftExpression as T)
                if (expr.rightExpression is T) list.add(expr.rightExpression as T)
            }
        }
    }

    // TDD: Method scope tracking tests

    @Test
    fun `resolveType for method parameter reference`() {
        val code = """
            class Foo {
                def process(String name) {
                    def x = name
                    return x
                }
            }
        """.trimIndent()

        val module = parse(code)
        val semantics = GroovySemantics(stubSolver)
        semantics.inject(module)

        // Find the variable expression 'name' on the RHS of 'def x = name'
        val classNode = module.classes.first()
        val method = classNode.methods.find { it.name == "process" }!!
        val methodBody = method.code as BlockStatement
        val firstStmt = methodBody.statements[0] as ExpressionStatement
        val decl = firstStmt.expression as DeclarationExpression
        val nameRef = decl.rightExpression as VariableExpression

        val type = semantics.resolveType(nameRef, module)
        assertEquals(TypeConstants.STRING, type, "Parameter 'name' should resolve to String")
    }

    @Test
    fun `resolveType for local variable in method body`() {
        val code = """
            class Foo {
                def calculate() {
                    def a = 10
                    def b = a
                    return b
                }
            }
        """.trimIndent()

        val module = parse(code)
        val semantics = GroovySemantics(stubSolver)
        semantics.inject(module)

        // Find 'a' reference in 'def b = a'
        val classNode = module.classes.first()
        val method = classNode.methods.find { it.name == "calculate" }!!
        val methodBody = method.code as BlockStatement
        val secondStmt = methodBody.statements[1] as ExpressionStatement
        val decl = secondStmt.expression as DeclarationExpression
        val aRef = decl.rightExpression as VariableExpression

        val type = semantics.resolveType(aRef, module)
        assertEquals(TypeConstants.INT, type, "Variable 'a' should resolve to int from initializer")
    }

    @Test
    fun `resolveType for binary expression with local variables`() {
        val code = """
            class Foo {
                def sum() {
                    def a = 1
                    def b = 2
                    def result = a + b
                    return result
                }
            }
        """.trimIndent()

        val module = parse(code)
        val semantics = GroovySemantics(stubSolver)
        semantics.inject(module)

        // Find the binary expression 'a + b'
        val classNode = module.classes.first()
        val method = classNode.methods.find { it.name == "sum" }!!
        val methodBody = method.code as BlockStatement
        val thirdStmt = methodBody.statements[2] as ExpressionStatement
        val decl = thirdStmt.expression as DeclarationExpression
        val binaryExpr = decl.rightExpression

        val type = semantics.resolveType(binaryExpr, module)
        assertEquals(TypeConstants.INT, type, "Binary expression 'a + b' should resolve to int")
    }

    @Test
    fun `resolveType for explicitly typed local variable`() {
        val code = """
            class Foo {
                def main() {
                    int a = 1
                    int b = 2
                    def sum = a + b
                    return sum
                }
            }
        """.trimIndent()

        val module = parse(code)
        val semantics = GroovySemantics(stubSolver)
        semantics.inject(module)

        // Find 'a + b' expression
        val classNode = module.classes.first()
        val method = classNode.methods.find { it.name == "main" }!!
        val methodBody = method.code as BlockStatement
        val thirdStmt = methodBody.statements[2] as ExpressionStatement
        val decl = thirdStmt.expression as DeclarationExpression
        val binaryExpr = decl.rightExpression

        val type = semantics.resolveType(binaryExpr, module)
        // Accept both int and Integer - LUB may return boxed type for mixed scenarios
        val isIntType = type == TypeConstants.INT ||
            (type is SemanticType.Known && type.fqn == "java.lang.Integer")
        assertTrue(
            isIntType,
            "Binary expression with explicitly typed int variables should resolve to int or Integer, got: $type",
        )
    }

    @Test
    fun `resolveType for map literal variable`() {
        val code = """
            def p = [key1: 'value1', key2: 'value2']
            def x = p
        """.trimIndent()

        val module = parse(code)
        val semantics = GroovySemantics(stubSolver)
        semantics.inject(module)

        // Find the variable reference 'p' on the RHS of 'def x = p'
        val decls = findNodes<DeclarationExpression>(module)
        assertEquals(2, decls.size, "Should have two declarations")

        val secondDecl = decls[1]
        val pRef = secondDecl.rightExpression as VariableExpression

        val type = semantics.resolveType(pRef, module)
        assertTrue(
            type is SemanticType.Known && type.fqn.contains("LinkedHashMap"),
            "Variable 'p' should resolve to LinkedHashMap from map literal, got: $type",
        )
    }

    @Test
    fun `resolveType for PropertyExpression object (completion scenario)`() {
        // This simulates what happens during completion when user types "p." after map declaration
        val code = """
            def p = [key1: 'value1', key2: 'value2']
            p.someProperty
        """.trimIndent()

        val module = parse(code)
        val semantics = GroovySemantics(stubSolver)
        semantics.inject(module)

        // Find the PropertyExpression 'p.someProperty'
        val block = module.statementBlock
        val secondStmt = block.statements[1] as ExpressionStatement
        val propExpr = secondStmt.expression as PropertyExpression
        val objectExpr = propExpr.objectExpression as VariableExpression

        // The objectExpression 'p' should resolve to LinkedHashMap
        val type = semantics.resolveType(objectExpr, module)
        assertTrue(
            type is SemanticType.Known && type.fqn.contains("LinkedHashMap"),
            "PropertyExpression.objectExpression 'p' should resolve to LinkedHashMap, got: $type",
        )
    }

    // WeakHashMap cache regression tests

    @Test
    fun `cache implementation uses synchronized WeakHashMap wrapper`() {
        val semantics = GroovySemantics(stubSolver)

        // Use reflection to verify the cache is implemented with a synchronized wrapper
        val contextCacheField = GroovySemantics::class.java.getDeclaredField("contextCache")
        contextCacheField.isAccessible = true
        val cache = contextCacheField.get(semantics)

        // Verify it's a synchronized wrapper (Collections.synchronizedMap returns SynchronizedMap)
        // Note: SynchronizedMap is a private inner class, so we check the class name
        val className = cache?.javaClass?.name ?: ""
        assertTrue(
            className.contains("SynchronizedMap"),
            "Cache should be a SynchronizedMap but was $className",
        )

        // The WeakHashMap behavior is verified by the GC test below
        // We don't verify the underlying map type via reflection because
        // Java module system restricts access to private fields in java.util
    }

    @Test
    fun `retired module and context are collectible while resolver stays alive`() {
        val semantics = GroovySemantics(stubSolver)
        val liveModule = parse("def live = 1")
        val liveContext = checkNotNull(semantics.getContext(liveModule))
        val (retiredModule, retiredContext) = retiredReferences(semantics)

        awaitCollection(retiredModule)
        assertEquals(null, retiredModule.get(), "The cache must not retain the retired module")
        assertEquals(null, retiredContext.get(), "The cache must not retain the retired context")
        assertEquals(1, cacheSize(semantics), "Only the live module should remain cached")
        assertTrue(semantics.getContext(liveModule) === liveContext)
        Reference.reachabilityFence(liveModule)
        Reference.reachabilityFence(liveContext)
        Reference.reachabilityFence(semantics)
    }

    @Test
    fun `older context build cannot replace a newer collected context`() {
        val version = AtomicLong(1)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val lookup = object : MemberLookup {
            override val version: Long get() = version.get()
            override fun findField(classFqn: String, fieldName: String): MemberInfo? = null
            override fun findMethod(classFqn: String, methodName: String, arity: Int?): MemberInfo? = null
            override fun getAllMembers(classFqn: String, includeInherited: Boolean): List<MemberInfo> = emptyList()
        }
        val calculator = object : TypeCalculator<DeclarationExpression> {
            override val nodeType = DeclarationExpression::class
            override fun calculate(node: DeclarationExpression, context: TypeContext): SemanticType {
                val observed = version.get()
                if (first.compareAndSet(true, false)) {
                    entered.countDown()
                    check(resume.await(30, TimeUnit.SECONDS))
                }
                return SemanticType.Known("version.$observed")
            }
        }
        val registry = TypeCalculatorRegistry.builder().register(calculator).build()
        val semantics = GroovySemantics(stubSolver, registry, lookup)
        val module = parse("class Holder { def run() { def x = 1 } }")
        val body = module.classes.first {
            it.name == "Holder"
        }.methods.first { it.name == "run" }.code as BlockStatement
        val declaration = (body.statements.first() as ExpressionStatement).expression as DeclarationExpression
        val executor = Executors.newSingleThreadExecutor()
        try {
            val old = executor.submit<NativeTypeContext> { checkNotNull(semantics.getContext(module)) }
            assertTrue(entered.await(30, TimeUnit.SECONDS))
            version.set(2)
            val newer = checkNotNull(semantics.getContext(module))
            assertEquals(SemanticType.Known("version.2"), newer.lookupDeclaration(declaration.variableExpression))
            val field = GroovySemantics::class.java.getDeclaredField("contextCache")
            field.isAccessible = true
            val cache = field.get(semantics) as Map<*, *>
            (cache[module] as WeakReference<*>).clear()
            resume.countDown()
            assertEquals(
                SemanticType.Known("version.2"),
                old.get(30, TimeUnit.SECONDS).lookupDeclaration(declaration.variableExpression),
            )
            assertEquals(
                SemanticType.Known("version.2"),
                semantics.getContext(module)?.lookupDeclaration(declaration.variableExpression),
            )
            Reference.reachabilityFence(newer)
        } finally {
            resume.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `continuous workspace changes return uncached context rather than throwing or caching stale types`() {
        val version = AtomicLong()
        val lookup = object : MemberLookup {
            override val version: Long get() = version.get()
            override fun findField(classFqn: String, fieldName: String): MemberInfo? = null
            override fun findMethod(classFqn: String, methodName: String, arity: Int?): MemberInfo? = null
            override fun getAllMembers(classFqn: String, includeInherited: Boolean): List<MemberInfo> = emptyList()
        }
        val calculator = object : TypeCalculator<DeclarationExpression> {
            override val nodeType = DeclarationExpression::class
            override fun calculate(node: DeclarationExpression, context: TypeContext): SemanticType {
                version.incrementAndGet()
                return TypeConstants.INT
            }
        }
        val registry = TypeCalculatorRegistry.builder().register(calculator).build()
        val semantics = GroovySemantics(stubSolver, registry, lookup)
        val module = parse("class Holder { def run() { def x = 1 } }")
        val context = checkNotNull(semantics.getContext(module))
        assertEquals(3L, version.get())
        assertEquals(0, cacheSize(semantics))
        val body = module.classes.first {
            it.name == "Holder"
        }.methods.first { it.name == "run" }.code as BlockStatement
        val declaration = (body.statements.first() as ExpressionStatement).expression as DeclarationExpression
        assertEquals(TypeConstants.INT, context.lookupDeclaration(declaration.variableExpression))
    }

    @Test
    fun `softly cached declaration scope survives weak context clearance for a live module`() {
        val evaluations = AtomicInteger()
        val calculator = object : TypeCalculator<DeclarationExpression> {
            override val nodeType = DeclarationExpression::class
            override fun calculate(node: DeclarationExpression, context: TypeContext): SemanticType {
                evaluations.incrementAndGet()
                return TypeConstants.STRING
            }
        }
        val registry = TypeCalculatorRegistry.builder().register(calculator).build()
        val semantics = GroovySemantics(stubSolver, registry)
        val module = parse("class Holder { def run() { def x = 'hello' } }")
        val body = module.classes.first {
            it.name == "Holder"
        }.methods.first { it.name == "run" }.code as BlockStatement
        val declaration = (body.statements.first() as ExpressionStatement).expression as DeclarationExpression

        val first = checkNotNull(semantics.getContext(module))
        assertEquals(TypeConstants.STRING, first.lookupDeclaration(declaration.variableExpression))
        assertEquals(1, evaluations.get())

        val field = GroovySemantics::class.java.getDeclaredField("contextCache")
        field.isAccessible = true
        val cache = field.get(semantics) as Map<*, *>
        (cache[module] as WeakReference<*>).clear()

        val reattached = checkNotNull(semantics.getContext(module))
        assertEquals(TypeConstants.STRING, reattached.lookupDeclaration(declaration.variableExpression))
        assertEquals(1, evaluations.get(), "SoftReference scope cache should avoid rebuilding declarations")
        Reference.reachabilityFence(module)
    }

    @Test
    fun `concurrent acquireContext and resolveType under workspace churn never throw IllegalStateException`() {
        val version = AtomicLong(1)
        val running = AtomicBoolean(true)
        val lookup = object : MemberLookup {
            override val version: Long get() = version.get()
            override fun findField(classFqn: String, fieldName: String): MemberInfo? = null
            override fun findMethod(classFqn: String, methodName: String, arity: Int?): MemberInfo? = null
            override fun getAllMembers(classFqn: String, includeInherited: Boolean): List<MemberInfo> = emptyList()
        }
        val semantics = GroovySemantics(stubSolver, workspaceMemberLookup = lookup)
        val modules = listOf(parse("def a = 'one'"), parse("def b = 42"), parse("def c = 'three'"))
        val expectedTypes = listOf(TypeConstants.STRING, TypeConstants.INT, TypeConstants.STRING)
        val exprs = modules.map { findNode<DeclarationExpression>(it)!!.rightExpression }

        val churner = {
            while (running.get()) {
                version.incrementAndGet()
                Thread.yield()
            }
        }
        val workers = modules.indices.map { idx ->
            {
                repeat(150) {
                    val context = checkNotNull(semantics.getContext(modules[idx]))
                    assertTrue(context.lookupSymbol(if (idx == 0) "a" else if (idx == 1) "b" else "c") != null)
                    assertEquals(expectedTypes[idx], semantics.resolveType(exprs[idx], modules[idx]))
                }
            }
        }
        val executor = Executors.newFixedThreadPool(workers.size + 1)
        try {
            val churnFuture = executor.submit(churner)
            val workerFutures = workers.map { task -> executor.submit(task) }
            workerFutures.forEach { it.get(30, TimeUnit.SECONDS) }
            running.set(false)
            churnFuture.get(10, TimeUnit.SECONDS)
        } finally {
            running.set(false)
            executor.shutdownNow()
        }
    }

    @Test
    fun `interrupted context acquisition propagates cancellation`() {
        val semantics = GroovySemantics(stubSolver)
        val module = parse("def x = 1")
        val executor = Executors.newSingleThreadExecutor()
        try {
            val task = executor.submit {
                Thread.currentThread().interrupt()
                semantics.getContext(module)
            }
            val failure = assertThrows(ExecutionException::class.java) { task.get(30, TimeUnit.SECONDS) }
            assertTrue(failure.cause is java.util.concurrent.CancellationException)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `deprecated lookup rebuilds a collected context for a live injected module`() {
        val semantics = GroovySemantics(stubSolver)
        val module = parse("def x = 'value'")
        semantics.inject(module)
        val field = GroovySemantics::class.java.getDeclaredField("contextCache")
        field.isAccessible = true
        val cache = field.get(semantics) as Map<*, *>
        (cache[module] as WeakReference<*>).clear()
        val expression = findNode<DeclarationExpression>(module)!!.rightExpression
        @Suppress("DEPRECATION")
        assertEquals(TypeConstants.STRING, semantics.resolveType(expression))
        Reference.reachabilityFence(module)
    }

    @Test
    fun `retained context owns module and observes live member updates through collection`() {
        val semantics = GroovySemantics(stubSolver)
        val (module, context) = retainedContext(semantics)
        requestCollection()
        val cls = checkNotNull(module.get()).classes.first { it.name == "Retired" }
        cls.getField("name").type = ClassHelper.int_TYPE
        cls.methods.first { it.name == "label" }.returnType = ClassHelper.int_TYPE
        requestCollection()
        val receiver = SemanticType.Known("Retired")
        assertEquals(TypeConstants.INT, context.getFieldType(receiver, "name"))
        assertEquals(TypeConstants.INT, context.getMethodReturnType(receiver, "label", emptyList()))
        Reference.reachabilityFence(context)
        Reference.reachabilityFence(semantics)
    }

    private fun retainedContext(semantics: GroovySemantics): Pair<WeakReference<ModuleNode>, NativeTypeContext> {
        val module = parse("class Retired { String name; String label() { name } }")
        return WeakReference(module) to checkNotNull(semantics.getContext(module))
    }

    private fun retiredReferences(
        semantics: GroovySemantics,
    ): Pair<WeakReference<ModuleNode>, WeakReference<NativeTypeContext>> {
        val (module, context) = retainedContext(semantics)
        return module to WeakReference(context)
    }

    @Suppress("ExplicitGarbageCollectionCall")
    private fun requestCollection() = System.gc()

    private fun cacheSize(semantics: GroovySemantics): Int {
        val field = GroovySemantics::class.java.getDeclaredField("contextCache")
        field.isAccessible = true
        return (field.get(semantics) as Map<*, *>).size
    }

    @Suppress("ExplicitGarbageCollectionCall", "MagicNumber")
    private fun awaitCollection(reference: WeakReference<ModuleNode>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (reference.get() != null && System.nanoTime() < deadline) {
            System.gc()
            Thread.sleep(20)
        }
    }

    @Test
    fun `concurrent access to cache is thread-safe`() {
        val semantics = GroovySemantics(stubSolver)
        val modules = listOf(parse("def x = 'string'"), parse("def y = 42"))
        runWorkers(
            modules.map { module ->
                {
                    @Suppress("MagicNumber")
                    repeat(100) {
                        semantics.inject(module)
                        assertTrue(semantics.getContext(module) != null)
                    }
                }
            },
        )
        val decl1 = findNode<DeclarationExpression>(modules[0])!!
        assertEquals(TypeConstants.STRING, semantics.resolveType(decl1.rightExpression, modules[0]))
        val decl2 = findNode<DeclarationExpression>(modules[1])!!
        assertEquals(TypeConstants.INT, semantics.resolveType(decl2.rightExpression, modules[1]))
    }

    @Test
    fun `worker assertion failures reach the test thread`() {
        val failure = assertThrows(ExecutionException::class.java) {
            runWorkers(listOf({ assertEquals("expected", "actual") }))
        }
        assertTrue(failure.cause is AssertionError)
    }

    private fun runWorkers(tasks: List<() -> Unit>) {
        val executor = Executors.newFixedThreadPool(tasks.size)
        try {
            val futures = tasks.map { task -> executor.submit { task() } }
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `semantic analysis still works correctly after potential GC`() {
        val code = """
            def a = "first"
            def b = "second"
            def c = a
        """.trimIndent()

        val semantics = GroovySemantics(stubSolver)

        // Create multiple modules and inject them
        val modules = mutableListOf<ModuleNode>()
        @Suppress("MagicNumber") // Test constant for number of modules to create
        repeat(10) {
            modules.add(parse(code))
        }

        // Inject all modules
        modules.forEach { semantics.inject(it) }

        // Keep reference to last module
        val lastModule = modules.last()

        // Clear references to first 9 modules and request GC
        @Suppress("MagicNumber") // Test constant for number of modules to remove
        repeat(9) { modules.removeAt(0) }
        @Suppress("ExplicitGarbageCollectionCall") // Testing WeakHashMap GC behavior
        System.gc()
        @Suppress("MagicNumber") // Test timing constant
        Thread.sleep(100)

        // Verify the remaining module still works correctly
        val decls = findNodes<DeclarationExpression>(lastModule)
        assertEquals(3, decls.size, "Should have three declarations")

        val cRef = decls[2].rightExpression as VariableExpression
        val type = semantics.resolveType(cRef, lastModule)
        assertEquals(TypeConstants.STRING, type, "Variable 'c' should still resolve to String after GC")
    }

    @Test
    fun `multiple modules with same code maintain independent contexts`() {
        val code = """
            def x = "value"
        """.trimIndent()

        val semantics = GroovySemantics(stubSolver)

        // Create multiple distinct ModuleNode instances with same code
        val module1 = parse(code)
        val module2 = parse(code)
        val module3 = parse(code)

        // Inject all modules
        semantics.inject(module1)
        semantics.inject(module2)
        semantics.inject(module3)

        // Get contexts - they should be separate instances
        val context1 = semantics.getContext(module1)
        val context2 = semantics.getContext(module2)
        val context3 = semantics.getContext(module3)

        assertTrue(context1 != null, "Context 1 should exist")
        assertTrue(context2 != null, "Context 2 should exist")
        assertTrue(context3 != null, "Context 3 should exist")

        // Verify all modules resolve correctly
        listOf(module1, module2, module3).forEach { module ->
            val decl = findNode<DeclarationExpression>(module)!!
            val expr = decl.rightExpression as ConstantExpression
            val type = semantics.resolveType(expr, module)
            assertEquals(TypeConstants.STRING, type, "Each module should independently resolve to String")
        }
    }

    @Test
    fun `resolves types of destructured tuple variables in scope`() {
        val code = """
            import java.util.Date

            class Holder {
                def run(def pair) {
                    def (Date d, String s) = pair
                    def (a, b) = [1, "hello"]
                    def usedD = d
                    def usedS = s
                    def usedA = a
                    def usedB = b
                }
            }
        """.trimIndent()

        val module = parse(code)
        val semantics = GroovySemantics(stubSolver)
        val body = module.classes.first { it.name == "Holder" }
            .methods.first { it.name == "run" }.code as BlockStatement
        val decls = body.statements.map { (it as ExpressionStatement).expression as DeclarationExpression }

        assertEquals(SemanticType.Known("java.util.Date"), semantics.resolveType(decls[2].rightExpression, module))
        assertEquals(TypeConstants.STRING, semantics.resolveType(decls[3].rightExpression, module))
        assertEquals(TypeConstants.INT, semantics.resolveType(decls[4].rightExpression, module))
        assertEquals(TypeConstants.STRING, semantics.resolveType(decls[5].rightExpression, module))
    }

    @Test
    fun `spread rhs stops positional scope inference while keeping prefix and explicit types`() {
        val code = """
            import java.util.Date

            class Holder {
                def run() {
                    def (a, b) = [*[1, 2], "tail"]
                    def (e1, e2) = [*[], "tail"]
                    def (head, mid, Date d) = ["prefix", *[1, 2], 42]
                    def usedA = a
                    def usedB = b
                    def usedE1 = e1
                    def usedE2 = e2
                    def usedHead = head
                    def usedMid = mid
                    def usedD = d
                }
            }
        """.trimIndent()

        val module = parse(code)
        val semantics = GroovySemantics(stubSolver)
        val body = module.classes.first { it.name == "Holder" }
            .methods.first { it.name == "run" }.code as BlockStatement
        val refs = body.statements
            .map { (it as ExpressionStatement).expression as DeclarationExpression }
            .filter { !it.isMultipleAssignmentDeclaration }
            .associate { it.variableExpression.name to it.rightExpression }

        assertTrue(semantics.resolveType(refs.getValue("usedA"), module) is SemanticType.Dynamic)
        assertTrue(semantics.resolveType(refs.getValue("usedB"), module) is SemanticType.Dynamic)
        assertTrue(semantics.resolveType(refs.getValue("usedE1"), module) is SemanticType.Dynamic)
        assertTrue(semantics.resolveType(refs.getValue("usedE2"), module) is SemanticType.Dynamic)
        assertEquals(TypeConstants.STRING, semantics.resolveType(refs.getValue("usedHead"), module))
        assertTrue(semantics.resolveType(refs.getValue("usedMid"), module) is SemanticType.Dynamic)
        assertEquals(SemanticType.Known("java.util.Date"), semantics.resolveType(refs.getValue("usedD"), module))
    }

    @Test
    fun `untyped and mixed destructuring from non-list rhs resolves declared and dynamic references`() {
        val code = """
            import java.util.Date

            class Holder {
                def run(def pair) {
                    def (a, b) = pair
                    def (Date d, other) = pair
                    def usedA = a
                    def usedB = b
                    def usedD = d
                    def usedOther = other
                }
            }
        """.trimIndent()

        val module = parse(code)
        val semantics = GroovySemantics(stubSolver)
        val body = module.classes.first { it.name == "Holder" }
            .methods.first { it.name == "run" }.code as BlockStatement
        val refs = body.statements
            .map { (it as ExpressionStatement).expression as DeclarationExpression }
            .filter { !it.isMultipleAssignmentDeclaration }
            .associate { it.variableExpression.name to it.rightExpression }

        assertTrue(semantics.resolveType(refs.getValue("usedA"), module) is SemanticType.Dynamic)
        assertTrue(semantics.resolveType(refs.getValue("usedB"), module) is SemanticType.Dynamic)
        assertEquals(SemanticType.Known("java.util.Date"), semantics.resolveType(refs.getValue("usedD"), module))
        assertTrue(semantics.resolveType(refs.getValue("usedOther"), module) is SemanticType.Dynamic)
    }
}
