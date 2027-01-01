// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.api.internal.ast.isScriptSafe
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.GenericsType
import org.codehaus.groovy.ast.InnerClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.ArrayExpression
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.CatchStatement
import org.codehaus.groovy.ast.stmt.ForStatement
import org.codehaus.groovy.syntax.Types

/** A single-identifier type token resolved at the hover cursor, with tight UTF-16 source offsets. */
data class ResolvedTypeToken(val type: ClassNode, val startOffset: Int, val endOffset: Int)

private const val MAX_SCAN_DEPTH = 16
private const val VARARGS_DOT_COUNT = 3
private const val TRIPLE_QUOTE_LEN = 3

/**
 * Resolves a tight single-identifier type token hover across all syntactic type positions in a [ModuleNode]
 * without mutating shared cached compiler [ClassNode] instances.
 */
object HoverTypeTokens {
    fun findAt(module: ModuleNode, sourceText: String, cursorOffset: Int, cursorLine1Based: Int): ResolvedTypeToken? {
        val lines = SourceLineTable(sourceText)
        val aliases = collectImportAliases(module)
        val helper = TypeSpanHelper(lines, sourceText, cursorOffset, aliases)
        return TypePositionCollector(lines, helper, cursorLine1Based).find(module)
    }
}

/** Convenience entry point delegating to [HoverTypeTokens.findAt]. */
fun findTypeTokenAt(
    module: ModuleNode,
    sourceText: String,
    cursorOffset: Int,
    cursorLine1Based: Int,
): ResolvedTypeToken? = HoverTypeTokens.findAt(module, sourceText, cursorOffset, cursorLine1Based)

private fun collectImportAliases(module: ModuleNode): Map<String, Set<String>> {
    val byFqn = HashMap<String, MutableSet<String>>()
    for (imp in module.imports.orEmpty()) {
        val alias = imp.alias?.takeIf { it.isNotBlank() }
        val fqn = imp.type?.redirect()?.name ?: imp.className
        if (alias != null && fqn != null) {
            byFqn.getOrPut(fqn) { HashSet() }.add(alias)
        }
    }
    return byFqn
}

private class SourceLineTable(val text: String) {
    private val lineStarts: IntArray = buildLineStarts(text)

    fun startOffset(node: ASTNode): Int? = toOffset(node.lineNumber, node.columnNumber)

    fun endOffset(node: ASTNode): Int? = toOffset(node.lastLineNumber, node.lastColumnNumber)

    fun toOffset(line1Based: Int, col1Based: Int): Int? {
        val lineIdx = line1Based - 1
        if (line1Based <= 0 || col1Based <= 0 || lineIdx !in lineStarts.indices) return null
        val lineStart = lineStarts[lineIdx]
        val lineEnd = lineEndOffset(lineIdx)
        val targetCodePoints = col1Based - 1
        var offset = lineStart
        var count = 0
        while (offset < lineEnd && count < targetCodePoints) {
            offset += Character.charCount(text.codePointAt(offset))
            count++
        }
        return offset
    }

    fun containsLine(node: ASTNode, line1Based: Int): Boolean {
        if (node.lineNumber <= 0) return true
        val last = if (node.lastLineNumber > 0) node.lastLineNumber else node.lineNumber
        return line1Based in node.lineNumber..last
    }

