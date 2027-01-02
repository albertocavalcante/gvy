// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import org.codehaus.groovy.ast.AnnotatedNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.DynamicVariable
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.ArrayExpression
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.CatchStatement
import org.codehaus.groovy.ast.stmt.ForStatement
import org.codehaus.groovy.syntax.Types
import java.util.Collections
import java.util.IdentityHashMap

private val PRIMITIVE_TYPE_NAMES = setOf(
    "boolean", "byte", "char", "short", "int", "long", "float", "double", "void",
)

/** Unique sorted symbols referenced in this file through a star import (`import pkg.*` or `import static ...*`). */
data class StarImportUsage(val usedSymbols: List<String>)

/**
 * Analyzes which symbols in [moduleNode] are referenced via the star import [importNode].
 * Returns null if [importNode] is not a star import.
 */
fun analyzeStarImportUsage(
    importNode: ImportNode,
    moduleNode: ModuleNode?,
    sourceText: String? = null,
    loadClassFileNode: ((String) -> ClassNode?)? = null,
): StarImportUsage? {
    if (!importNode.isStar || moduleNode == null) return null
    val symbols = if (importNode.isStatic) {
        collectStaticStarUsages(importNode, moduleNode, sourceText, loadClassFileNode)
    } else {
        collectPackageStarUsages(importNode, moduleNode)
    }
    return StarImportUsage(symbols.sorted())
}

private fun collectPackageStarUsages(importNode: ImportNode, moduleNode: ModuleNode): Set<String> {
    val targetPackage = importNode.packageName?.removeSuffix(".")?.takeIf { it.isNotBlank() } ?: return emptySet()
    val explicitImports = moduleNode.imports.orEmpty().mapNotNullTo(HashSet()) { imp ->
        imp.alias?.takeIf { it.isNotBlank() } ?: imp.className?.substringAfterLast('.')
    }
    val collector = PackageStarUsageCollector(targetPackage, explicitImports, moduleNode)
    collector.visitModule(moduleNode)
    return collector.usedSymbols
}

private fun collectStaticStarUsages(
    importNode: ImportNode,
    moduleNode: ModuleNode,
    sourceText: String?,
    loadClassFileNode: ((String) -> ClassNode?)?,
): Set<String> {
    val targetFqn = importNode.type?.redirect()?.name ?: importNode.className ?: return emptySet()
    val explicitStatic = moduleNode.staticImports.orEmpty().keys.toSet()
    val targetClass = moduleNode.classes.firstOrNull { it.name == targetFqn }
        ?: importNode.type?.redirect()?.takeIf { it.isPrimaryClassNode || it.isResolved }
        ?: loadClassFileNode?.invoke(targetFqn)
    val collector = StaticStarUsageCollector(targetFqn, targetClass, explicitStatic, sourceText)
    collector.visitModule(moduleNode)
    return collector.usedSymbols
}

