// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import com.github.albertocavalcante.groovyparser.api.untrusted.UntrustedAstParser
import com.github.albertocavalcante.groovyparser.api.untrusted.UntrustedParseLimits
import com.github.albertocavalcante.groovyparser.api.untrusted.UntrustedParseResult
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.ast.stmt.Statement

/** Thrown for any construct outside the declarative subset; carries the reason shown to the user. */
internal class Rejection(
    message: String,
    val line: Int? = null,
    val column: Int? = null,
    val endColumn: Int? = null,
    val endLine: Int? = null,
) : RuntimeException(message, null, false, false)

/**
 * Turns a Groovy-DSL CodeNarc ruleset that came from the workspace into an equivalent **XML** ruleset without
 * ever evaluating the Groovy: the text is parsed to an AST (no compiler phase operation runs, so no transform
 * executes) and only a small declarative vocabulary is read out of it. CodeNarc then loads the generated XML.
 *
 * Accepted: one top-level `ruleset { ... }` containing `description '...'`, bare rule names, rules with literal
 * properties (`Rule { prop = 1 }`, `Rule(prop: 1)`) and `ruleset('rulesets/<name>.xml') { include/exclude 'Rule';
 * Rule { prop = 1 } }`. Ruleset references are limited to CodeNarc's bundled classpath XML files under `rulesets/`.
 * Anything else (calls, constructors, property access, expression GStrings, `evaluate`, `rule(...)`,
 * filesystem or `file:` references, imports, extra classes or methods) rejects the whole file.
 *
 * The DSL lets those entries appear in any order, but CodeNarc validates the XML against its schema, which fixes the
 * order of elements. The output is therefore written in schema order ([TopLevel], [ReferenceEntries]); CodeNarc's
 * meaning does not depend on the order in either form.
 */
internal object WorkspaceRulesetInterpreter {
    /** Largest ruleset file read at all (bytes); well above [UntrustedParseLimits.maxChars] for multi-byte text. */
    const val MAX_FILE_BYTES = 256L * 1024

    private val LIMITS = UntrustedParseLimits()
    private val CLASSPATH_RULESET = Regex("rulesets/[A-Za-z0-9_-]+\\.xml")

    sealed interface Result {
        data class Accepted(val xml: String, val referencePaths: Set<String>) : Result
        data class Rejected(
            val reason: String,
            val line: Int? = null,
            val column: Int? = null,
            val endColumn: Int? = null,
            val contentHash: String? = null,
            val endLine: Int? = null,
        ) : Result
    }

    fun interpret(text: String): Result {
        val parsed = UntrustedAstParser.parse(text, "workspace-ruleset", LIMITS)
        return when (parsed) {
            is UntrustedParseResult.Rejected -> Result.Rejected(parsed.reason)
            is UntrustedParseResult.Parsed -> try {
                render(parsed.module)
            } catch (e: Rejection) {
                Result.Rejected(e.message ?: "rejected", e.line, e.column, e.endColumn, endLine = e.endLine)
            }
        }
    }

    private fun render(module: ModuleNode): Result.Accepted {
        val extra = module.imports.isNotEmpty() || module.starImports.isNotEmpty() ||
            module.staticImports.isNotEmpty() || module.staticStarImports.isNotEmpty() ||
            module.packageName != null || module.methods.isNotEmpty() || module.classes.size > 1
        if (extra) fail("imports, package, classes or methods are not allowed")
        val top = (module.statementBlock as BlockStatement).statements.singleOrNull()
            ?: fail("expected a single top-level ruleset { ... }")
        val call = callOf(top)
        if (call == null || call.methodAsString != "ruleset") fail("the top-level statement must be ruleset { ... }")
        val topClosure = args(call).singleOrNull() as? ClosureExpression
            ?: fail("the top-level statement must be ruleset { ... }")

        val children = TopLevel()
        body(topClosure, children)
        val xml = buildString {
            append("<?xml version=\"1.0\"?>\n<ruleset xmlns=\"http://codenarc.org/ruleset/1.0\">\n")
            append(children.description).append(children.references).append(children.rules)
            append("</ruleset>\n")
        }
        return Result.Accepted(xml, children.referencePaths.toSet())
    }