    private fun lineEndOffset(lineIdx: Int): Int =
        if (lineIdx + 1 < lineStarts.size) lineStarts[lineIdx + 1] - 1 else text.length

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

private class TypeSpanHelper(
    val lines: SourceLineTable,
    val source: String,
    val cursorOffset: Int,
    private val importAliases: Map<String, Set<String>>,
) {
    fun scanPositionedType(type: ClassNode): ResolvedTypeToken? {
        if (type.lineNumber <= 0) return null
        val start = lines.startOffset(type) ?: return null
        val end = lines.endOffset(type) ?: return null
        return if (cursorOffset in start..end) {
            scanner(start, end).scanType(type, depth = 0)
        } else {
            null
        }
    }

    fun scanTypeInRange(type: ClassNode, start: Int, end: Int): ResolvedTypeToken? {
        if (start >= end || cursorOffset !in start..end) return null
        val effectiveStart = skipLeadingModifiers(source, start, end)
        return scanner(effectiveStart, end).scanType(type, depth = 0)
    }

    fun scanTypeOrFallback(type: ClassNode, start: Int, end: Int, keywordBefore: String): ResolvedTypeToken? =
        scanPositionedType(type) ?: findKeywordEnd(source, start, end, keywordBefore)?.let { kwEnd ->
            scanTypeInRange(type, kwEnd, end)
        }

    fun scanTypeListAfterKeyword(types: List<ClassNode>, start: Int, end: Int, keyword: String): ResolvedTypeToken? {
        types.firstNotNullOfOrNull(::scanPositionedType)?.let { return it }
        val kwEnd = findKeywordEnd(source, start, end, keyword)
        if (kwEnd == null || cursorOffset !in kwEnd..end) return null
        val typeScanner = scanner(kwEnd, end)
        var result: ResolvedTypeToken? = null
        for (index in types.indices) {
            result = typeScanner.scanType(types[index], depth = 0)
            if (result != null || (index < types.lastIndex && !typeScanner.consumeChar(','))) break
        }
        return result
    }

    fun scanTypeParameterList(typeParams: Array<GenericsType>, start: Int, end: Int): ResolvedTypeToken? {
        val openAngle = findCharOutsideCommentsAndStrings(source, start, end, '<') ?: return null
        if (cursorOffset !in openAngle..end) return null
        return scanner(openAngle, end).scanTypeParameterDeclarationList(typeParams.toList(), depth = 0)
    }

    fun scanClassHeader(cls: ClassNode): ResolvedTypeToken? {
        val rawStart = lines.startOffset(cls) ?: return null
        val headerStart = afterAnnotations(rawStart, cls.annotations)
        val rawEnd = lines.endOffset(cls) ?: source.length
        val headerEnd = findCharOutsideCommentsAndStrings(source, headerStart, rawEnd, '{') ?: rawEnd
        if (cursorOffset !in headerStart..headerEnd) return null
        return scanClassHeaderClauses(cls, headerStart, headerEnd)
    }

    private fun scanClassHeaderClauses(cls: ClassNode, headerStart: Int, headerEnd: Int): ResolvedTypeToken? {
        cls.genericsTypes?.takeIf { it.isNotEmpty() }
            ?.let { scanTypeParameterList(it, headerStart, headerEnd) }
            ?.let { return it }
        cls.getUnresolvedSuperClass(false)
            ?.takeIf { it.name != "java.lang.Object" }
            ?.let { scanTypeOrFallback(it, headerStart, headerEnd, keywordBefore = "extends") }
            ?.let { return it }
        val interfaces = cls.interfaces.orEmpty().toList()
        val ifaceHit = if (interfaces.isNotEmpty()) {
            scanTypeListAfterKeyword(interfaces, headerStart, headerEnd, "implements")
                ?: if (cls.isInterface) {
                    scanTypeListAfterKeyword(interfaces, headerStart, headerEnd, "extends")
                } else {
                    null
                }
        } else {
            null
        }
        val permitted = cls.permittedSubclasses.orEmpty().toList()
        return ifaceHit ?: if (permitted.isNotEmpty()) {
            scanTypeListAfterKeyword(permitted, headerStart, headerEnd, "permits")
        } else {
            null
        }
    }

    fun scanFieldType(field: FieldNode): ResolvedTypeToken? {
        if (field.isDynamicTyped) return null
        val origin = field.originType
        scanPositionedType(origin)?.let { return it }
        val start = lines.startOffset(field)?.let { afterAnnotations(it, field.annotations) }
        val end = field.initialExpression?.let(lines::startOffset) ?: lines.endOffset(field)
        val nameOffset = if (start != null && end != null && start < end) {
            findLastIdentifierOccurrence(source, start, end, field.name)
        } else {
            null
        }
        return if (start != null && nameOffset != null) scanTypeInRange(origin, start, nameOffset) else null
    }

    fun scanReturnType(method: MethodNode, methodStart: Int, headerEnd: Int): ResolvedTypeToken? {
        val returnType = method.returnType
        if (method.isDynamicReturnType || returnType == ClassHelper.VOID_TYPE) return null
        scanPositionedType(returnType)?.let { return it }
        val afterGenerics = method.genericsTypes?.takeIf { it.isNotEmpty() }?.let {
            skipLeadingTypeParamBlock(source, methodStart, headerEnd)
        } ?: methodStart
        val firstParen = findCharOutsideCommentsAndStrings(source, afterGenerics, headerEnd, '(') ?: headerEnd
        val nameOffset = findLastIdentifierOccurrence(source, afterGenerics, firstParen, method.name)
        return nameOffset?.let { scanTypeInRange(returnType, afterGenerics, it) }
    }

    fun scanParameterType(param: Parameter, allowUnionCatch: Boolean = false): ResolvedTypeToken? {
        if (param.isDynamicTyped) return null
        val origin = param.originType
        scanPositionedType(origin)?.let { return it }
        val start = lines.startOffset(param)?.let { afterAnnotations(it, param.annotations) }
        val end = param.initialExpression?.let(lines::startOffset) ?: lines.endOffset(param)
        val nameOffset = if (start != null && end != null && start < end) {
            findLastIdentifierOccurrence(source, start, end, param.name)
        } else {
            null
        }
        return when {
            start == null || nameOffset == null -> null
            allowUnionCatch -> scanCatchTypeAlternatives(origin, start, nameOffset)
            else -> scanTypeInRange(origin, start, nameOffset)
        }
    }

    private fun scanCatchTypeAlternatives(origin: ClassNode, start: Int, end: Int): ResolvedTypeToken? {
        if (start >= end || cursorOffset !in start..end) return null
        val effectiveStart = skipLeadingModifiers(source, start, end)
        val typeScanner = scanner(effectiveStart, end)
        var result: ResolvedTypeToken? = null
        var hasMore = true
        while (hasMore && result == null) {
            result = typeScanner.scanType(origin, depth = 0)
            hasMore = result == null && typeScanner.consumeChar('|')
        }
        return result
    }

    fun scanLocalVariableType(variable: VariableExpression): ResolvedTypeToken? {
        if (variable.isDynamicTyped) return null
        val origin = variable.originType
        scanPositionedType(origin)?.let { return it }
        val start = lines.startOffset(variable)
        val end = lines.endOffset(variable)
        val nameOffset = if (start != null && end != null && start < end) {
            findLastIdentifierOccurrence(source, start, end, variable.name)
        } else {
            null
        }
        return if (start != null && nameOffset != null) scanTypeInRange(origin, start, nameOffset) else null
    }

    fun scanCastType(expression: CastExpression): ResolvedTypeToken? {
        scanPositionedType(expression.type)?.let { return it }
        val castStart = lines.startOffset(expression)
        val castEnd = lines.endOffset(expression)
        val innerStart = lines.startOffset(expression.expression)
        val innerEnd = lines.endOffset(expression.expression)
        return when {
            castStart == null || castEnd == null -> null
            expression.isCoerce && innerEnd != null ->
                scanTypeOrFallback(expression.type, innerEnd, castEnd, keywordBefore = "as")
            !expression.isCoerce && innerStart != null && innerStart > castStart ->
                findInnermostCastOpenParen(source, castStart, innerStart)?.let { openParen ->
                    scanTypeInRange(expression.type, openParen + 1, innerStart)
                }
            else -> null
        }
    }

    fun scanConstructorTypeArgs(call: ConstructorCallExpression): ResolvedTypeToken? {
        if (call.isSpecialCall) return null
        val targetType = if (call.isUsingAnonymousInnerClass) {
            call.type.unresolvedSuperClass?.takeIf { it.name != "java.lang.Object" }
                ?: call.type.interfaces.firstOrNull()
        } else {
            call.type
        }
        val generics = targetType?.genericsTypes?.takeIf { it.isNotEmpty() } ?: return null
        val start = lines.startOffset(targetType) ?: lines.startOffset(call)
        val end = lines.endOffset(targetType) ?: lines.endOffset(call)
        val openAngle = if (start != null && end != null) {
            findCharOutsideCommentsAndStrings(source, start, end, '<')
        } else {
            null
        }
        return if (openAngle != null && end != null && cursorOffset > openAngle) {
            scanner(openAngle, end).scanGenericArgumentList(generics.toList(), depth = 0)
        } else {
            null
        }
    }

    fun afterAnnotations(start: Int, annotations: List<AnnotationNode>): Int {
        var result = start
        for (ann in annotations) {
            lines.endOffset(ann)?.let { annEnd -> if (annEnd > result) result = annEnd }
        }
        return result
    }

    private fun scanner(start: Int, end: Int): TypeTokenScanner =
        TypeTokenScanner(source, start, end, cursorOffset, importAliases)
}

private class TypePositionCollector(
    private val lines: SourceLineTable,
    private val helper: TypeSpanHelper,
    private val cursorLine1Based: Int,
) : CodeVisitorSupport() {
    private var found: ResolvedTypeToken? = null

    fun find(module: ModuleNode): ResolvedTypeToken? {
        val candidateClasses = module.classes.orEmpty().filter { cls ->
            cls.isScriptSafe() || lines.containsLine(cls, cursorLine1Based)
        }
        for (cls in candidateClasses) {
            visitClassDeclaration(cls)
            if (found != null) break
        }
        if (found == null) {
            module.statementBlock?.visit(this)
        }
        return found
    }

    private fun visitClassDeclaration(cls: ClassNode) {
        val anonymous = (cls as? InnerClassNode)?.isAnonymous == true
        if (!cls.isScriptSafe() && !anonymous) {
            found = helper.scanClassHeader(cls)
        }
        if (found == null) visitClassFields(cls)
        if (found == null) visitClassInitializers(cls)
        if (found == null) visitClassMethods(cls)
    }

    private fun visitClassInitializers(cls: ClassNode) {
        for (stmt in cls.objectInitializerStatements.orEmpty()) {
            if (lines.containsLine(stmt, cursorLine1Based)) {
                stmt.visit(this)
                if (found != null) break
            }
        }
    }

    private fun visitClassFields(cls: ClassNode) {
        val matchingFields = cls.fields.orEmpty().filter {
            it.lineNumber > 0 && lines.containsLine(it, cursorLine1Based)
        }
        for (field in matchingFields) {
            found = helper.scanFieldType(field)
            if (found == null) field.initialExpression?.visit(this)
            if (found != null) break
        }
    }

    private fun visitClassMethods(cls: ClassNode) {
        val allMethods = (cls.methods.orEmpty() + cls.declaredConstructors.orEmpty()).filter {
            (it.lineNumber > 0 && lines.containsLine(it, cursorLine1Based)) || it.name == "<clinit>"
        }
        for (method in allMethods) {
            visitSingleMethod(method, isConstructor = method.name == "<init>")
            if (found != null) break
        }
    }

    private fun visitSingleMethod(method: MethodNode, isConstructor: Boolean) {
        if (method.name != "<clinit>") {
            scanMethodHeader(method, isConstructor)
        }
        if (found != null) return
        for (param in method.parameters.orEmpty()) {
            param.initialExpression?.visit(this)
            if (found != null) return
        }
        method.code?.visit(this)
    }

    private fun scanMethodHeader(method: MethodNode, isConstructor: Boolean) {
        val methodStart = lines.startOffset(method)?.let { helper.afterAnnotations(it, method.annotations) } ?: return
        val headerEnd = method.code?.let(lines::startOffset) ?: lines.endOffset(method) ?: helper.source.length
        if (helper.cursorOffset !in methodStart..headerEnd) return

        val fromTypeParams = method.genericsTypes?.takeIf { it.isNotEmpty() }
            ?.let { helper.scanTypeParameterList(it, methodStart, headerEnd) }
        val fromReturn = if (fromTypeParams == null && !isConstructor) {
            helper.scanReturnType(method, methodStart, headerEnd)
        } else {
            null
        }
        found = fromTypeParams
            ?: fromReturn
            ?: method.parameters.orEmpty().firstNotNullOfOrNull { helper.scanParameterType(it) }
            ?: method.exceptions.orEmpty().takeIf { it.isNotEmpty() }?.let {
                helper.scanTypeListAfterKeyword(it.toList(), methodStart, headerEnd, "throws")
            }
    }

    override fun visitDeclarationExpression(expression: DeclarationExpression) {
        if (found != null || !lines.containsLine(expression, cursorLine1Based)) return
        val vars = if (expression.isMultipleAssignmentDeclaration) {
            (expression.leftExpression as? TupleExpression)
                ?.expressions
                .orEmpty()
                .filterIsInstance<VariableExpression>()
        } else {
            listOfNotNull(expression.leftExpression as? VariableExpression)
        }
        found = vars.firstNotNullOfOrNull(helper::scanLocalVariableType)
        if (found == null) super.visitDeclarationExpression(expression)
    }

    override fun visitCastExpression(expression: CastExpression) {
        if (found != null || !lines.containsLine(expression, cursorLine1Based)) return
        found = helper.scanCastType(expression)
        if (found == null) super.visitCastExpression(expression)
    }

    override fun visitBinaryExpression(expression: BinaryExpression) {
        if (found != null || !lines.containsLine(expression, cursorLine1Based)) return
        val op = expression.operation.type
        if (op == Types.KEYWORD_INSTANCEOF || op == Types.COMPARE_NOT_INSTANCEOF) {
            val classExpr = expression.rightExpression as? ClassExpression
            if (classExpr != null) {
                found = scanInstanceOfType(expression, classExpr)
            }
        }
        if (found == null) super.visitBinaryExpression(expression)
    }

    private fun scanInstanceOfType(expression: BinaryExpression, classExpr: ClassExpression): ResolvedTypeToken? {
        val direct = if (classExpr.lineNumber > 0) {
            val start = lines.startOffset(classExpr)
            val end = lines.endOffset(classExpr)
            if (start != null && end != null) helper.scanTypeInRange(classExpr.type, start, end) else null
        } else {
            null
        }
        if (direct != null) return direct
        val start = lines.endOffset(expression.leftExpression)
        val end = lines.endOffset(expression)
        return if (start != null && end != null) {
            helper.scanTypeOrFallback(classExpr.type, start, end, keywordBefore = "instanceof")
        } else {
            null
        }
    }

    override fun visitArrayExpression(expression: ArrayExpression) {
        if (found != null || !lines.containsLine(expression, cursorLine1Based)) return
        found = helper.scanPositionedType(expression.elementType) ?: run {
            val start = lines.startOffset(expression)
            val end = lines.endOffset(expression)
            if (start != null && end != null) {
                val bracket = findCharOutsideCommentsAndStrings(helper.source, start, end, '[') ?: end
                helper.scanTypeOrFallback(expression.elementType, start, bracket, keywordBefore = "new")
            } else {
                null
            }
        }
        if (found == null) super.visitArrayExpression(expression)
    }

    override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
        if (found != null || !lines.containsLine(call, cursorLine1Based)) return
        found = helper.scanConstructorTypeArgs(call)
        if (found == null) super.visitConstructorCallExpression(call)
    }

