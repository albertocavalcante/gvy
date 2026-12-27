// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.nativeapi

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.SymbolTable
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.SourceUnit

/**
 * Output of a parser invocation.
 */
data class ParseResult(
    val ast: ModuleNode?,
    val compilationUnit: CompilationUnit,
    val sourceUnit: SourceUnit,
    val diagnostics: List<ParserDiagnostic>,
    val symbolTable: SymbolTable,
    val astModel: GroovyAstModel,
    /**
     * Token classification index for determining whether a given offset is within a comment,
     * string literal, or GString.
     *
     * May be `null` for backward compatibility when token classification information
     * is not available or not required by the caller.
     */
    val tokenIndex: com.github.albertocavalcante.groovyparser.tokens.GroovyTokenIndex? = null,
    /** What the parser gave up to produce this result; undegraded unless stated otherwise. */
    val outcome: ParseOutcome = ParseOutcome(),
    /** Immutable source annotation evidence from this compilation, before rewriting or policy stripping. */
    val sourceAnnotations: SourceAnnotationIndex = SourceAnnotationIndex.UNAVAILABLE,
    /** Exact ordered inputs used for this compile. Null for older or synthetic results without that evidence. */
    val classpathInputs: NativeClasspathInputs? = null,
    /** Work observed for this invocation; null for older or synthetic results. */
    val compilationWork: CompilationWork? = null,
) {
    val isSuccessful: Boolean = diagnostics.none { it.severity == ParserSeverity.ERROR }
}

/**
 * Work observed during one native parse. An attempt starts immediately before invoking Groovy's compiler;
 * retry counts partition subsequent attempts by the reason that initiated them. AST starts and completions count
 * parser-plugin calls, including companion sources and generated stubs, not just distinct project files. A failed
 * AST build starts but does not complete. Cancellation that throws returns no [ParseResult] and thus no snapshot.
 */
data class CompilationWork(
    val compilerAttempts: Long,
    val astBuildsStarted: Long,
    val astBuildsCompleted: Long,
    val stubRetries: Long,
    val exclusionRetries: Long,
    val conversionRetries: Long,
    val overflowRetries: Long,
    /** Breakdown of completed AST builds. Absent when any contributing producer lacked this measurement. */
    val astOrigins: AstBuildOrigins? = null,
    val stubReasons: StubRetryReasons? = null,
)

/** Each stub retry belongs to exactly one group, even if a round learned several names. */
data class StubRetryReasons(
    val unresolved: Long = 0,
    val correction: Long = 0,
    val locatorCap: Long = 0,
    val mixed: Long = 0,
)

/** Source roles at the point the compiler acquired them. No paths, content or compiler references. */
data class AstBuildOrigins(
    val requested: Long = 0,
    val open: Long = 0,
    val workspace: Long = 0,
    val located: Long = 0,
    val generated: Long = 0,
    val other: Long = 0,
)
