// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.completion.strategy

import com.github.albertocavalcante.groovyparser.ast.symbols.Symbol
import com.github.albertocavalcante.gvy.gls.compilation.ClassNameQuery
import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.dsl.completion.CompletionsBuilder
import com.github.albertocavalcante.gvy.gls.providers.symbols.isSourceDeclaration
import com.github.albertocavalcante.gvy.semantics.SimpleClassName
import com.github.albertocavalcante.gvy.semantics.displayName
import com.github.albertocavalcante.gvy.semantics.native.displayName
import com.github.albertocavalcante.gvy.semantics.native.displayType
import org.eclipse.lsp4j.CompletionItem
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.lang.reflect.Modifier

/**
 * Strategy for handling import statement completions.
 *
 * Provides completions for:
 * - `static` keyword when typing import statements
 * - Class names from classpath (qualified and simple names)
 * - Static members (methods, fields, properties) for static imports
 * - Static members from workspace classes
 *
 * This is a specialized strategy that is typically invoked early in the completion pipeline
 * when an import statement is detected.
 */
internal class ImportCompletionStrategy(private val compilationService: GroovyCompilationService) {
    /**
     * Adds import-specific completions (static keyword and matching class names).
     */
    suspend fun addImportCompletions(ctx: ImportContext, builder: CompletionsBuilder) {
        val prefix = ctx.prefix.trim()
        // `static` is a candidate while empty or typing a prefix of `static`; a dotted path is a package.
        if (ctx.canSuggestStatic && (ctx.prefix.isBlank() || STATIC_KEYWORD.startsWith(ctx.prefix))) {
            builder.keyword(
                keyword = STATIC_KEYWORD,
                doc = "Static import",
            )
        }

        if (prefix.isBlank()) {
            // TODO(#575): Provide curated suggestions for empty import prefixes.
            //   See: https://github.com/albertocavalcante/gvy/issues/575
            return
        }

        // Handle static member completion (e.g., "import static java.lang.Math.PI")
        if (tryAddStaticMemberCompletions(ctx, builder)) {
            return
        }
        // If className is not found, fall through to normal class completion
        // (it's likely a package path, e.g., "import static org.junit.")

        val workspace = if (ctx.isStatic) emptyList() else workspaceCandidates(prefix)
        val classpath = classpathCandidates(prefix, MAX_IMPORT_COMPLETION_RESULTS - workspace.size)

        val range = Range(
            Position(ctx.line, ctx.replaceRange.start.character),
            Position(ctx.line, ctx.replaceRange.end.character),
        )
        (workspace + classpath)
            .distinctBy { it.name }
            .forEach { candidate ->
                builder.add(
                    CompletionItem().apply {
                        label = candidate.name
                        kind = candidate.kind
                        detail = candidate.name
                        insertText = candidate.name
                        textEdit = Either.forLeft(TextEdit(range, candidate.name))
                    },
                )
            }
    }

    private class Candidate(val name: String, val kind: CompletionItemKind)

    private suspend fun classpathCandidates(prefix: String, maxResults: Int): List<Candidate> {
        if (maxResults <= 0) return emptyList()
        val classpathService = compilationService.classpathService
        val classes = if (prefix.contains('.')) {
            classpathService.findClassesByQualifiedPrefix(prefix, maxResults = maxResults)
        } else {
            classpathService.findClassesByPrefix(prefix, maxResults = maxResults)
        }
        return classes.map { Candidate(it.fullName, CompletionItemKind.Class) }
    }