    override fun visitClosureExpression(expression: ClosureExpression) {
        if (found != null || !lines.containsLine(expression, cursorLine1Based)) return
        found = expression.parameters.orEmpty().firstNotNullOfOrNull { helper.scanParameterType(it) }
        if (found == null) super.visitClosureExpression(expression)
    }

    override fun visitCatchStatement(statement: CatchStatement) {
        if (found != null || !lines.containsLine(statement, cursorLine1Based)) return
        found = statement.variable?.let { helper.scanParameterType(it, allowUnionCatch = true) }
        if (found == null) super.visitCatchStatement(statement)
    }

    override fun visitForLoop(loop: ForStatement) {
        if (found != null || !lines.containsLine(loop, cursorLine1Based)) return
        found = loop.variable
            ?.takeUnless { it === ForStatement.FOR_LOOP_DUMMY }
            ?.let { helper.scanParameterType(it) }
        if (found == null) super.visitForLoop(loop)
    }
}

private class TypeTokenScanner(
    private val text: String,
    start: Int,
    private val end: Int,
    private val cursorOffset: Int,
    private val importAliases: Map<String, Set<String>>,
) {
    private var at: Int = start

    fun scanType(type: ClassNode, depth: Int): ResolvedTypeToken? {
        if (depth >= MAX_SCAN_DEPTH) return null
        var base = type
        while (base.isArray) base = base.componentType
        skipTypeAnnotations()
        val segments = readQualifiedIdentifierSegments() ?: return null
        val directHit = matchIdentifierSegments(base, segments)
        if (directHit != null) return directHit

        val generics = base.genericsTypes.orEmpty()
        val nestedHit = if (peekChar() == '<') scanGenericArgumentList(generics.toList(), depth + 1) else null
        if (nestedHit == null) skipArrayOrVarargsSuffix()
        return nestedHit
    }

    private fun matchIdentifierSegments(base: ClassNode, segments: List<Pair<Int, Int>>): ResolvedTypeToken? {
        if (base.isGenericsPlaceHolder) return null
        val last = segments.last()
        val lastSpelling = text.substring(last.first, last.second)
        if (!matchesExpectedTypeName(base, lastSpelling, importAliases)) return null
        if (isCursorInSpan(last.first, last.second)) {
            return ResolvedTypeToken(base, last.first, last.second)
        }
        var outer = base.redirect().outerClass
        var segIdx = segments.lastIndex - 1
        var matched: ResolvedTypeToken? = null
        while (outer != null && segIdx >= 0 && matched == null) {
            val (segStart, segEnd) = segments[segIdx]
            val segText = text.substring(segStart, segEnd)
            if (isCursorInSpan(segStart, segEnd) && matchesExpectedTypeName(outer, segText, importAliases)) {
                matched = ResolvedTypeToken(outer, segStart, segEnd)
            }
            outer = outer.redirect().outerClass
            segIdx--
        }
        return matched
    }

    fun scanGenericArgumentList(args: List<GenericsType>, depth: Int): ResolvedTypeToken? {
        if (depth >= MAX_SCAN_DEPTH || !consumeChar('<')) return null
        var hit: ResolvedTypeToken? = null
        for (arg in args) {
            hit = scanGenericArgument(arg, depth + 1)
            if (hit != null || !consumeChar(',')) break
        }
        if (hit == null) consumeChar('>')
        return hit
    }

    fun scanTypeParameterDeclarationList(params: List<GenericsType>, depth: Int): ResolvedTypeToken? {
        if (depth >= MAX_SCAN_DEPTH || !consumeChar('<')) return null
        var hit: ResolvedTypeToken? = null
        var keepGoing = true
        for (param in params) {
            if (!keepGoing) break
            skipTypeAnnotations()
            if (readIdentifierSpan() == null) {
                keepGoing = false
            } else {
                hit = scanExtendsBounds(param, depth + 1)
                if (hit != null || !consumeChar(',')) keepGoing = false
            }
        }
        if (hit == null) consumeChar('>')
        return hit
    }

    private fun scanExtendsBounds(param: GenericsType, depth: Int): ResolvedTypeToken? {
        if (!consumeKeyword("extends")) return null
        val bounds = param.upperBounds?.takeIf { it.isNotEmpty() }?.toList() ?: listOf(ClassHelper.OBJECT_TYPE)
        var hit: ResolvedTypeToken? = null
        for (bound in bounds) {
            hit = scanType(bound, depth)
            if (hit != null || !consumeChar('&')) break
        }
        return hit
    }

    private fun scanGenericArgument(arg: GenericsType, depth: Int): ResolvedTypeToken? {
        skipTypeAnnotations()
        return when {
            consumeChar('?') -> when {
                consumeKeyword("extends") -> scanWildcardUpperBounds(arg, depth + 1)
                consumeKeyword("super") -> arg.lowerBound?.let { scanType(it, depth + 1) }
                else -> null
            }
            else -> arg.type?.let { scanType(it, depth + 1) }
        }
    }

    private fun scanWildcardUpperBounds(arg: GenericsType, depth: Int): ResolvedTypeToken? {
        val bounds = arg.upperBounds?.takeIf { it.isNotEmpty() }?.toList() ?: listOf(ClassHelper.OBJECT_TYPE)
        var hit: ResolvedTypeToken? = null
        for (bound in bounds) {
            hit = scanType(bound, depth)
            if (hit != null || !consumeChar('&')) break
        }
        return hit
    }

    private fun skipTypeAnnotations() {
        while (consumeChar('@')) {
            readQualifiedIdentifierSegments() ?: break
            if (peekChar() == '(') {
                at = skipBalancedParens(text, at, end)
            }
        }
    }

    private fun readQualifiedIdentifierSegments(): List<Pair<Int, Int>>? {
        val first = readIdentifierSpan() ?: return null
        val segments = mutableListOf(first)
        while (consumeChar('.')) {
            val next = readIdentifierSpan() ?: break
            segments += next
        }
        return segments
    }

    private fun readIdentifierSpan(): Pair<Int, Int>? {
        skipTrivia()
        if (at >= end || !Character.isJavaIdentifierStart(text.codePointAt(at))) return null
        val start = at
        at += Character.charCount(text.codePointAt(at))
        while (at < end && Character.isJavaIdentifierPart(text.codePointAt(at))) {
            at += Character.charCount(text.codePointAt(at))
        }
        return start to at
    }

    private fun skipArrayOrVarargsSuffix() {
        var scanning = true
        while (scanning) {
            skipTrivia()
            val isArrayBrackets = at + 1 < end && text[at] == '[' && text[at + 1] == ']'
            val isVarargs = at + VARARGS_DOT_COUNT <= end && text.regionMatches(at, "...", 0, VARARGS_DOT_COUNT)
            when {
                isArrayBrackets -> at += 2
                isVarargs -> {
                    at += VARARGS_DOT_COUNT
                    scanning = false
                }
                else -> scanning = false
            }
        }
    }

    private fun peekChar(): Char? {
        skipTrivia()
        return if (at < end) text[at] else null
    }

    fun consumeChar(ch: Char): Boolean {
        skipTrivia()
        if (at >= end || text[at] != ch) return false
        at++
        return true
    }

    private fun consumeKeyword(keyword: String): Boolean {
        skipTrivia()
        val after = at + keyword.length
        val matches = after <= end &&
            text.regionMatches(at, keyword, 0, keyword.length) &&
            (after == end || !Character.isJavaIdentifierPart(text.codePointAt(after)))
        if (matches) at = after
        return matches
    }

    private fun skipTrivia() {
        while (at < end) {
            val next = skipTriviaStep(text, at, end)
            if (next == at) break
            at = next
        }
    }

    private fun isCursorInSpan(spanStart: Int, spanEnd: Int): Boolean {
        val afterIsNotPart = spanEnd == text.length || !Character.isJavaIdentifierPart(text.codePointAt(spanEnd))
        return cursorOffset in spanStart until spanEnd || (cursorOffset == spanEnd && afterIsNotPart)
    }
}

