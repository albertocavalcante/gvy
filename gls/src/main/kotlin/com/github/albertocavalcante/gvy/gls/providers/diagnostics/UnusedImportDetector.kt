// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.diagnostics

import com.github.albertocavalcante.nativeapi.SourceAnnotationIndex
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression

/**
 * Detects unused imports by comparing import statements against actual type usage.
 * Uses TypeUsageCollector for deterministic AST-based type collection.
 *
 * Note: Star imports (java.util.*) and static star imports are NOT checked
 * because determining their usage requires resolving all possible types from the package.
 */
object UnusedImportDetector {

    private val logger = KotlinLogging.logger {}

    /**
     * Detect unused imports in a ModuleNode.
     *
     * @return List of ImportNode that are unused (can be regular or static imports)
     */
    fun detectUnusedImports(
        moduleNode: ModuleNode,
        annotations: SourceAnnotationIndex = SourceAnnotationIndex.fromModule(moduleNode),
    ): List<ImportNode> {
        val usedTypes = TypeUsageCollector.collectUsedTypes(moduleNode, includeAnnotations = false)
        val usedStaticMembers = collectUsedStaticMembers(moduleNode)

        val unusedImports = mutableListOf<ImportNode>()

        // Check regular imports (not star imports)
        // For aliased imports like "import ArrayList as AL", we need to check both:
        // - The alias (AL) which is used in source code
        // - The simple type name (ArrayList) which is what TypeUsageCollector finds
        moduleNode.imports.forEach { importNode ->
            val alias = importNode.alias
            val simpleName = importNode.type?.nameWithoutPackage
            val isUsed =
                (alias != null && alias in usedTypes) ||
                    (simpleName != null && simpleName in usedTypes)
            // Collector transforms can erase import annotations after conversion. Use the parser's frozen source
            // provenance so reporting or removing the import cannot dim or delete a meaningful directive.
            if (
                !annotations.isSourceAnnotated(importNode) &&
                !isUsed &&
                annotations.canRuleOutAnnotationUse(importNode)
            ) {
                logger.debug { "Detected unused import: ${importNode.className} (alias: $alias)" }
                unusedImports.add(importNode)
            }
        }

        // Check static imports (not star imports)
        moduleNode.staticImports.values
            .filter { isUnusedStaticImport(it, usedStaticMembers, annotations) }
            .forEach { importNode ->
                logger.debug {
                    "Detected unused static import: ${importNode.className}.${importNode.fieldName} " +
                        "(alias: ${importNode.alias})"
                }
                unusedImports.add(importNode)
            }

        // NOTE: Star imports (moduleNode.starImports) and static star imports
        // (moduleNode.staticStarImports) are NOT checked because it's impractical
        // to determine if any type from the package is used.

        // Log includes both regular and static imports in the total count
        val totalImports = moduleNode.imports.size + moduleNode.staticImports.size
        logger.debug { "Found ${unusedImports.size} unused imports out of $totalImports total" }
        return unusedImports
    }

    private data class StaticMemberRef(val ownerName: String, val memberName: String)

    private data class UsedStaticMembers(
        val unqualifiedNames: Set<String> = emptySet(),
        val qualifiedRefs: Set<StaticMemberRef> = emptySet(),
    ) {
        fun matches(importNode: ImportNode): Boolean {
            val fieldName = importNode.fieldName ?: return false
            val className = importNode.className
            val alias = importNode.alias
            return fieldName in unqualifiedNames ||
                (alias != null && alias in unqualifiedNames) ||
                (className != null && StaticMemberRef(className, fieldName) in qualifiedRefs) ||
                (className != null && alias != null && StaticMemberRef(className, alias) in qualifiedRefs)
        }
    }

    private fun isUnusedStaticImport(
        importNode: ImportNode,
        usedStaticMembers: UsedStaticMembers,
        annotations: SourceAnnotationIndex,
    ): Boolean {
        if (importNode.fieldName == null) return false
        if (annotations.isSourceAnnotated(importNode)) return false
        val isUsed = usedStaticMembers.matches(importNode)
        return !isUsed && annotations.canRuleOutAnnotationUse(importNode)
    }