private class PackageStarUsageCollector(
    private val targetPackage: String,
    private val explicitImports: Set<String>,
    private val moduleNode: ModuleNode,
) {
    val usedSymbols = LinkedHashSet<String>()
    private val visitedTypes = Collections.newSetFromMap(IdentityHashMap<ClassNode, Boolean>())
    private val visitedInitializers = Collections.newSetFromMap(IdentityHashMap<Expression, Boolean>())
    private val samePackage = moduleNode.packageName?.removeSuffix(".") == targetPackage
    private val codeVisitor = CodeCollector()

    fun visitModule(module: ModuleNode) {
        module.`package`?.let(::collectAnnotations)
        module.classes.orEmpty().forEach(::visitClass)
        module.statementBlock?.visit(codeVisitor)
        module.methods.orEmpty().forEach(::visitMethod)
    }

    private fun visitClass(cls: ClassNode) {
        if (cls.isSynthetic) return
        collectAnnotations(cls)
        cls.unresolvedSuperClass?.takeIf { it.nameWithoutPackage != "Object" }?.let(::recordType)
        cls.unresolvedInterfaces?.forEach(::recordType)
        cls.genericsTypes?.forEach { gt ->
            gt.upperBounds?.forEach(::recordType)
            gt.lowerBound?.let(::recordType)
        }
        cls.objectInitializerStatements.orEmpty().forEach { it.visit(codeVisitor) }
        cls.fields.orEmpty().forEach(::visitField)
        cls.properties.orEmpty().forEach(::visitProperty)
        cls.declaredConstructors.orEmpty().forEach(::visitMethod)
        cls.methods.orEmpty().forEach(::visitMethod)
        cls.innerClasses?.forEach(::visitClass)
    }

    private fun visitField(field: FieldNode) {
        if (field.isSynthetic) return
        collectAnnotations(field)
        recordType(field.type)
        field.initialExpression?.takeIf(visitedInitializers::add)?.visit(codeVisitor)
    }

    private fun visitProperty(property: PropertyNode) {
        collectAnnotations(property)
        recordType(property.type)
        property.initialExpression?.takeIf(visitedInitializers::add)?.visit(codeVisitor)
    }

    private fun visitMethod(method: MethodNode) {
        if (method.isSynthetic) return
        collectAnnotations(method)
        recordType(method.returnType)
        method.genericsTypes?.forEach { gt ->
            gt.upperBounds?.forEach(::recordType)
            gt.lowerBound?.let(::recordType)
        }
        method.exceptions?.forEach(::recordType)
        method.parameters?.forEach { param ->
            collectAnnotations(param)
            recordType(param.type)
            param.initialExpression?.visit(codeVisitor)
        }
        method.code?.visit(codeVisitor)
    }

    private fun collectAnnotations(node: AnnotatedNode) {
        node.annotations.orEmpty().forEach { ann ->
            recordType(ann.classNode)
            ann.members?.values?.forEach { expr -> expr.visit(codeVisitor) }
        }
    }

    private fun recordType(classNode: ClassNode?) {
        if (classNode == null || !visitedTypes.add(classNode)) return
        if (classNode.isArray) {
            recordType(classNode.componentType)
            return
        }
        recordIfInTargetPackage(classNode)
        classNode.genericsTypes?.forEach { gt ->
            gt.type?.let(::recordType)
            gt.upperBounds?.forEach(::recordType)
            gt.lowerBound?.let(::recordType)
        }
    }

    private fun recordIfInTargetPackage(classNode: ClassNode) {
        if (classNode.isGenericsPlaceHolder) return
        val resolved = classNode.redirect()
        val pkg = resolved.packageName ?: return
        if (pkg != targetPackage || samePackage) return
        val written = classNode.unresolvedName.orEmpty()
        if (written.startsWith("$targetPackage.")) return
        val simpleName = resolved.nameWithoutPackage.substringBefore('$')
        if (simpleName.isNotEmpty() && simpleName !in PRIMITIVE_TYPE_NAMES && simpleName !in explicitImports) {
            usedSymbols += simpleName
        }
    }

    private inner class CodeCollector : CodeVisitorSupport() {
        override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
            recordType(call.type)
            call.arguments?.visit(this)
        }

        override fun visitClassExpression(expression: ClassExpression) {
            recordType(expression.type)
            super.visitClassExpression(expression)
        }

        override fun visitDeclarationExpression(expression: DeclarationExpression) {
            collectAnnotations(expression)
            for (variable in expression.declaredVariables()) {
                if (!variable.isDynamicTyped) recordType(variable.originType)
            }
            super.visitDeclarationExpression(expression)
        }

        override fun visitCastExpression(expression: CastExpression) {
            recordType(expression.type)
            super.visitCastExpression(expression)
        }

        override fun visitMethodCallExpression(call: MethodCallExpression) {
            call.genericsTypes?.forEach { gt -> gt.type?.let(::recordType) }
            super.visitMethodCallExpression(call)
        }

        override fun visitCatchStatement(statement: CatchStatement) {
            recordType(statement.variable.type)
            super.visitCatchStatement(statement)
        }

        override fun visitForLoop(forLoop: ForStatement) {
            val variable = forLoop.variable
            if (variable != null && !variable.isDynamicTyped) {
                recordType(variable.originType)
            }
            super.visitForLoop(forLoop)
        }

        override fun visitArrayExpression(expression: ArrayExpression) {
            recordType(expression.elementType)
            super.visitArrayExpression(expression)
        }

        override fun visitClosureExpression(expression: ClosureExpression) {
            expression.parameters?.forEach { param ->
                if (!param.isDynamicTyped) recordType(param.type)
            }
            super.visitClosureExpression(expression)
        }

        override fun visitBinaryExpression(expression: BinaryExpression) {
            if (expression.operation.type == Types.KEYWORD_INSTANCEOF) {
                recordType(expression.rightExpression.type)
            }
            super.visitBinaryExpression(expression)
        }
    }
}