private val MODIFIER_KEYWORDS = setOf(
    "public",
    "private",
    "protected",
    "static",
    "final",
    "abstract",
    "synchronized",
    "volatile",
    "transient",
    "native",
    "strictfp",
    "default",
    "def",
    "var",
    "sealed",
)

private fun skipLeadingModifiers(text: String, start: Int, end: Int): Int {
    var pos = start
    while (pos < end) {
        pos = skipAllTrivia(text, pos, end)
        if (pos >= end || !Character.isJavaIdentifierStart(text.codePointAt(pos))) break
        val wordStart = pos
        while (pos < end && Character.isJavaIdentifierPart(text.codePointAt(pos))) {
            pos += Character.charCount(text.codePointAt(pos))
        }
        val word = text.substring(wordStart, pos)
        val nonSealedEnd = if (word == "non") matchNonSealedSuffix(text, pos, end) else null
        when {
            nonSealedEnd != null -> pos = nonSealedEnd
            word !in MODIFIER_KEYWORDS -> return wordStart
        }
    }
    return pos
}

private fun matchNonSealedSuffix(text: String, afterNon: Int, end: Int): Int? {
    val dash = skipAllTrivia(text, afterNon, end)
    if (dash >= end || text[dash] != '-') return null
    val sealedStart = skipAllTrivia(text, dash + 1, end)
    val sealedEnd = sealedStart + "sealed".length
    val isSealed = sealedEnd <= end &&
        text.regionMatches(sealedStart, "sealed", 0, "sealed".length) &&
        (sealedEnd == end || !Character.isJavaIdentifierPart(text.codePointAt(sealedEnd)))
    return if (isSealed) sealedEnd else null
}

