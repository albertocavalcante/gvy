package com.github.albertocavalcante.groovyparser.benchmarks

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.nativeapi.AnnotationCoverage
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.SourceAnnotationIndex
import com.github.albertocavalcante.nativeapi.SourceAnnotationReference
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

/** One warm cursor lookup; construction and compilation happen outside the timed operation. Synthetic scaling input. */
@State(Scope.Thread)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(value = 1, jvmArgsAppend = ["-Xms128m", "-Xmx512m"])
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 5, time = 1)
open class AnnotationLookupBenchmark {
    @Param("32", "512", "4096")
    @JvmField
    var occurrences: Int = 0

    private lateinit var index: SourceAnnotationIndex
    private lateinit var lines: IntArray
    private lateinit var characters: IntArray
    private var cursor = 0

    @Setup
    fun setup() {
        val content = buildString {
            append("class Money {\n")
            repeat(occurrences) { append("@Deprecated String field$it\n") }
            append("}\n")
        }
        val parsed = GroovyParserFacade(CompileStatic::class.java.classLoader).parse(
            ParseRequest(URI.create("file:///benchmark/Money.groovy"), content, compilePhase = Phases.CANONICALIZATION),
        )
        try {
            check(parsed.isSuccessful) { parsed.diagnostics.toString() }
            index = parsed.sourceAnnotations
            check(index.coverage == AnnotationCoverage.Complete)
            check(index.references.size == occurrences)
            lines = IntArray(occurrences) { index.references[it].nameRange.start.line }
            characters = IntArray(occurrences) { index.references[it].nameRange.start.character }
        } finally {
            parsed.compilationUnit.classLoader.close()
        }
    }

    @Benchmark
    fun headAt(): SourceAnnotationReference? {
        val position = cursor
        cursor = (position + 1) % occurrences
        return index.headAt(lines[position], characters[position])
    }
}
