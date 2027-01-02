// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.api.internal.ast.implementsInterfaceSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.isDerivedFromSafe
import com.github.albertocavalcante.groovyparser.api.internal.ast.methodsSafe
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.SemanticTypeFormatter
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CodeVisitorSupport
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ElvisOperatorExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.RangeExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.syntax.Types

/** Resolved operator hover card with tight UTF-16 source offsets covering ONLY the operator token. */
data class OperatorHoverHit(
    val operatorText: String,
    val tagLabel: String,
    val isStructural: Boolean,
    val container: String?,
    val signature: String,
    val dispatchNote: String? = null,
    val description: String? = null,
    val startOffset: Int = -1,
    val endOffset: Int = -1,
)

/** Context for resolving operator dispatch hover cards. */
data class OperatorHoverContext(
    val moduleNode: ModuleNode,
    val semantics: GroovySemantics,
    val loadClassFileNode: ((String) -> ClassNode?)? = null,
)

private data class OverloadableOperatorSpec(
    val dispatchMethod: String,
    val description: String,
    val reversedOperands: Boolean = false,
)

private val OVERLOADABLE_BINARY_OPERATORS: Map<String, OverloadableOperatorSpec> = mapOf(
    "+" to OverloadableOperatorSpec("plus", "Dispatches `left.plus(right)`."),
    "+=" to OverloadableOperatorSpec("plus", "Compound assignment; dispatches `left.plus(right)`."),
    "-" to OverloadableOperatorSpec("minus", "Dispatches `left.minus(right)`."),
    "-=" to OverloadableOperatorSpec("minus", "Compound assignment; dispatches `left.minus(right)`."),
    "*" to OverloadableOperatorSpec("multiply", "Dispatches `left.multiply(right)`."),
    "*=" to OverloadableOperatorSpec("multiply", "Compound assignment; dispatches `left.multiply(right)`."),
    "/" to OverloadableOperatorSpec("div", "Dispatches `left.div(right)`."),
    "/=" to OverloadableOperatorSpec("div", "Compound assignment; dispatches `left.div(right)`."),
    "%" to OverloadableOperatorSpec("mod", "Dispatches `left.mod(right)`."),
    "%=" to OverloadableOperatorSpec("mod", "Compound assignment; dispatches `left.mod(right)`."),
    "**" to OverloadableOperatorSpec("power", "Dispatches `left.power(right)`."),
    "**=" to OverloadableOperatorSpec("power", "Compound assignment; dispatches `left.power(right)`."),
    "<<" to OverloadableOperatorSpec("leftShift", "Dispatches `left.leftShift(right)`."),
    "<<=" to OverloadableOperatorSpec("leftShift", "Compound assignment; dispatches `left.leftShift(right)`."),
    ">>" to OverloadableOperatorSpec("rightShift", "Dispatches `left.rightShift(right)`."),
    ">>=" to OverloadableOperatorSpec("rightShift", "Compound assignment; dispatches `left.rightShift(right)`."),
    ">>>" to OverloadableOperatorSpec("rightShiftUnsigned", "Dispatches `left.rightShiftUnsigned(right)`."),
    ">>>=" to OverloadableOperatorSpec(
        "rightShiftUnsigned",
        "Compound assignment; dispatches `left.rightShiftUnsigned(right)`.",
    ),
    "&" to OverloadableOperatorSpec("and", "Dispatches `left.and(right)`."),
    "&=" to OverloadableOperatorSpec("and", "Compound assignment; dispatches `left.and(right)`."),
    "|" to OverloadableOperatorSpec("or", "Dispatches `left.or(right)`."),
    "|=" to OverloadableOperatorSpec("or", "Compound assignment; dispatches `left.or(right)`."),
    "^" to OverloadableOperatorSpec("xor", "Dispatches `left.xor(right)`."),
    "^=" to OverloadableOperatorSpec("xor", "Compound assignment; dispatches `left.xor(right)`."),
    "==" to OverloadableOperatorSpec(
        "equals",
        "Null-safe Groovy equality; dispatches `equals(Object)` (or `compareTo(T) == 0` for `Comparable`).",
    ),
    "!=" to OverloadableOperatorSpec(
        "equals",
        "Null-safe Groovy inequality; negates `equals(Object)` (or `compareTo(T) == 0` for `Comparable`).",
    ),
    "<=>" to OverloadableOperatorSpec(
        "compareTo",
        "Spaceship three-way comparison operator; dispatches `left.compareTo(right)` and returns `int`.",
    ),
    "<" to OverloadableOperatorSpec("compareTo", "Dispatches `left.compareTo(right) < 0`."),
    "<=" to OverloadableOperatorSpec("compareTo", "Dispatches `left.compareTo(right) <= 0`."),
    ">" to OverloadableOperatorSpec("compareTo", "Dispatches `left.compareTo(right) > 0`."),
    ">=" to OverloadableOperatorSpec("compareTo", "Dispatches `left.compareTo(right) >= 0`."),
    "in" to OverloadableOperatorSpec(
        "isCase",
        "Membership operator; dispatches `right.isCase(left)`.",
        reversedOperands = true,
    ),
    "!in" to OverloadableOperatorSpec(
        "isCase",
        "Negated membership operator; dispatches `!right.isCase(left)`.",
        reversedOperands = true,
    ),
)