private fun matchesExpectedTypeName(
    type: ClassNode,
    spelling: String,
    importAliases: Map<String, Set<String>>,
): Boolean {
    val redirected = type.redirect()
    val simpleFromDisplay = type.displayName().substringAfterLast('.')
    val simpleFromBinary = redirected.nameWithoutPackage.substringAfterLast('$')
    val simpleFromUnresolved = type.unresolvedName.substringAfterLast('.').substringAfterLast('$')
    val aliases = importAliases[redirected.name].orEmpty()
    return spelling == simpleFromDisplay ||
        spelling == simpleFromBinary ||
        spelling == simpleFromUnresolved ||
        spelling in aliases
}

private fun skipLeadingTypeParamBlock(text: String, start: Int, end: Int): Int {
    val pos = skipLeadingModifiers(text, start, end)
    if (pos >= end || text[pos] != '<') return start
    return skipBalancedDelimiter(text, pos, end, '<', '>') ?: start
}

private fun findInnermostCastOpenParen(text: String, start: Int, end: Int): Int? {
    val firstParen = findCharOutsideCommentsAndStrings(text, start, end, '(') ?: return null
    var pos = firstParen
    var lastOpen = firstParen
    while (pos < end) {
        val next = skipAllTrivia(text, pos + 1, end)
        if (next < end && text[next] == '(') {
            lastOpen = next
            pos = next
        } else {
            break
        }
    }
    return lastOpen
}

