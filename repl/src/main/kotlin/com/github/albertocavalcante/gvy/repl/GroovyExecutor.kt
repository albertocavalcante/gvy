// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.repl

import groovy.lang.Binding
import groovy.lang.GroovyShell
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.control.CompilerConfiguration
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Result of executing Groovy code.
 *
 * @property isSuccess Whether execution completed without errors
 * @property value The return value of the last expression (null for void)
 * @property stdout Captured standard output
 * @property stderr Captured standard error
 * @property errorMessage Error message if execution failed
 * @property errorType Error type (e.g., class name) if execution failed
 * @property stackTrace Stack trace lines if execution failed
 */
data class ExecutionResult(
    val isSuccess: Boolean,
    val value: Any? = null,
    val stdout: String = "",
    val stderr: String = "",
    val errorMessage: String? = null,
    val errorType: String? = null,
    val stackTrace: List<String> = emptyList(),
)

/**
 * Groovy code executor with REPL-like session state.
 *
 * Maintains state across executions, capturing stdout/stderr
 * and returning structured results. Built on GroovyShell with shared bindings.
 *
 * **Thread Safety:** This class is thread-safe. All public methods are protected
 * by a [ReentrantLock] to prevent race conditions when used in multi-threaded
 * contexts such as an LSP server. Note that [execute] temporarily redirects
 * global [System.out] and [System.err] streams, which is synchronized to prevent
 * interference between concurrent executions.
 *
 * Use cases:
 * - Jupyter kernel code execution
 * - LSP REPL integration
 * - Interactive Groovy evaluation
 *
 * Inspired by lappsgrid-incubator/jupyter-groovy-kernel (Apache 2.0).
 */
class GroovyExecutor {
    private val logger = KotlinLogging.logger {}
    private val lock = ReentrantLock()
    private val binding = Binding()
    private val config = createCompilerConfiguration()
    private var shell = GroovyShell(javaClass.classLoader, binding, config)

    /**
     * Execute Groovy code and return the result.
     *
     * Variables defined without `def` or types are added to the binding
     * and persist across executions.
     *
     * This method is thread-safe and will block concurrent executions.
     *
     * @param code The Groovy code to execute
     * @return ExecutionResult with value, stdout, stderr, or error info
     */
    fun execute(code: String): ExecutionResult = lock.withLock {
        val stdoutCapture = ByteArrayOutputStream()
        val stderrCapture = ByteArrayOutputStream()
        return GLOBAL_STDIO_LOCK.withLock {
            val originalOut = System.out
            val originalErr = System.err
            val outStream = PrintStream(stdoutCapture, true, Charsets.UTF_8)
            val errStream = PrintStream(stderrCapture, true, Charsets.UTF_8)

            try {
                // Redirect process-global stdout/stderr under a process-wide lock so concurrent
                // GroovyExecutor instances cannot interleave and corrupt System.out/System.err.
                System.setOut(outStream)
                System.setErr(errStream)

                val result = shell.evaluate(code)
                outStream.flush()
                errStream.flush()

                ExecutionResult(
                    isSuccess = true,
                    value = result,
                    stdout = stdoutCapture.toString(Charsets.UTF_8),
                    stderr = stderrCapture.toString(Charsets.UTF_8),
                )
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                failureResult(e, outStream, errStream, stdoutCapture, stderrCapture)
            } catch (e: AssertionError) {
                // Groovy `assert` throws PowerAssertionError (extends AssertionError : Error).
                failureResult(e, outStream, errStream, stdoutCapture, stderrCapture)
            } finally {
                System.setOut(originalOut)
                System.setErr(originalErr)
                outStream.close()
                errStream.close()
            }
        }
    }

    private fun failureResult(
        failure: Throwable,
        outStream: PrintStream,
        errStream: PrintStream,
        stdoutCapture: ByteArrayOutputStream,
        stderrCapture: ByteArrayOutputStream,
    ): ExecutionResult {
        outStream.flush()
        errStream.flush()
        logger.debug { "Execution failed: ${failure.message}" }
        return ExecutionResult(
            isSuccess = false,
            stdout = stdoutCapture.toString(Charsets.UTF_8),
            stderr = stderrCapture.toString(Charsets.UTF_8),
            errorMessage = failure.message ?: failure.toString(),
            errorType = failure.javaClass.simpleName,
            stackTrace = failure.stackTrace.take(MAX_STACK_FRAMES).map { it.toString() },
        )
    }

    /**
     * Reset the executor state, clearing all bindings.
     *
     * This method is thread-safe.
     */
    fun reset(): Unit = lock.withLock {
        binding.variables.clear()
        shell = GroovyShell(javaClass.classLoader, binding, config)
    }

    /**
     * Get current binding variables.
     *
     * Returns an immutable copy of the current bindings, thread-safe.
     */
    @Suppress("UNCHECKED_CAST")
    fun getBindings(): Map<String, Any?> = lock.withLock {
        (binding.variables as Map<String, Any?>).toMap()
    }

    private fun createCompilerConfiguration(): CompilerConfiguration = CompilerConfiguration().apply {
        sourceEncoding = "UTF-8"
    }

    companion object {
        private const val MAX_STACK_FRAMES = 20
        private val GLOBAL_STDIO_LOCK = ReentrantLock()
    }
}