    /** The children of `<ruleset>`, kept apart so they are written in schema order: description, references, rules. */
    private class TopLevel {
        val description = StringBuilder()
        val references = StringBuilder()
        val referencePaths = mutableSetOf<String>()
        val rules = StringBuilder()
    }

    /** The children of `<ruleset-ref>`, kept apart to be written in schema order: rule-config, include, exclude. */
    private class ReferenceEntries {
        val ruleConfigs = StringBuilder()
        val includes = StringBuilder()
        val excludes = StringBuilder()
    }

    private fun body(closure: ClosureExpression, top: TopLevel) {
        for (statement in statementsOf(closure)) {
            val expression = (statement as? ExpressionStatement)?.expression ?: fail("unsupported statement")
            when {
                expression is VariableExpression -> rule(expression.name, emptyMap(), top.rules)
                expression is MethodCallExpression -> bodyCall(statement, top)
                else -> fail("unsupported expression: ${expression.text}")
            }
        }
    }

    private fun bodyCall(statement: Statement, top: TopLevel) {
        val call = callOf(statement) ?: fail("qualified or dynamic call")
        val name = call.methodAsString ?: fail("dynamic method name")
        val arguments = args(call)
        when (name) {
            "description" -> description(stringArg(arguments), top.description)
            "ruleset" -> ruleSetReference(call, top)
            else -> rule(name, properties(call), top.rules)
        }
    }

    /**
     * CodeNarc's schema allows one description and CodeNarc does not use it, so later ones are dropped. Each must still
     * be a string literal.
     */
    private fun description(text: String, out: StringBuilder) {
        if (out.isNotEmpty()) return
        out.append("  <description>").append(xml(text)).append("</description>\n")
    }

    private fun ruleSetReference(call: MethodCallExpression, top: TopLevel) {
        val arguments = args(call).filter { it !is ClosureExpression }
        val path = stringArg(arguments)
        if (!CLASSPATH_RULESET.matches(path)) fail("only classpath rulesets/*.xml references are allowed: $path")
        if (org.codenarc.CodeNarcRunner::class.java.classLoader.getResource(path) == null) {
            val literal = arguments.single()
            throw Rejection(
                "Bundled CodeNarc ruleset not found: $path",
                literal.lineNumber,
                literal.columnNumber,
                literal.lastColumnNumber,
                literal.lastLineNumber,
            )
        }
        top.referencePaths += path
        val out = top.references
        out.append("  <ruleset-ref path=\"").append(xml(path)).append("\"")
        val closure = closureOf(call.arguments)
        if (closure == null) {
            out.append("/>\n")
            return
        }
        out.append(">\n")
        val entries = ReferenceEntries()
        for (statement in statementsOf(closure)) {
            referenceEntry(statement, entries)
        }
        out.append(entries.ruleConfigs).append(entries.includes).append(entries.excludes)
        out.append("  </ruleset-ref>\n")
    }

    private fun referenceEntry(statement: Statement, entries: ReferenceEntries) {
        val call = callOf(statement) ?: fail("unsupported statement inside ruleset(...)")
        val name = call.methodAsString ?: fail("dynamic method name inside ruleset(...)")
        when (name) {
            "include" -> ruleNames(call, name, entries.includes)
            "exclude" -> ruleNames(call, name, entries.excludes)
            else -> {
                requireRule(name)
                val out = entries.ruleConfigs
                out.append("    <rule-config name=\"").append(xml(name)).append("\">\n")
                properties(call).forEach { (key, value) -> property(key, value, "      ", out) }
                out.append("    </rule-config>\n")
            }
        }
    }

    /** `include 'A', 'B'` or `exclude 'A'`: one element per rule name. */
    private fun ruleNames(call: MethodCallExpression, element: String, out: StringBuilder) {
        val names = args(call)
        if (names.isEmpty()) fail("$element needs rule names")
        for (argument in names) {
            val rule = (argument as? ConstantExpression)?.value as? String ?: fail("$element takes string literals")
            if (!NAME.matches(rule)) fail("bad rule name: $rule")
            out.append("    <$element name=\"").append(xml(rule)).append("\"/>\n")
        }
    }
}