private fun skipBalancedParens(text: String, start: Int, end: Int): Int {
    val open = skipAllTrivia(text, start, end)
    if (open >= end || text[open] != '(') return start
    return skipBalancedDelimiter(text, open, end, '(', ')') ?: end
}

private fun skipBalancedDelimiter(text: String, openPos: Int, end: Int, openChar: Char, closeChar: Char): Int? {
    var depth = 0
    var pos = openPos
    while (pos < end) {
        val skipped = skipTriviaOrStringStep(text, pos, end)
        if (skipped > pos) {
            pos = skipped
        } else {
            depth += delimiterDelta(text[pos], openChar, closeChar)
            pos++
            if (depth == 0) return pos
        }
    }
    return null
}

private fun delimiterDelta(ch: Char, openChar: Char, closeChar: Char): Int = when (ch) {
    openChar -> 1
    closeChar -> -1
    else -> 0
}

private fun skipAllTrivia(text: String, start: Int, end: Int): Int {
    var pos = start
    while (pos < end) {
        val next = skipTriviaStep(text, pos, end)
        if (next == pos) break
        pos = next
    }
    return pos
}

private fun skipTriviaStep(text: String, at: Int, end: Int): Int = when {
    text[at].isWhitespace() -> at + 1
    text.startsWith("/*", at) -> text.indexOf("*/", at + 2).let { if (it < 0) end else minOf(it + 2, end) }
    text.startsWith("//", at) -> {
        var pos = at + 2
        while (pos < end && text[pos] != '\n' && text[pos] != '\r') pos++
        minOf(pos + 1, end)
    }
    else -> at
}