    /**
     * Workspace candidates for [prefix], at most [MAX_IMPORT_COMPLETION_RESULTS], read lazily from the cached class
     * lists of the held indexes (nothing is compiled):
     * - with a dot, the classes whose container (package, or outer class for a nested class, in source form
     *   `Outer.Inner`) is exactly the text before the last dot, and the next segment of deeper packages, both
     *   filtered by the text after the last dot;
     * - without a dot, top-level classes whose simple name starts with the prefix, and the first segment of
     *   packages that starts with it.
     * Only classes written in source are offered: anonymous, closure, trait-helper and other generated classes
     * are left out, as in the outline and workspace symbols. A class and its package can both match one prefix
     * (`import zo` offers `zoo` and `zoo.Zoologist`). Known limit: a top-level class whose own source name contains
     * `$` is shown as if it were nested.
     */
    private fun workspaceCandidates(prefix: String): List<Candidate> {
        val container = prefix.substringBeforeLast('.', missingDelimiterValue = "")
        val partial = prefix.substringAfterLast('.')
        return compilationService.symbolIndexingService.indexedClasses
            .filter { it.packageName?.isNotEmpty() == true && it.isSourceDeclaration() }
            .flatMap { workspaceCandidates(it, container, partial).asSequence() }
            .distinctBy { it.name }
            .take(MAX_IMPORT_COMPLETION_RESULTS)
            .toList()
    }

    private fun workspaceCandidates(symbol: Symbol.Class, container: String, partial: String): List<Candidate> {
        val packageName = symbol.packageName.orEmpty()
        val sourceName = SimpleClassName(symbol.name).displayName()
        if ('$' in sourceName) return emptyList()
        val fqn = "$packageName.$sourceName"
        val inContainer = fqn.substringBeforeLast('.') == container || (container.isEmpty() && '.' !in sourceName)
        val classMatch = inContainer && sourceName.substringAfterLast('.').startsWith(partial, ignoreCase = true)
        val segment = packageSegmentBelow(packageName, container)
        val packageMatch = segment != null && segment.startsWith(partial, ignoreCase = true)
        return listOfNotNull(
            Candidate(fqn, CompletionItemKind.Class).takeIf { classMatch },
            segment?.takeIf { packageMatch }
                ?.let { Candidate(if (container.isEmpty()) it else "$container.$it", CompletionItemKind.Module) },
        )
    }

    /** The package segment right after [container] in [packageName], or null when it is not below [container]. */
    private fun packageSegmentBelow(packageName: String, container: String): String? = when {
        container.isEmpty() -> packageName.substringBefore('.')
        packageName.startsWith("$container.") -> packageName.removePrefix("$container.").substringBefore('.')
        else -> null
    }

    /**
     * Try to add static member completions for import statements.
     *
     * This helper extracts the logic for handling static imports like "import static java.lang.Math.PI".
     *
     * @return true if static member completions were added (indicating no need for further processing)
     */
    private fun tryAddStaticMemberCompletions(ctx: ImportContext, builder: CompletionsBuilder): Boolean {
        // Only if we can actually find the class on the classpath
        val staticClassName = when {
            ctx.isStaticMemberCompletion -> ctx.staticClassName
            ctx.isStatic && ctx.prefix.contains('.') -> ctx.prefix.substringBeforeLast('.')
            else -> null
        }
        val staticMemberPrefix = when {
            ctx.isStaticMemberCompletion -> ""
            ctx.isStatic && ctx.prefix.contains('.') -> ctx.prefix.substringAfterLast('.')
            else -> null
        }

        if (staticClassName == null) {
            return false
        }

        val workspaceFound = addWorkspaceStaticMemberCompletions(
            className = staticClassName,
            ctx = ctx,
            builder = builder,
            memberPrefix = staticMemberPrefix,
        )

        val classpathService = compilationService.classpathService
        val classpathFound = classpathService.loadClass(staticClassName) != null
        if (classpathFound) {
            addStaticMethodCompletions(staticClassName, ctx, staticMemberPrefix, builder)
            addStaticFieldCompletions(staticClassName, ctx, staticMemberPrefix, builder)
        }

        return workspaceFound || classpathFound
    }