/**
 * Resolves a Groovy operator hover card when [cursorOffset] falls strictly within an operator token
 * (`[startOffset, endOffset)`), leaving adjacent member/variable identifiers untouched.
 */
fun findOperatorHoverAt(
    context: OperatorHoverContext,
    sourceText: String,
    cursorOffset: Int,
    cursorLine1Based: Int,
): OperatorHoverHit? {
    val lines = OperatorLineTable(sourceText)
    val builder = OperatorCardBuilder(context)
    val scanner = OperatorSiteScanner(sourceText, lines, cursorOffset, cursorLine1Based, builder)
    return scanner.find(context.moduleNode)
}

/**
 * Analyzes a [BinaryExpression] for fallback rendering when hovered directly without a cursor token scan.
 */
fun analyzeBinaryOperator(binary: BinaryExpression, context: OperatorHoverContext): OperatorHoverHit? =
    OperatorCardBuilder(context).buildForBinary(binary, assignValue = null, span = null)

private data class TokenSpan(val start: Int, val end: Int)

private class OperatorLineTable(private val text: String) {
    private val lineStarts: IntArray = buildLineStarts(text)

    fun startOffset(node: ASTNode): Int? = toOffset(node.lineNumber, node.columnNumber)

    fun endOffset(node: ASTNode): Int? = toOffset(node.lastLineNumber, node.lastColumnNumber)