    /**
     * Collect static member usages in the code, including statically imported field accesses
     * rewritten to `ClassExpression.field` property expressions by Groovy's static import visitor.
     */
    private fun collectUsedStaticMembers(moduleNode: ModuleNode): UsedStaticMembers {
        val staticImportNames = moduleNode.staticImports.values
            .flatMap { listOfNotNull(it.fieldName, it.alias) }
            .toSet()
        if (staticImportNames.isEmpty()) return UsedStaticMembers()

        val importedQualifiedRefs = moduleNode.staticImports.values
            .flatMap { importNode ->
                val className = importNode.className ?: return@flatMap emptyList()
                listOfNotNull(importNode.fieldName, importNode.alias)
                    .map { memberName -> StaticMemberRef(className, memberName) }
            }
            .toSet()

        val usedUnqualifiedNames = mutableSetOf<String>()
        val usedQualifiedRefs = TypeUsageCollector.collectStaticFieldAccesses(moduleNode)
            .mapNotNull { (ownerName, propertyName) ->
                StaticMemberRef(ownerName, propertyName).takeIf { it in importedQualifiedRefs }
            }
            .toMutableSet()
        val visitor = StaticMemberUsageVisitor(
            staticImportNames = staticImportNames,
            importedQualifiedRefs = importedQualifiedRefs,
            usedUnqualifiedNames = usedUnqualifiedNames,
            usedQualifiedRefs = usedQualifiedRefs,
        )

        // Visit class contents - methods, constructors, initializers, and fields
        moduleNode.classes.forEach { classNode ->
            classNode.methods.forEach { method ->
                method.parameters?.forEach { it.initialExpression?.visit(visitor) }
                method.code?.visit(visitor)
            }
            classNode.declaredConstructors.forEach { ctor ->
                ctor.parameters?.forEach { it.initialExpression?.visit(visitor) }
                ctor.code?.visit(visitor)
            }
            classNode.objectInitializerStatements.forEach { it.visit(visitor) }
            classNode.fields.forEach { field ->
                field.initialExpression?.visit(visitor)
            }
        }

        // Visit script statements
        moduleNode.statementBlock?.visit(visitor)

        // Visit top-level methods
        moduleNode.methods.forEach { method ->
            method.parameters?.forEach { it.initialExpression?.visit(visitor) }
            method.code?.visit(visitor)
        }

        return UsedStaticMembers(
            unqualifiedNames = usedUnqualifiedNames,
            qualifiedRefs = usedQualifiedRefs,
        )
    }

    private class StaticMemberUsageVisitor(
        private val staticImportNames: Set<String>,
        private val importedQualifiedRefs: Set<StaticMemberRef>,
        private val usedUnqualifiedNames: MutableSet<String>,
        private val usedQualifiedRefs: MutableSet<StaticMemberRef>,
    ) : CodeVisitorSupport() {

        override fun visitVariableExpression(expression: VariableExpression) {
            val name = expression.name
            UnusedImportDetector.logger.debug {
                "Visiting variable expression: $name (checking against $staticImportNames)"
            }
            if (name in staticImportNames) {
                logger.debug { "Found static import usage: $name" }
                usedUnqualifiedNames += name
            }
            super.visitVariableExpression(expression)
        }

        override fun visitMethodCallExpression(call: MethodCallExpression) {
            // For static method imports like "import static Math.sin",
            // the call might be "sin(x)" without receiver
            val methodName = call.methodAsString
            if (methodName != null && methodName in staticImportNames) {
                usedUnqualifiedNames += methodName
            }
            super.visitMethodCallExpression(call)
        }

        override fun visitStaticMethodCallExpression(call: StaticMethodCallExpression) {
            // Static method calls via import like "emptyList()" become StaticMethodCallExpression
            val methodName = call.method
            val ref = StaticMemberRef(call.ownerType.name, methodName)
            UnusedImportDetector.logger.debug {
                "Visiting static method call: ${ref.ownerName}.${ref.memberName}"
            }
            if (ref in importedQualifiedRefs) {
                logger.debug { "Found static import method usage: ${ref.ownerName}.${ref.memberName}" }
                usedQualifiedRefs += ref
            }
            super.visitStaticMethodCallExpression(call)
        }
    }
}