    /**
     * Adds static member completions for workspace-defined classes.
     *
     * @return true if any members were added.
     */
    private fun addWorkspaceStaticMemberCompletions(
        className: String,
        ctx: ImportContext,
        builder: CompletionsBuilder,
        memberPrefix: String?,
    ): Boolean {
        val classSymbols = findWorkspaceClassSymbols(className)
            .distinctBy { it.fullyQualifiedName.ifBlank { it.name } }
        if (classSymbols.isEmpty()) return false

        val range = Range(
            Position(ctx.line, ctx.replaceRange.start.character),
            Position(ctx.line, ctx.replaceRange.end.character),
        )

        var added = false
        val staticFieldNames = mutableSetOf<String>()
        classSymbols.forEach { classSymbol ->
            val memberContext = StaticMemberContext(
                classSymbol = classSymbol,
                qualifier = classSymbol.fullyQualifiedName.ifBlank { className },
                memberPrefix = memberPrefix,
                range = range,
            )

            if (addStaticMethodCompletions(memberContext, builder)) {
                added = true
            }

            if (addStaticFieldCompletions(memberContext, staticFieldNames, builder)) {
                added = true
            }

            if (addStaticPropertyCompletions(memberContext, staticFieldNames, builder)) {
                added = true
            }
        }
        return added
    }

    private data class StaticMemberContext(
        val classSymbol: Symbol.Class,
        val qualifier: String,
        val memberPrefix: String?,
        val range: Range,
    )

    /**
     * Add static method completions for a workspace class symbol.
     *
     * @return true if any completions were added
     */
    private fun addStaticMethodCompletions(ctx: StaticMemberContext, builder: CompletionsBuilder): Boolean {
        var added = false
        ctx.classSymbol.methods
            .filter { Modifier.isStatic(it.modifiers) && Modifier.isPublic(it.modifiers) }
            .filter { ctx.memberPrefix.isNullOrEmpty() || it.name.startsWith(ctx.memberPrefix) }
            .forEach { method ->
                val returnType = method.returnType?.displayName() ?: "def"
                val params = method.parameters.joinToString(", ") { it.displayType() }
                builder.add(
                    CompletionItem().apply {
                        label = method.name
                        kind = CompletionItemKind.Method
                        detail = "$returnType ${method.name}($params)"
                        insertText = method.name
                        textEdit = Either.forLeft(TextEdit(ctx.range, "${ctx.qualifier}.${method.name}"))
                    },
                )
                added = true
            }
        return added
    }

    /**
     * Add static field completions for a workspace class symbol.
     *
     * @return true if any completions were added
     */
    private fun addStaticFieldCompletions(
        ctx: StaticMemberContext,
        staticFieldNames: MutableSet<String>,
        builder: CompletionsBuilder,
    ): Boolean {
        var added = false
        ctx.classSymbol.fields
            .filter { Modifier.isStatic(it.modifiers) && Modifier.isPublic(it.modifiers) }
            .filter { ctx.memberPrefix.isNullOrEmpty() || it.name.startsWith(ctx.memberPrefix) }
            .forEach { field ->
                val type = field.type?.displayName() ?: "def"
                builder.add(
                    CompletionItem().apply {
                        label = field.name
                        kind = if (Modifier.isFinal(field.modifiers)) {
                            CompletionItemKind.Constant
                        } else {
                            CompletionItemKind.Field
                        }
                        detail = "$type ${field.name}"
                        insertText = field.name
                        textEdit = Either.forLeft(TextEdit(ctx.range, "${ctx.qualifier}.${field.name}"))
                    },
                )
                staticFieldNames.add(field.name)
                added = true
            }
        return added
    }

    /**
     * Add static property completions for a workspace class symbol.
     *
     * @return true if any completions were added
     */
    private fun addStaticPropertyCompletions(
        ctx: StaticMemberContext,
        staticFieldNames: Set<String>,
        builder: CompletionsBuilder,
    ): Boolean {
        var added = false
        ctx.classSymbol.properties
            .filter { Modifier.isStatic(it.modifiers) && Modifier.isPublic(it.modifiers) }
            .filter { property -> property.name !in staticFieldNames }
            .filter { property -> ctx.memberPrefix.isNullOrEmpty() || property.name.startsWith(ctx.memberPrefix) }
            .forEach { property ->
                val type = property.type?.displayName() ?: "def"
                builder.add(
                    CompletionItem().apply {
                        label = property.name
                        kind = CompletionItemKind.Property
                        detail = "$type ${property.name}"
                        insertText = property.name
                        textEdit = Either.forLeft(TextEdit(ctx.range, "${ctx.qualifier}.${property.name}"))
                    },
                )
                added = true
            }
        return added
    }

