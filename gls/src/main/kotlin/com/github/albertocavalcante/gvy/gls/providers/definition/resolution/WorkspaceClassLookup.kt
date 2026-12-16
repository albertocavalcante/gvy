// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.definition.resolution

import com.github.albertocavalcante.groovyparser.ast.symbols.Symbol
import com.github.albertocavalcante.gvy.gls.compilation.ClassNameQuery
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ModuleNode
import java.net.URI

/** A class declared in a workspace file: its [node] and the [uri] of the file that declares it. */
data class WorkspaceClass(val node: ClassNode, val uri: URI)

/** Finds the declaration of a class, by name, among the workspace's source files. */
class WorkspaceClassLookup(private val compilationService: GroovyCompilationService) {

    private val logger = KotlinLogging.logger {}

    /**
     * The workspace declaration of [className] (simple or fully qualified) as referenced from [fromUri], or null.
     *
     * Workspace classes with this simple name are taken in file order (#1312). A class whose fully qualified name
     * is exactly the reference wins (#1336): `b.Shared` must not open `a.Shared`. Without such a class, the
     * simple name decides and each file offers its first match.
     */
    suspend fun find(className: String, fromUri: URI): WorkspaceClass? {
        val simpleClassName = className.substringAfterLast('.')
        val matches = compilationService.symbolIndexingService.findClasses(ClassNameQuery.Exact(simpleClassName))
        val exact = if (className.contains('.') || referencedFromDefaultPackage(fromUri)) {
            matches.filter { it.fullyQualifiedName == className }.ifEmpty { nestedExactMatches(className) }
        } else {
            emptyList()
        }
        // Exact matches first; if none loads, the simple-name candidates follow as before.
        val candidates = (exact + matches.distinctBy { it.uri }).distinct()
        for (matchingSymbol in candidates) {
            val uri = matchingSymbol.uri
            val classNode = loadClassNodeFromAst(uri, matchingSymbol.fullyQualifiedName)
            if (classNode != null) return WorkspaceClass(classNode, uri)
            logger.warn { "Symbol found in index but ClassNode not found in AST for $className at $uri" }
        }
        return null
    }

    /**
     * A nested class written in source form (`b.Outer.Inner`) is indexed under its binary name
     * (`b.Outer$Inner`): turn trailing dots into `$`, innermost first, until a class matches exactly (#1375).
     */
    private fun nestedExactMatches(className: String): List<Symbol.Class> {
        var candidate = className
        while (candidate.contains('.')) {
            candidate = candidate.substringBeforeLast('.') + '$' + candidate.substringAfterLast('.')
            val name = candidate
            val found = compilationService.symbolIndexingService
                .findClasses(ClassNameQuery.Exact(name.substringAfterLast('.')))
                .filter { it.fullyQualifiedName == name }
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    /**
     * A bare name is the full name of a default-package class, but only default-package code can use such a
     * class on the JVM. Packaged (or unknown) referencing files keep the URI-order simple-name result.
     */
    private fun referencedFromDefaultPackage(documentUri: URI): Boolean {
        val module = compilationService.getAst(documentUri) as? ModuleNode ?: return false
        return module.packageName.isNullOrBlank()
    }

    @Suppress("ReturnCount") // Multiple validation checks require early returns
    private suspend fun loadClassNodeFromAst(uri: URI, className: String): ClassNode? {
        // Ensure the file is compiled (handles case where file is in index but not yet compiled)
        val compilationResult = compilationService.ensureCompiled(uri)
        if (compilationResult == null) {
            logger.warn {
                "Cannot load AST for $uri - file not compiled and no active compilation found. " +
                    "This may indicate the file was deleted or is not accessible."
            }
            return null
        }

        val ast = compilationService.getAst(uri)
        if (ast == null) {
            logger.warn {
                "AST is null for $uri after ensureCompiled returned successfully. " +
                    "This indicates a cache inconsistency."
            }
            return null
        }

        val moduleNode = ast as? ModuleNode
        if (moduleNode == null) {
            logger.warn {
                "AST for $uri is not a ModuleNode (actual type: ${ast.javaClass.simpleName}). " +
                    "This parser may not be supported for cross-file resolution."
            }
            return null
        }

        val classNode = moduleNode.classes.find { it.name == className }
        if (classNode == null) {
            logger.debug {
                "ClassNode $className not found in ModuleNode.classes for $uri. " +
                    "Available classes: [${moduleNode.classes.joinToString { it.name }}]"
            }
        }

        return classNode
    }
}
