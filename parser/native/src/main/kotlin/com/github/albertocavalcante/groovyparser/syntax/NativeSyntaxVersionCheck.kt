// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.syntax

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxCheckResult
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersion
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersionCheck
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.control.CompilationFailedException
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.ErrorCollector
import org.codehaus.groovy.control.MultipleCompilationErrorsException
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.control.messages.SyntaxErrorMessage

/**
 * The [GroovySyntaxVersionCheck] backed by the bundled Groovy parser, registered in `META-INF/services`.
 *
 * The source is parsed and converted to an AST only: no compilation unit exists and no phase operation runs, so no AST
 * transform, `@Grab` or class generation can happen. [VersionSyntaxChecker] then reads the tree.
 */
class NativeSyntaxVersionCheck : GroovySyntaxVersionCheck {
    override fun check(source: String, sourceName: String, target: GroovySyntaxVersion): GroovySyntaxCheckResult = try {
        GroovySyntaxCheckResult.Checked(VersionSyntaxChecker.check(convert(source, sourceName), source, target))
    } catch (e: MultipleCompilationErrorsException) {
        val syntax = e.errorCollector.errors?.filterIsInstance<SyntaxErrorMessage>()?.firstOrNull()?.cause
        GroovySyntaxCheckResult.NotParseable(
            syntax?.originalMessage ?: e.message?.lineSequence()?.firstOrNull() ?: "not parseable",
            syntax?.line?.takeIf { it > 0 },
            syntax?.startColumn?.takeIf { it > 0 },
        )
    } catch (e: CompilationFailedException) {
        GroovySyntaxCheckResult.NotParseable(e.message?.lineSequence()?.firstOrNull() ?: "not parseable")
    } catch (_: StackOverflowError) {
        GroovySyntaxCheckResult.NotParseable("too deeply nested")
    }

    private fun convert(source: String, name: String): ModuleNode {
        val config = CompilerConfiguration()
        return SourceUnit(name, source, config, null, ErrorCollector(config)).run {
            parse()
            completePhase()
            nextPhase()
            convert()
            ast
        }
    }
}