    /**
     * Adds completions for static methods when completing static imports (classpath version).
     */
    private fun addStaticMethodCompletions(
        className: String,
        ctx: ImportContext,
        memberPrefix: String?,
        builder: CompletionsBuilder,
    ) {
        val methods = compilationService.classpathService.getMethods(className)
            .filter { it.isStatic && it.isPublic }
            .filter { memberPrefix.isNullOrEmpty() || it.name.startsWith(memberPrefix) }

        val range = Range(
            Position(ctx.line, ctx.replaceRange.start.character),
            Position(ctx.line, ctx.replaceRange.end.character),
        )

        methods.forEach { method ->
            builder.add(
                CompletionItem().apply {
                    label = method.name
                    kind = CompletionItemKind.Method
                    detail = "${method.returnType} ${method.name}(${method.displayParameters.joinToString(", ")})"
                    insertText = method.name
                    textEdit = Either.forLeft(TextEdit(range, "$className.${method.name}"))
                },
            )
        }
    }

    /**
     * Adds completions for static fields and constants when completing static imports.
     */
    private fun addStaticFieldCompletions(
        className: String,
        ctx: ImportContext,
        memberPrefix: String?,
        builder: CompletionsBuilder,
    ) {
        val fields = compilationService.classpathService.getFields(className)
            .filter { it.isStatic && it.isPublic }
            .filter { memberPrefix.isNullOrEmpty() || it.name.startsWith(memberPrefix) }

        val range = Range(
            Position(ctx.line, ctx.replaceRange.start.character),
            Position(ctx.line, ctx.replaceRange.end.character),
        )

        fields.forEach { field ->
            builder.add(
                CompletionItem().apply {
                    label = field.name
                    kind = if (field.isFinal) CompletionItemKind.Constant else CompletionItemKind.Field
                    detail = "${field.type} ${field.name}"
                    textEdit = Either.forLeft(TextEdit(range, "$className.${field.name}"))
                },
            )
        }
    }

    /**
     * Finds workspace class symbols by fully qualified name or simple name.
     */
    private fun findWorkspaceClassSymbols(className: String): List<Symbol.Class> {
        val isFqn = className.contains('.')
        return compilationService.symbolIndexingService
            .findClasses(ClassNameQuery.Exact(className.substringAfterLast('.')))
            .filter { symbol -> !isFqn || symbol.fullyQualifiedName == className }
    }

    /**
     * Context information for import statement completions.
     *
     * @property prefix The text after "import" or "import static" (e.g., "java.util.L" or "java.lang.Math.")
     * @property isStatic Whether this is a static import
     * @property canSuggestStatic Whether we can suggest the "static" keyword
     * @property line The line number of the import statement
     * @property replaceRange The range to replace when inserting completion
     */
    data class ImportContext(
        val prefix: String,
        val isStatic: Boolean,
        val canSuggestStatic: Boolean,
        val line: Int,
        val replaceRange: Range,
    ) {
        // Static member completion is when we have a fully qualified class name followed by a dot
        // e.g., "import static java.lang.Math." (cursor after dot)
        // NOT "import static java.lang.Math" (cursor at end of class name)
        val isStaticMemberCompletion: Boolean
            get() = isStatic && prefix.endsWith('.') && prefix.substringBeforeLast('.').contains('.')

        val staticClassName: String?
            get() = if (isStaticMemberCompletion) prefix.substringBeforeLast('.') else null
    }

    companion object {
        private const val MAX_IMPORT_COMPLETION_RESULTS = 50
        private const val STATIC_KEYWORD = "static"
    }
}