    fun toOffset(line1Based: Int, col1Based: Int): Int? {
        val lineIdx = line1Based - 1
        if (line1Based <= 0 || col1Based <= 0 || lineIdx !in lineStarts.indices) return null
        val lineStart = lineStarts[lineIdx]
        val lineEnd = if (lineIdx + 1 < lineStarts.size) lineStarts[lineIdx + 1] - 1 else text.length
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

private class OperatorSiteScanner(
    private val source: String,
    private val lines: OperatorLineTable,
    private val cursorOffset: Int,
    private val cursorLine: Int,
    private val builder: OperatorCardBuilder,
) : CodeVisitorSupport() {
    private var found: OperatorHoverHit? = null

    fun find(module: ModuleNode): OperatorHoverHit? {
        module.statementBlock?.visit(this)
        if (found != null) return found
        module.methods.orEmpty().forEach { method ->
            if (found == null && lines.containsLine(method, cursorLine)) {
                method.parameters?.forEach { it.initialExpression?.visit(this) }
                method.code?.visit(this)
            }
        }
        module.classes.orEmpty().forEach { cls ->
            if (found == null && lines.containsLine(cls, cursorLine)) visitClass(cls)
        }
        return found
    }

    private fun visitClass(cls: ClassNode) {
        cls.fields.orEmpty().forEach { field ->
            if (found == null && lines.containsLine(field, cursorLine)) field.initialExpression?.visit(this)
        }
        cls.objectInitializerStatements.orEmpty().forEach { stmt ->
            if (found == null && lines.containsLine(stmt, cursorLine)) stmt.visit(this)
        }
        cls.declaredConstructors.orEmpty().forEach(::visitExecutable)
        cls.methods.orEmpty().forEach(::visitExecutable)
    }

    private fun visitExecutable(method: MethodNode) {
        if (found != null || !lines.containsLine(method, cursorLine)) return
        method.parameters?.forEach { it.initialExpression?.visit(this) }
        method.code?.visit(this)
    }

    override fun visitBinaryExpression(expression: BinaryExpression) {
        if (found != null || !lines.containsLine(expression, cursorLine)) return
        // Handle `a[i] = v` (`putAt`) before descending into children so `[` / `]` gets the write dispatch.
        if (expression.operation.type == Types.ASSIGN) {
            val lhs = expression.leftExpression as? BinaryExpression
            if (lhs != null && lhs.operation.type == Types.LEFT_SQUARE_BRACKET) {
                checkSubscriptHit(lhs, assignValue = expression.rightExpression)
                if (found != null) return
                lhs.leftExpression.visit(this)
                lhs.rightExpression.visit(this)
                expression.rightExpression.visit(this)
                return
            }
        }
        if (expression.operation.type == Types.LEFT_SQUARE_BRACKET) {
            checkSubscriptHit(expression, assignValue = null)
        } else {
            checkBinaryHit(expression)
        }
        if (found == null) super.visitBinaryExpression(expression)
    }

    override fun visitPropertyExpression(expression: PropertyExpression) {
        if (found != null || !lines.containsLine(expression, cursorLine)) return
        if (expression.isSafe || expression.isSpreadSafe) {
            val token = if (expression.isSpreadSafe) "*." else "?."
            val span = locateBetween(expression.objectExpression, expression.property, token, keyword = false)
            if (span != null && cursorOffset in span.start until span.end) {
                found = builder.buildForNavigation(expression.objectExpression, expression, token, span)
                return
            }
        }
        super.visitPropertyExpression(expression)
    }

    override fun visitMethodCallExpression(call: MethodCallExpression) {
        if (found != null || !lines.containsLine(call, cursorLine)) return
        if (call.isSafe || call.isSpreadSafe) {
            val token = if (call.isSpreadSafe) "*." else "?."
            val span = locateBetween(call.objectExpression, call.method, token, keyword = false)
            if (span != null && cursorOffset in span.start until span.end) {
                found = builder.buildForNavigation(call.objectExpression, call, token, span)
                return
            }
        }
        super.visitMethodCallExpression(call)
    }

    override fun visitShortTernaryExpression(expression: ElvisOperatorExpression) {
        if (found != null || !lines.containsLine(expression, cursorLine)) return
        val span = locateBetween(expression.trueExpression, expression.falseExpression, "?:", keyword = false)
        if (span != null && cursorOffset in span.start until span.end) {
            found = builder.buildForElvis(expression, span)
            return
        }
        super.visitShortTernaryExpression(expression)
    }

    override fun visitCastExpression(expression: CastExpression) {
        if (found != null || !lines.containsLine(expression, cursorLine)) return
        if (expression.isCoerce) {
            val start = lines.endOffset(expression.expression)
            val end = lines.startOffset(expression.type) ?: lines.endOffset(expression)
            val span = if (start != null && end != null) findToken(source, start, end, "as", keyword = true) else null
            if (span != null && cursorOffset in span.start until span.end) {
                found = builder.buildForCast(expression, span)
                return
            }
        }
        super.visitCastExpression(expression)
    }

    override fun visitRangeExpression(expression: RangeExpression) {
        if (found != null || !lines.containsLine(expression, cursorLine)) return
        val token = rangeOperatorToken(expression)
        val span = locateBetween(expression.from, expression.to, token, keyword = false)
        if (span != null && cursorOffset in span.start until span.end) {
            found = builder.buildForRange(expression, token, span)
            return
        }
        super.visitRangeExpression(expression)
    }

    private fun checkSubscriptHit(subscript: BinaryExpression, assignValue: Expression?) {
        val openSpan = locateBetween(subscript.leftExpression, subscript.rightExpression, "[", keyword = false)
        val closeStart = lines.endOffset(subscript.rightExpression)
        val closeLimit = lines.endOffset(subscript)
        val closeSpan = if (closeStart != null && closeLimit != null) {
            findToken(source, closeStart, closeLimit, "]", keyword = false)
        } else {
            null
        }
        val activeSpan = when {
            openSpan != null && cursorOffset in openSpan.start until openSpan.end -> openSpan
            closeSpan != null && cursorOffset in closeSpan.start until closeSpan.end -> closeSpan
            else -> null
        } ?: return
        found = builder.buildForBinary(subscript, assignValue = assignValue, span = activeSpan)
    }

    private fun checkBinaryHit(expression: BinaryExpression) {
        val opText = expression.operation.text ?: return
        val isSupported = opText in OVERLOADABLE_BINARY_OPERATORS || opText == "=~" || opText == "==~"
        if (!isSupported) return
        val keyword = opText == "in" || opText == "!in"
        val directSpan = locateDirectToken(expression.operation.startLine, expression.operation.startColumn, opText)
        val span = directSpan ?: locateBetween(expression.leftExpression, expression.rightExpression, opText, keyword)
            ?: return
        if (cursorOffset in span.start until span.end) {
            found = builder.buildForBinary(expression, assignValue = null, span = span)
        }
    }

    private fun locateDirectToken(line1Based: Int, col1Based: Int, token: String): TokenSpan? {
        val start = lines.toOffset(line1Based, col1Based) ?: return null
        val end = start + token.length
        return if (end <= source.length && source.startsWith(token, start)) TokenSpan(start, end) else null
    }

    private fun locateBetween(left: ASTNode, right: ASTNode, token: String, keyword: Boolean): TokenSpan? {
        val start = lines.endOffset(left) ?: return null
        val end = lines.startOffset(right) ?: return null
        return findToken(source, start, end, token, keyword)
    }
}

private class OperatorCardBuilder(private val context: OperatorHoverContext) {

    fun buildForBinary(binary: BinaryExpression, assignValue: Expression?, span: TokenSpan?): OperatorHoverHit? {
        val opText = binary.operation.text ?: return null
        return when {
            binary.operation.type == Types.LEFT_SQUARE_BRACKET -> buildSubscriptCard(binary, assignValue, span)
            opText == "=~" -> buildRegexCard(binary, isFullMatch = false, span = span)
            opText == "==~" -> buildRegexCard(binary, isFullMatch = true, span = span)
            opText in OVERLOADABLE_BINARY_OPERATORS -> buildOverloadableCard(binary, opText, span)
            else -> null
        }
    }

    fun buildForNavigation(
        receiver: Expression,
        fullExpr: Expression,
        token: String,
        span: TokenSpan,
    ): OperatorHoverHit {
        val isSpread = token == "*."
        val receiverType = formatExprType(receiver)
        val resultType = formatExprType(fullExpr)
        val memberLabel = when (fullExpr) {
            is PropertyExpression -> fullExpr.propertyAsString ?: fullExpr.property.text
            is MethodCallExpression -> "${fullExpr.methodAsString ?: fullExpr.method.text}(...)"
            else -> "member"
        }
        val signature = if (isSpread) {
            val renderedResult = if (resultType == "def") "List" else resultType
            "$renderedResult ($receiverType*.$memberLabel)"
        } else {
            "$resultType ($receiverType?.$memberLabel)"
        }
        val description = if (isSpread) {
            "Spread-dot operator. Invokes `$memberLabel` on each element of the receiver " +
                "and collects results into a `List`."
        } else {
            "Safe navigation operator. Evaluates to `null` instead of throwing `NullPointerException` " +
                "when the receiver is `null`."
        }
        return OperatorHoverHit(
            operatorText = token,
            tagLabel = if (isSpread) "spread-dot" else "safe navigation",
            isStructural = true,
            container = receiverType.takeUnless { it == "def" },
            signature = signature,
            description = description,
            startOffset = span.start,
            endOffset = span.end,
        )
    }

    fun buildForElvis(elvis: ElvisOperatorExpression, span: TokenSpan): OperatorHoverHit {
        val leftType = formatExprType(elvis.trueExpression)
        val rightType = formatExprType(elvis.falseExpression)
        val resultType = formatExprType(elvis)
        return OperatorHoverHit(
            operatorText = "?:",
            tagLabel = "Elvis operator",
            isStructural = true,
            container = null,
            signature = "$resultType ($leftType ?: $rightType)",
            description = "Elvis operator. Returns the left operand if it is Groovy-truthy; " +
                "otherwise evaluates and returns the right operand.",
            startOffset = span.start,
            endOffset = span.end,
        )
    }

    fun buildForCast(cast: CastExpression, span: TokenSpan): OperatorHoverHit {
        val receiverType = formatExprType(cast.expression)
        val targetType = cast.type.displayNameWithArguments()
        val declared = resolveOperatorMethod(cast.expression, "asType", listOf(ClassExpression(cast.type)))
        val signature = declared?.let { method ->
            formatDeclaredOperator(method, cast.expression, listOf(ClassExpression(cast.type)))
        } ?: "$targetType asType(Class<$targetType>)"
        return OperatorHoverHit(
            operatorText = "as",
            tagLabel = "operator",
            isStructural = false,
            container = receiverType.takeUnless { it == "def" },
            signature = signature,
            dispatchNote = "`as` → `asType`",
            description = "Type coercion operator; dispatches `receiver.asType($targetType.class)`.",
            startOffset = span.start,
            endOffset = span.end,
        )
    }

    fun buildForRange(range: RangeExpression, token: String, span: TokenSpan): OperatorHoverHit {
        val fromType = formatExprType(range.from)
        val toType = formatExprType(range.to)
        val rangeType = if (fromType in INT_TYPES && toType in INT_TYPES) {
            "IntRange"
        } else {
            val elem = if (fromType == toType && fromType != "def") fromType else "Object"
            "Range<$elem>"
        }
        val description = when (token) {
            ".." -> "Inclusive range operator. Creates a `Range` containing both start and end bounds."
            "..<" -> "Half-exclusive range operator. Creates a `Range` excluding the upper bound."
            "<.." -> "Left-exclusive range operator. Creates a `Range` excluding the lower bound."
            else -> "Exclusive range operator. Creates a `Range` excluding both start and end bounds."
        }
        return OperatorHoverHit(
            operatorText = token,
            tagLabel = "range operator",
            isStructural = true,
            container = null,
            signature = "$rangeType ($fromType $token $toType)",
            description = description,
            startOffset = span.start,
            endOffset = span.end,
        )
    }

    private fun buildSubscriptCard(
        subscript: BinaryExpression,
        assignValue: Expression?,
        span: TokenSpan?,
    ): OperatorHoverHit {
        val isWrite = assignValue != null
        val opLabel = if (isWrite) "[]=" else "[]"
        val dispatchName = if (isWrite) "putAt" else "getAt"
        val receiverType = formatExprType(subscript.leftExpression)
        val indexType = formatExprType(subscript.rightExpression)
        val args = if (assignValue != null) {
            listOf(subscript.rightExpression, assignValue)
        } else {
            listOf(subscript.rightExpression)
        }
        val declared = resolveOperatorMethod(subscript.leftExpression, dispatchName, args)
        val signature = declared?.let { formatDeclaredOperator(it, subscript.leftExpression, args) } ?: if (isWrite) {
            val valueType = formatExprType(assignValue)
            "void putAt($indexType, $valueType)"
        } else {
            val resultType = inferSubscriptReadType(subscript)
            "$resultType getAt($indexType)"
        }
        val description = if (isWrite) {
            "Subscript assignment operator; dispatches `receiver.putAt(index, value)`."
        } else {
            "Subscript access operator; dispatches `receiver.getAt(index)`."
        }
        return OperatorHoverHit(
            operatorText = opLabel,
            tagLabel = "operator",
            isStructural = false,
            container = receiverType.takeUnless { it == "def" },
            signature = signature,
            dispatchNote = "`$opLabel` → `$dispatchName`",
            description = description,
            startOffset = span?.start ?: -1,
            endOffset = span?.end ?: -1,
        )
    }

    private fun buildRegexCard(binary: BinaryExpression, isFullMatch: Boolean, span: TokenSpan?): OperatorHoverHit {
        val leftType = formatExprType(binary.leftExpression)
        val rightType = formatExprType(binary.rightExpression)
        val opText = if (isFullMatch) "==~" else "=~"
        val resultType = if (isFullMatch) "boolean" else "Matcher"
        val description = if (isFullMatch) {
            "Regex match operator. Returns `true` if the entire input string matches the pattern."
        } else {
            "Regex find operator. Creates a `java.util.regex.Matcher` for partial matching against the pattern."
        }
        return OperatorHoverHit(
            operatorText = opText,
            tagLabel = if (isFullMatch) "regex match" else "regex find",
            isStructural = true,
            container = null,
            signature = "$resultType ($leftType $opText $rightType)",
            description = description,
            startOffset = span?.start ?: -1,
            endOffset = span?.end ?: -1,
        )
    }

    private fun buildOverloadableCard(binary: BinaryExpression, opText: String, span: TokenSpan?): OperatorHoverHit {
        val spec = checkNotNull(OVERLOADABLE_BINARY_OPERATORS[opText])
        val receiverExpr = if (spec.reversedOperands) binary.rightExpression else binary.leftExpression
        val argExpr = if (spec.reversedOperands) binary.leftExpression else binary.rightExpression
        val receiverType = formatExprType(receiverExpr)
        val argType = formatExprType(argExpr)
        val dispatch = resolveEffectiveDispatch(opText, spec, resolveReceiverClassNode(receiverExpr))
        val declared = resolveOperatorMethod(receiverExpr, dispatch.methodName, listOf(argExpr))
        val signature = declared?.let { formatDeclaredOperator(it, receiverExpr, listOf(argExpr)) } ?: run {
            val resultType = if (dispatch.comparableEquality) {
                "int"
            } else {
                inferOperatorResultType(binary, opText, receiverType)
            }
            "$resultType ${dispatch.methodName}($argType)"
        }
        return OperatorHoverHit(
            operatorText = opText,
            tagLabel = "operator",
            isStructural = false,
            container = receiverType.takeUnless { it == "def" },
            signature = signature,
            dispatchNote = dispatch.dispatchNote,
            description = dispatch.description,
            startOffset = span?.start ?: -1,
            endOffset = span?.end ?: -1,
        )
    }

    private fun resolveOperatorMethod(
        receiverExpr: Expression,
        methodName: String,
        args: List<Expression>,
    ): MethodNode? {
        val receiverClass = resolveReceiverClassNode(receiverExpr) ?: return null
        val candidates = receiverClass.methodsSafe(methodName).filter {
            !it.isSynthetic && !it.isStatic && it.parameters.size == args.size
        }
        if (candidates.isEmpty()) return null
        val argTypes = args.map(::resolveReceiverClassNode)
        return selectBestOperatorCandidate(candidates, argTypes)
    }

    private fun formatDeclaredOperator(method: MethodNode, receiverExpr: Expression, args: List<Expression>): String {
        val receiverClass = resolveReceiverClassNode(receiverExpr)
            ?: return "${method.returnType.displayName()} ${method.name}()"
        return formatSubstitutedMethodSignature(
            method = method,
            receiver = receiverClass,
            arguments = args,
            displayModifiers = defaultHoverDisplayModifiers(method),
            showAnnotations = false,
        )
    }

    private fun resolveReceiverClassNode(expression: Expression): ClassNode? {
        val astType = (expression as? VariableExpression)?.accessedVariable?.type
            ?.takeUnless { ClassHelper.isDynamicTyped(it) }
            ?: expression.type?.takeUnless { ClassHelper.isDynamicTyped(it) }
        val semantic = context.semantics.resolveType(expression, context.moduleNode)
        val base = when {
            astType != null -> lookupOrRedirect(astType).plainNodeReference.also { copy ->
                if (astType !== astType.redirect() && !astType.genericsTypes.isNullOrEmpty()) {
                    copy.setGenericsTypes(astType.genericsTypes)
                }
            }
            semantic is SemanticType.Known -> {
                val found = lookupClass(semantic.fqn) ?: ClassHelper.makeWithoutCaching(semantic.fqn)
                attachInferredTypeArguments(found, semantic)
            }
            else -> null
        } ?: return null
        return if (base.genericsTypes.isNullOrEmpty()) attachInferredTypeArguments(base, semantic) else base
    }

    private fun lookupOrRedirect(node: ClassNode): ClassNode {
        val redirected = node.redirect()
        if (redirected.isPrimaryClassNode || redirected.isResolved) return redirected
        return lookupClass(redirected.name) ?: redirected
    }

    private fun lookupClass(fqn: String): ClassNode? = context.moduleNode.classes.firstOrNull { it.name == fqn }
        ?: context.loadClassFileNode?.invoke(fqn)

    private fun inferSubscriptReadType(subscript: BinaryExpression): String {
        val receiver = context.semantics.resolveType(subscript.leftExpression, context.moduleNode)
        val isSlice = isSliceIndex(subscript.rightExpression, ::resolveReceiverClassNode)
        val fromSemantic = when (receiver) {
            is SemanticType.Array -> {
                val elem = SemanticTypeFormatter.formatForHover(receiver.componentType)
                if (isSlice) "List<$elem>" else elem
            }
            is SemanticType.Known -> inferKnownSubscriptReadType(
                receiver = receiver,
                isSlice = isSlice,
                isCollection = {
                    isCollectionReceiver(subscript.leftExpression, receiver.fqn, ::resolveReceiverClassNode)
                },
            )
            else -> null
        }
        val inferred = fromSemantic
            ?: resolveReceiverClassNode(subscript.leftExpression)?.let { inferAstSubscriptReadType(it, isSlice) }
        return inferred ?: formatExprType(subscript)
    }

    private fun inferAstSubscriptReadType(cls: ClassNode, isSlice: Boolean): String? {
        val args = cls.genericsTypes.orEmpty()
        val fqn = cls.redirect().name
        val isCollection = fqn in COLLECTION_FQNS || cls.implementsInterfaceSafe(COLLECTION_TYPE)
        val singleArg = args.singleOrNull()?.let { it.type?.displayNameWithArguments() ?: it.name }
        val secondArg = args.getOrNull(1)?.let { it.type?.displayNameWithArguments() ?: it.name }
        return when {
            cls.isArray -> formatSliceOrScalar(cls.componentType.displayNameWithArguments(), isSlice)
            fqn == "java.lang.String" -> "String"
            singleArg != null -> formatSliceOrScalar(singleArg, isSlice && isCollection)
            secondArg != null -> secondArg
            isSlice && isCollection -> "List"
            else -> null
        }
    }

    private fun inferOperatorResultType(binary: BinaryExpression, opText: String, receiverType: String): String =
        when (opText) {
            "==", "!=", "<", "<=", ">", ">=", "in", "!in" -> "boolean"
            "<=>" -> "int"
            "<<" -> receiverType
            else -> formatExprType(binary)
        }

    private fun formatExprType(expression: Expression): String {
        val primitive = (expression as? VariableExpression)?.originType?.takeIf { ClassHelper.isPrimitiveType(it) }
            ?: expression.type?.takeIf { ClassHelper.isPrimitiveType(it) }
        if (primitive != null) return primitive.displayName()
        val semantic = context.semantics.resolveType(expression, context.moduleNode)
        val formatted = when (semantic) {
            is SemanticType.Unknown, is SemanticType.Dynamic -> null
            else -> SemanticTypeFormatter.formatForHover(semantic)
        }
        if (formatted != null) return formatted
        val astType = expression.type?.takeUnless { ClassHelper.isDynamicTyped(it) }
        return astType?.displayNameWithArguments() ?: "def"
    }

    companion object {
        private val INT_TYPES = setOf("int", "Integer", "short", "Short", "byte", "Byte")
    }
}

private fun rangeOperatorToken(range: RangeExpression): String = when {
    !range.isExclusiveLeft && !range.isExclusiveRight -> ".."
    !range.isExclusiveLeft && range.isExclusiveRight -> "..<"
    range.isExclusiveLeft && !range.isExclusiveRight -> "<.."
    else -> "<..<"
}

/**
 * Finds [token] between UTF-16 offsets [start] and [end], skipping whitespace, comments, and
 * closing delimiters around parenthesized expressions, never matching inside comments or identifiers.
 */
private fun findToken(source: String, start: Int, end: Int, token: String, keyword: Boolean): TokenSpan? {
    val safeStart = start.coerceIn(0, source.length)
    val safeEnd = end.coerceIn(safeStart, source.length)
    var i = safeStart
    while (i + token.length <= safeEnd) {
        val ch = source[i]
        val next = source.getOrNull(i + 1)
        when {
            ch == '/' && next == '/' -> i = skipLineComment(source, i, safeEnd)
            ch == '/' && next == '*' -> i = skipBlockComment(source, i, safeEnd)
            source.startsWith(token, i) && (!keyword || hasKeywordBoundaries(source, i, i + token.length, token)) ->
                return TokenSpan(i, i + token.length)
            else -> i++
        }
    }
    return null
}

private fun hasKeywordBoundaries(source: String, start: Int, end: Int, token: String): Boolean {
    val beforeOk = !Character.isJavaIdentifierPart(token.first()) ||
        start == 0 ||
        !Character.isJavaIdentifierPart(source[start - 1])
    val afterOk = end == source.length || !Character.isJavaIdentifierPart(source[end])
    return beforeOk && afterOk
}

private const val SCORE_EXACT_MATCH = 4
private const val SCORE_ASSIGNABLE_SPECIFIC = 3
private const val SCORE_ASSIGNABLE_OBJECT = 2
private const val SCORE_UNKNOWN_ARG = 1
private const val SCORE_MISMATCH = -4

private fun selectBestOperatorCandidate(candidates: List<MethodNode>, argTypes: List<ClassNode?>): MethodNode? =
    candidates
        .filter { candidate ->
            candidate.parameters.indices.all { i ->
                scoreParameterMatch(candidate.parameters[i].type, argTypes.getOrNull(i)) != SCORE_MISMATCH
            }
        }
        .maxWithOrNull(
            compareBy<MethodNode>(
                { candidate -> scoreCandidate(candidate, argTypes) },
                { candidate -> if (candidate.declaringClass?.name != "java.lang.Object") 1 else 0 },
            ),
        )

private fun scoreCandidate(candidate: MethodNode, argTypes: List<ClassNode?>): Int {
    var score = 0
    for (i in candidate.parameters.indices) {
        score += scoreParameterMatch(candidate.parameters[i].type, argTypes.getOrNull(i))
    }
    return score
}

private fun scoreParameterMatch(paramType: ClassNode, actualType: ClassNode?): Int {
    if (actualType == null || ClassHelper.isDynamicTyped(actualType)) return SCORE_UNKNOWN_ARG
    val p = ClassHelper.getWrapper(paramType.redirect())
    val a = ClassHelper.getWrapper(actualType.redirect())
    return when {
        p.name == a.name -> SCORE_EXACT_MATCH
        p.name == "java.lang.Object" -> SCORE_ASSIGNABLE_OBJECT
        isSubtypeSafe(a, p) -> SCORE_ASSIGNABLE_SPECIFIC
        else -> SCORE_MISMATCH
    }
}

private fun isSubtypeSafe(actual: ClassNode, expected: ClassNode): Boolean = try {
    actual.isDerivedFromSafe(expected) || actual.implementsInterfaceSafe(expected)
} catch (_: LinkageError) {
    false
} catch (_: TypeNotPresentException) {
    false
}

private val COMPARABLE_TYPE: ClassNode = ClassHelper.makeWithoutCaching("java.lang.Comparable")
private val COLLECTION_TYPE: ClassNode = ClassHelper.makeWithoutCaching("java.util.Collection")
private val RANGE_TYPE: ClassNode = ClassHelper.makeWithoutCaching("groovy.lang.Range")
private val COLLECTION_FQNS = setOf(
    "java.util.List",
    "java.util.ArrayList",
    "java.util.LinkedList",
    "java.util.Collection",
    "java.util.Set",
    "java.util.HashSet",
    "java.util.LinkedHashSet",
    "java.lang.Iterable",
)

private fun inferKnownSubscriptReadType(
    receiver: SemanticType.Known,
    isSlice: Boolean,
    isCollection: () -> Boolean,
): String? = when {
    receiver.fqn == "java.lang.String" -> "String"
    receiver.typeArgs.size == 1 -> {
        val elem = SemanticTypeFormatter.formatForHover(receiver.typeArgs[0])
        if (isSlice && isCollection()) "List<$elem>" else elem
    }
    receiver.typeArgs.size == 2 -> SemanticTypeFormatter.formatForHover(receiver.typeArgs[1])
    else -> null
}

private fun formatSliceOrScalar(elementType: String, asSlice: Boolean): String =
    if (asSlice) "List<$elementType>" else elementType

private fun isSliceIndex(indexExpr: Expression, resolveClass: (Expression) -> ClassNode?): Boolean {
    if (indexExpr is RangeExpression || indexExpr is ListExpression) return true
    val indexClass = resolveClass(indexExpr) ?: return false
    return isSliceType(indexClass)
}

private fun isCollectionReceiver(
    receiverExpr: Expression,
    fqn: String,
    resolveClass: (Expression) -> ClassNode?,
): Boolean {
    if (fqn in COLLECTION_FQNS) return true
    val cls = resolveClass(receiverExpr) ?: return false
    return cls.redirect().name == "java.util.Collection" || cls.implementsInterfaceSafe(COLLECTION_TYPE)
}

private fun isSliceType(type: ClassNode): Boolean = try {
    val target = type.redirect()
    target.name == "groovy.lang.Range" ||
        target.name == "java.util.Collection" ||
        target.implementsInterfaceSafe(RANGE_TYPE) ||
        target.implementsInterfaceSafe(COLLECTION_TYPE)
} catch (_: LinkageError) {
    false
} catch (_: TypeNotPresentException) {
    false
}

private data class EffectiveOperatorDispatch(
    val methodName: String,
    val dispatchNote: String,
    val description: String,
    val comparableEquality: Boolean,
)

private fun resolveEffectiveDispatch(
    opText: String,
    spec: OverloadableOperatorSpec,
    receiverClass: ClassNode?,
): EffectiveOperatorDispatch {
    val isComparableEq = (opText == "==" || opText == "!=") &&
        receiverClass != null &&
        implementsComparable(receiverClass)
    return when {
        isComparableEq && opText == "==" -> EffectiveOperatorDispatch(
            methodName = "compareTo",
            dispatchNote = "`==` → `compareTo == 0`",
            description = "Null-safe Groovy equality on `Comparable`; dispatches `left.compareTo(right) == 0`.",
            comparableEquality = true,
        )
        isComparableEq -> EffectiveOperatorDispatch(
            methodName = "compareTo",
            dispatchNote = "`!=` → `compareTo != 0`",
            description = "Null-safe Groovy inequality on `Comparable`; dispatches `left.compareTo(right) != 0`.",
            comparableEquality = true,
        )
        else -> EffectiveOperatorDispatch(
            methodName = spec.dispatchMethod,
            dispatchNote = "`$opText` → `${spec.dispatchMethod}`",
            description = spec.description,
            comparableEquality = false,
        )
    }
}

private fun implementsComparable(receiverClass: ClassNode): Boolean = try {
    val target = receiverClass.redirect()
    target.name == "java.lang.Comparable" || target.implementsInterfaceSafe(COMPARABLE_TYPE)
} catch (_: LinkageError) {
    false
} catch (_: TypeNotPresentException) {
    false
}

private fun skipLineComment(source: String, start: Int, limit: Int): Int {
    var i = start + 2
    while (i < limit && source[i] != '\n') i++
    return i
}

private fun skipBlockComment(source: String, start: Int, limit: Int): Int {
    var i = start + 2
    while (i + 1 < limit && !(source[i] == '*' && source[i + 1] == '/')) i++
    return (i + 2).coerceAtMost(limit)
}
