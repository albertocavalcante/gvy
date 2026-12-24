package com.github.albertocavalcante.groovyparser.benchmarks

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.ParseRequest
import groovy.transform.CompileStatic
import org.codehaus.groovy.control.Phases
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Fork
import org.openjdk.jmh.annotations.Measurement
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.Warmup
import java.net.URI
import java.util.concurrent.TimeUnit

/** Full compile, including source capture and existing recovery. This is not isolated visitor time. */
@State(Scope.Thread)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(value = 1, jvmArgsAppend = ["-Xms128m", "-Xmx512m"])
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 5, time = 1)
open class AnnotationParseBenchmark {
    @Param("plain", "collectors", "typeUse", "recursiveGenerics", "malformed")
    @JvmField
    var fixture: String = "plain"

    @Param("conversion", "canonicalization")
    @JvmField
    var phase: String = "conversion"

    private lateinit var parser: GroovyParserFacade
    private lateinit var request: ParseRequest

    @Setup
    fun setup() {
        // Use the same explicit runtime parent on base and candidate; degraded SDK lookup is a different workload.
        parser = GroovyParserFacade(CompileStatic::class.java.classLoader)
        val compilePhase = when (phase) {
            "conversion" -> Phases.CONVERSION
            "canonicalization" -> Phases.CANONICALIZATION
            else -> error("Unknown phase: $phase")
        }
        val content = when (fixture) {
            "plain" -> "class Money { BigDecimal amount; BigDecimal twice() { amount * 2 } }"
            "collectors" -> """
                import groovy.transform.Immutable
                import groovy.transform.CompileStatic
                import groovy.transform.ToString
                @Immutable @CompileStatic class Money { BigDecimal amount; String currency }
            """.trimIndent()
            "typeUse" -> """
                import java.lang.annotation.Target
                import java.lang.annotation.ElementType
                @Target([ElementType.TYPE_USE]) @interface Mark {}
                class Money { List<@Mark String> names; Map<String, List<@Mark Integer>> counts }
            """.trimIndent()
            "recursiveGenerics" -> """
                class Node<T extends Comparable<T>> {
                    T value
                    Node<T> next
                    List<Node<T>> children
                }
            """.trimIndent()
            "malformed" -> "import groovy.transform.Immutable\n@Immutable class Money { List<String> names = ["
            else -> error("Unknown fixture: $fixture")
        }
        request = ParseRequest(URI.create("file:///benchmark/Money.groovy"), content, compilePhase = compilePhase)
        val result = parser.parse(request)
        try {
            check(result.isSuccessful == (fixture != "malformed")) { result.diagnostics.toString() }
        } finally {
            result.compilationUnit.classLoader.close()
        }
    }

    @Benchmark
    fun compile(): Int {
        val result = parser.parse(request)
        return try {
            result.diagnostics.size
        } finally {
            result.compilationUnit.classLoader.close()
        }
    }
}