private fun skipTriviaOrStringStep(text: String, at: Int, end: Int): Int {
    val trivia = skipTriviaStep(text, at, end)
    return if (trivia > at) trivia else GroovyStringSkipper.skip(text, at, end)
}

private object GroovyStringSkipper {
    fun skip(text: String, at: Int, end: Int): Int = when (val ch = text[at]) {
        '\'', '"' -> skipQuoteLiteral(text, at, end, ch)
        '$' -> if (at + 1 < end && text[at + 1] == '/') skipDollarSlashy(text, at + 2, end) else at
        '/' -> if (canStartSlashy(text, at)) skipSlashy(text, at + 1, end) ?: at else at
        else -> at
    }

    private fun skipQuoteLiteral(text: String, at: Int, end: Int, quote: Char): Int {
        val triple = at + TRIPLE_QUOTE_LEN <= end && text[at + 1] == quote && text[at + 2] == quote
        return if (triple) {
            skipTripleQuoted(text, at + TRIPLE_QUOTE_LEN, end, quote)
        } else {
            skipQuoted(text, at + 1, end, quote)
        }
    }

    private fun skipTripleQuoted(text: String, start: Int, end: Int, quote: Char): Int {
        var pos = start
        while (pos + TRIPLE_QUOTE_LEN <= end) {
            if (text[pos] == '\\') {
                pos += 2
            } else if (text[pos] == quote && text[pos + 1] == quote && text[pos + 2] == quote) {
                return pos + TRIPLE_QUOTE_LEN
            } else {
                pos++
            }
        }
        return end
    }