private class StaticStarUsageCollector(
    private val targetFqn: String,
    private val targetClass: ClassNode?,
    private val explicitStatic: Set<String>,
    sourceText: String?,
) : CodeVisitorSupport() {
    val usedSymbols = LinkedHashSet<String>()
    private val lineStarts: IntArray? = sourceText?.let(::buildLineStarts)
    private val text: String? = sourceText
    private val staticMethodNames: Set<String> = targetClass?.methods.orEmpty()
        .filter { it.isStatic && !it.isSynthetic }
        .mapTo(HashSet()) { it.name }
    private val staticFieldNames: Set<String> = buildSet {
        targetClass?.fields.orEmpty().filter { it.isStatic && !it.isSynthetic }.forEach { add(it.name) }
        targetClass?.properties.orEmpty().filter { it.isStatic }.forEach { add(it.name) }
    }
    private val localMethodNamesStack = ArrayDeque<Set<String>>()
    private val visitedInitializers = Collections.newSetFromMap(IdentityHashMap<Expression, Boolean>())

    fun visitModule(module: ModuleNode) {
        module.`package`?.let(::visitAnnotations)
        val scriptMethods = module.methods.orEmpty().mapTo(HashSet()) { it.name }
        localMethodNamesStack.addLast(scriptMethods)
        module.statementBlock?.visit(this)
        module.methods.orEmpty().forEach(::visitMethod)
        localMethodNamesStack.removeLast()
        module.classes.orEmpty().forEach { cls ->
            if (!cls.isSynthetic) visitClass(cls)
        }
    }

    private fun visitClass(cls: ClassNode) {
        visitAnnotations(cls)
        val ownMethods = cls.methods.orEmpty().filterNot { it.isSynthetic }.mapTo(HashSet()) { it.name }
        localMethodNamesStack.addLast(ownMethods)
        cls.fields.orEmpty().forEach { field ->
            visitAnnotations(field)
            field.initialExpression?.takeIf(visitedInitializers::add)?.visit(this)
        }
        cls.properties.orEmpty().forEach { prop ->
            visitAnnotations(prop)
            prop.initialExpression?.takeIf(visitedInitializers::add)?.visit(this)
        }
        cls.objectInitializerStatements.orEmpty().forEach { it.visit(this) }
        cls.declaredConstructors.orEmpty().forEach(::visitMethod)
        cls.methods.orEmpty().forEach(::visitMethod)
        localMethodNamesStack.removeLast()
    }

    private fun visitMethod(method: MethodNode) {
        visitAnnotations(method)
        method.parameters?.forEach { param ->
            visitAnnotations(param)
            param.initialExpression?.visit(this)
        }
        method.code?.visit(this)
    }

    private fun visitAnnotations(node: AnnotatedNode) {
        node.annotations.orEmpty().forEach { ann ->
            ann.members?.values?.forEach { expr -> expr.visit(this) }
        }
    }

    override fun visitDeclarationExpression(expression: DeclarationExpression) {
        visitAnnotations(expression)
        expression.rightExpression?.visit(this)
    }

    override fun visitStaticMethodCallExpression(call: StaticMethodCallExpression) {
        if (call.ownerType.redirect().name == targetFqn && call.method !in explicitStatic) {
            usedSymbols += call.method
        }
        super.visitStaticMethodCallExpression(call)
    }

    override fun visitPropertyExpression(expression: PropertyExpression) {
        val obj = expression.objectExpression
        val propName = expression.propertyAsString
        if (obj is ClassExpression && obj.type.redirect().name == targetFqn && propName != null) {
            val isUnqualifiedStaticImport = isSyntheticClassReceiver(obj, expression)
            if (isUnqualifiedStaticImport && propName !in explicitStatic) {
                usedSymbols += propName
            }
        }
        super.visitPropertyExpression(expression)
    }

    override fun visitMethodCallExpression(call: MethodCallExpression) {
        val methodName = call.methodAsString
        val shadowedLocally = methodName != null && localMethodNamesStack.any { methodName in it }
        val isUnshadowedImplicit = call.isImplicitThis && methodName != null && !shadowedLocally
        if (isUnshadowedImplicit && methodName in staticMethodNames && methodName !in explicitStatic) {
            usedSymbols += methodName
        }
        super.visitMethodCallExpression(call)
    }

    override fun visitVariableExpression(expression: VariableExpression) {
        val accessed = expression.accessedVariable
        val isUnbound = accessed == null || accessed is DynamicVariable
        if (isUnbound && expression.name in staticFieldNames && expression.name !in explicitStatic) {
            usedSymbols += expression.name
        }
        super.visitVariableExpression(expression)
    }

    private fun isSyntheticClassReceiver(obj: ClassExpression, expression: PropertyExpression): Boolean {
        if (obj.lineNumber <= 0) return true
        val prop = expression.property
        if (obj.lineNumber == prop.lineNumber && obj.columnNumber == prop.columnNumber) return true
        return !isPrecededByDot(prop.lineNumber, prop.columnNumber)
    }

    private fun isPrecededByDot(line1Based: Int, col1Based: Int): Boolean {
        val src = text ?: return true
        val starts = lineStarts ?: return true
        val idx = line1Based - 1
        if (idx !in starts.indices || col1Based <= 1) return false
        val lineEnd = if (idx + 1 < starts.size) starts[idx + 1] - 1 else src.length
        var propStart = starts[idx]
        var remaining = col1Based - 1
        while (propStart < lineEnd && remaining > 0) {
            propStart += Character.charCount(src.codePointAt(propStart))
            remaining--
        }
        var i = propStart - 1
        while (i >= 0 && src[i].isWhitespace()) i--
        return i >= 0 && src[i] == '.'
    }

    private companion object {
        fun buildLineStarts(text: String): IntArray {
            val starts = mutableListOf(0)
            for (i in text.indices) {
                if (text[i] == '\n') starts.add(i + 1)
            }
            return starts.toIntArray()
        }
    }
}