    private fun skipQuoted(text: String, start: Int, end: Int, quote: Char): Int {
        var pos = start
        while (pos < end) {
            when (text[pos]) {
                '\\' -> pos += 2
                quote, '\n', '\r' -> return pos + 1
                else -> pos++
            }
        }
        return end
    }

    private fun canStartSlashy(text: String, at: Int): Boolean {
        var prev = at - 1
        while (prev >= 0 && (text[prev] == ' ' || text[prev] == '\t')) prev--
        return prev < 0 || text[prev] in "(,=[{:?"
    }

    private fun skipSlashy(text: String, start: Int, end: Int): Int? {
        var pos = start
        while (pos < end) {
            when (text[pos]) {
                '\\' -> pos += 2
                '/' -> return pos + 1
                else -> pos++
            }
        }
        return null
    }

    private fun skipDollarSlashy(text: String, start: Int, end: Int): Int {
        var pos = start
        while (pos < end) {
            val isEscape = text[pos] == '$' && pos + 1 < end && (text[pos + 1] == '$' || text[pos + 1] == '/')
            val isClose = text[pos] == '/' && pos + 1 < end && text[pos + 1] == '$'
            when {
                isEscape -> pos += 2
                isClose -> return pos + 2
                else -> pos++
            }
        }
        return end
    }
}

private fun findCharOutsideCommentsAndStrings(text: String, start: Int, end: Int, target: Char): Int? {
    var pos = start
    while (pos < end) {
        val next = skipTriviaOrStringStep(text, pos, end)
        if (next > pos) {
            pos = next
        } else if (text[pos] == target) {
            return pos
        } else {
            pos++
        }
    }
    return null
}

private fun findKeywordEnd(text: String, start: Int, end: Int, keyword: String): Int? {
    var pos = start
    while (pos < end) {
        val next = skipTriviaOrStringStep(text, pos, end)
        if (next > pos) {
            pos = next
        } else if (Character.isJavaIdentifierStart(text.codePointAt(pos))) {
            val wordStart = pos
            while (pos < end && Character.isJavaIdentifierPart(text.codePointAt(pos))) {
                pos += Character.charCount(text.codePointAt(pos))
            }
            if (text.substring(wordStart, pos) == keyword) return pos
        } else {
            pos++
        }
    }
    return null
}

private fun findLastIdentifierOccurrence(text: String, start: Int, end: Int, identifier: String): Int? {
    var pos = start
    var lastFound: Int? = null
    while (pos < end) {
        val next = skipTriviaOrStringStep(text, pos, end)
        if (next > pos) {
            pos = next
        } else if (Character.isJavaIdentifierStart(text.codePointAt(pos))) {
            val wordStart = pos
            while (pos < end && Character.isJavaIdentifierPart(text.codePointAt(pos))) {
                pos += Character.charCount(text.codePointAt(pos))
            }
            if (text.substring(wordStart, pos) == identifier) lastFound = wordStart
        } else {
            pos++
        }
    }
    return lastFound
}
