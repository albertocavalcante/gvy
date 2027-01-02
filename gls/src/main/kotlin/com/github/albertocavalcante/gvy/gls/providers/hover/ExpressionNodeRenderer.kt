// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.groovyparser.ast.GroovyAstModel
import com.github.albertocavalcante.groovyparser.ast.isDynamic
import com.github.albertocavalcante.gvy.gls.documentation.SignatureFormatter
import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.CodeFence
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceHeader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceTag
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SemanticNote
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SignatureBlock
import com.github.albertocavalcante.gvy.gls.providers.hover.model.StructuredDocumentation
import com.github.albertocavalcante.gvy.semantics.SemanticType
import com.github.albertocavalcante.gvy.semantics.SemanticTypeFormatter
import com.github.albertocavalcante.gvy.semantics.native.ClosureHoverInfo
import com.github.albertocavalcante.gvy.semantics.native.ClosureSpecialVariableInfo
import com.github.albertocavalcante.gvy.semantics.native.ClosureSpecialVariableKind
import com.github.albertocavalcante.gvy.semantics.native.CompositeTraitInfo
import com.github.albertocavalcante.gvy.semantics.native.DestructuredVariableInfo
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
import com.github.albertocavalcante.gvy.semantics.native.OperatorHoverHit
import com.github.albertocavalcante.gvy.semantics.native.detectCompositeTraitBinding
import com.github.albertocavalcante.gvy.semantics.native.detectCompositeTraitExpression
import com.github.albertocavalcante.gvy.semantics.native.displayName
import com.github.albertocavalcante.gvy.semantics.native.findDestructuringDeclaration
import com.github.albertocavalcante.gvy.semantics.native.resolveDestructuredDeclaration
import com.github.albertocavalcante.gvy.semantics.native.resolveDestructuredVariable
import com.github.albertocavalcante.gvy.semantics.toSemanticType
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.BinaryExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.GStringExpression
import org.codehaus.groovy.ast.expr.MapExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import java.math.BigInteger

private val HEX_LITERAL_REGEX = Regex("""^[-+]?0[xX][0-9a-fA-F_]+[lLgGiI]?$""")
private val BINARY_LITERAL_REGEX = Regex("""^[-+]?0[bB][01_]+[lLgGiI]?$""")
private val OCTAL_LITERAL_REGEX = Regex("""^[-+]?0[0-7_]*[0-7][0-7_]*[lLgGiI]?$""")

private const val RADIX_HEX = 16
private const val RADIX_BINARY = 2

/**
 * Renders expression nodes into structured [HoverModel] cards.
 */
internal object ExpressionNodeRenderer {

    fun renderVariableExpression(
        node: VariableExpression,
        moduleNode: ModuleNode?,
        semantics: GroovySemantics,
        loadClassFileNode: ((String) -> ClassNode?)? = null,
        closureSpecialInfo: ClosureSpecialVariableInfo? = null,
    ): HoverModel {
        if (closureSpecialInfo != null) return buildClosureSpecialVariableModel(closureSpecialInfo)
        val special = moduleNode?.let { renderSpecialVariableModel(node, it, semantics, loadClassFileNode) }
        if (special != null) return special

        return if (!node.type.isDynamic() || node.declaresObject()) {
            HoverModel(
                kind = HoverSymbolKind.LOCAL_VARIABLE,
                signature = SignatureBlock("${SignatureFormatter.formatType(node.writtenType())} ${node.name}"),
            )
        } else {
            val type = if (moduleNode != null) {
                semantics.resolveType(node, moduleNode)
            } else {
                node.type.toSemanticType()
            }
            buildDynamicLocalModel(node.name, type)
        }
    }

    private fun renderSpecialVariableModel(
        node: VariableExpression,
        moduleNode: ModuleNode,
        semantics: GroovySemantics,
        loadClassFileNode: ((String) -> ClassNode?)?,
    ): HoverModel? {
        val traitInfo = detectCompositeTraitBinding(
            variable = node,
            moduleNode = moduleNode,
            resolveReceiverClass = { expr ->
                resolveBaseReceiverClassForTrait(expr, moduleNode, semantics, loadClassFileNode)
            },
        ) { expr ->
            resolveBaseExprTypeForTrait(expr, moduleNode, semantics)
        }
        if (traitInfo != null) return renderCompositeTraitCard(traitInfo, variableName = node.name)

        return findDestructuringDeclaration(node, moduleNode)?.let { decl ->
            semantics.resolveDestructuredVariable(node, decl, moduleNode)?.let(::buildDestructuredVariableModel)
        }
    }

    fun renderDeclarationExpression(
        node: DeclarationExpression,
        moduleNode: ModuleNode?,
        semantics: GroovySemantics,
        loadClassFileNode: ((String) -> ClassNode?)? = null,
    ): HoverModel {
        if (node.isMultipleAssignmentDeclaration) {
            return renderDestructuringDeclaration(node, moduleNode, semantics)
        }

        val varExpr = node.leftExpression as? VariableExpression
        val name = varExpr?.name ?: "unknown"

        if (varExpr != null && varExpr.isDynamicTyped) {
            detectCompositeTraitExpression(
                node = node.rightExpression,
                resolveReceiverClass = { expr ->
                    resolveBaseReceiverClassForTrait(expr, moduleNode, semantics, loadClassFileNode)
                },
            ) { expr ->
                resolveBaseExprTypeForTrait(expr, moduleNode, semantics)
            }?.let { return renderCompositeTraitCard(it, variableName = name) }
        }

        val inferred = if (moduleNode != null) {
            semantics.resolveType(node.rightExpression, moduleNode)
        } else {
            (varExpr?.writtenType() ?: node.leftExpression.type).toSemanticType()
        }
        // A type written in the declaration is the variable's type; only `def` is inferred from the initialiser.
        val declared = varExpr?.takeUnless { it.isDynamicTyped }?.originType?.toSemanticType()
        if (declared == null) {
            return buildDynamicLocalModel(name, inferred)
        }

        // `Object` reads as dynamic to the resolver, but the user wrote it.
        val displayType = when {
            varExpr.declaresObject() -> "Object"
            // What was written, with its type arguments; the semantic type of a declaration carries none.
            else -> SignatureFormatter.formatType(varExpr.originType)
        }
        val inferredDisplay = SemanticTypeFormatter.formatForHover(inferred)
        val notes = if (inferred.isInformative() && inferredDisplay != displayType) {
            listOf(SemanticNote("Inferred", CodeFence.inlineCode(inferredDisplay)))
        } else {
            emptyList()
        }
        return HoverModel(
            kind = HoverSymbolKind.LOCAL_VARIABLE,
            signature = SignatureBlock("$displayType $name"),
            semanticNotes = notes,
        )
    }

    fun renderCompositeTraitCard(info: CompositeTraitInfo, variableName: String? = null): HoverModel {
        val code = if (variableName != null) {
            "${info.compositeSignature} $variableName"
        } else {
            info.compositeSignature
        }
        return HoverModel(
            kind = if (variableName != null) HoverSymbolKind.LOCAL_VARIABLE else HoverSymbolKind.TRAIT,
            provenance = ProvenanceHeader(
                container = if (variableName != null) "local" else null,
                tags = listOf(ProvenanceTag("composite trait", BadgeTone.TYPE_ACCENT)),
            ),
            signature = SignatureBlock(code = code),
        )
    }

    fun renderPropertyExpression(
        node: PropertyExpression,
        moduleNode: ModuleNode?,
        semantics: GroovySemantics,
        model: GroovyAstModel?,
    ): HoverModel {
        val propertyName = node.propertyAsString ?: node.property.text
        val objectType = thisReceiverType(node, model)
            ?: propertyExpressionType(node.objectExpression, moduleNode, semantics)
        val propertyType = propertyExpressionType(node, moduleNode, semantics)

        // The parser also marks a spread (`*.`) as safe; only a written `?.` is a safe navigation.
        val safeNavigation = node.isSafe && !node.isSpreadSafe
        val container = objectType?.takeUnless { it == "def" }
        val tags = listOfNotNull(
            ProvenanceTag("dynamic", BadgeTone.WARNING).takeIf { propertyType == null },
            ProvenanceTag("safe (?.)", BadgeTone.MUTED).takeIf { safeNavigation },
            ProvenanceTag("spread (*.)", BadgeTone.MUTED).takeIf { node.isSpreadSafe },
        ).take(ProvenanceHeader.MAX_PROVENANCE_TAGS)
        val provenance = if (container != null || tags.isNotEmpty()) {
            ProvenanceHeader(container = container, tags = tags)
        } else {
            null
        }
        return HoverModel(
            kind = HoverSymbolKind.PROPERTY,
            provenance = provenance,
            signature = SignatureBlock("${propertyType ?: "def"} $propertyName"),
        )
    }

    fun renderBinaryExpression(node: BinaryExpression, operatorHit: OperatorHoverHit? = null): HoverModel {
        if (operatorHit != null) return renderOperatorHit(operatorHit)
        val leftType = node.leftExpression.writtenType().displayName()
        val rightType = node.rightExpression.writtenType().displayName()
        return HoverModel(
            kind = HoverSymbolKind.OPERATOR,
            provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("operator", BadgeTone.MUTED))),
            signature = SignatureBlock("$leftType ${node.operation.text} $rightType"),
        )
    }

    fun renderOperatorHit(hit: OperatorHoverHit, range: Range? = null): HoverModel {
        val tone = if (hit.isStructural) BadgeTone.TYPE_ACCENT else BadgeTone.MUTED
        return HoverModel(
            kind = HoverSymbolKind.OPERATOR,
            provenance = ProvenanceHeader(
                container = hit.container,
                tags = listOf(ProvenanceTag(hit.tagLabel, tone)),
            ),
            signature = SignatureBlock(hit.signature),
            semanticNotes = hit.dispatchNote?.let { listOf(SemanticNote("Dispatch", it)) }.orEmpty(),
            documentation = hit.description?.let { StructuredDocumentation(summary = it) },
            range = range,
        )
    }

    fun renderClosureExpression(node: ClosureExpression, info: ClosureHoverInfo? = null): HoverModel {
        // Groovy represents an explicit zero-parameter closure (`{ -> 1 }`) with `parameters == null`,
        // while an implicit `it` closure (`{ it + 1 }`) has an empty parameter array.
        val signature = when {
            node.parameters == null -> "{ -> ... }"
            node.parameters.isEmpty() -> {
                val itType = info?.inferredItType
                if (itType != null) "{ $itType it -> ... }" else "{ it -> ... }"
            }
            else -> {
                val formatted = node.parameters.mapIndexed { idx, param ->
                    val inferred = info?.inferredParamTypes?.getOrNull(idx)
                    if (param.isDynamicTyped && inferred != null) {
                        "$inferred ${param.name}"
                    } else {
                        SignatureFormatter.formatParameter(param, HOVER_SIGNATURE_OPTIONS)
                    }
                }.joinToString(", ")
                "{ $formatted -> ... }"
            }
        }
        val notes = buildClosureNotes(info)
        val openBraceRange = if (node.lineNumber > 0 && node.columnNumber > 0) {
            Range(
                Position(node.lineNumber - 1, node.columnNumber - 1),
                Position(node.lineNumber - 1, node.columnNumber),
            )
        } else {
            null
        }
        return HoverModel(
            kind = HoverSymbolKind.CLOSURE,
            provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("closure", BadgeTone.TYPE_ACCENT))),
            signature = SignatureBlock(signature),
            semanticNotes = notes,
            range = openBraceRange,
        )
    }

    fun renderConstantExpression(node: ConstantExpression, model: GroovyAstModel?, sourceText: String?): HoverModel? {
        val parentGString = model?.getParent(node) as? GStringExpression
        if (parentGString != null && parentGString.strings.any { it === node }) {
            return renderGStringExpression(parentGString, model)
        }
        val slice = extractLiteralSourceSlice(
            sourceText = sourceText,
            startLine = node.lineNumber,
            startCol = node.columnNumber,
            endLine = node.lastLineNumber,
            endCol = node.lastColumnNumber,
        ) ?: return null
        return when (val value = node.value) {
            is Number -> renderContextualNumberLiteral(node, value, slice.preview)
            is String -> renderContextualStringLiteral(slice)
            else -> null
        }
    }

    fun renderGStringExpression(node: GStringExpression, model: GroovyAstModel?): HoverModel? {
        if (!isGStringMapKey(node, model)) return null
        return HoverModel(
            kind = HoverSymbolKind.LITERAL_CONTEXTUAL,
            provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("GString map key", BadgeTone.WARNING))),
            signature = SignatureBlock(node.displayArgument()),
            semanticNotes = listOf(
                SemanticNote(
                    label = "Hazard",
                    value = "GString keys do not equal String keys in Map lookups; " +
                        "call `.toString()` if looking up by String.",
                ),
            ),
        )
    }
}

private fun buildClosureNotes(info: ClosureHoverInfo?): List<SemanticNote> {
    if (info == null) return emptyList()
    return buildList {
        info.delegateType?.let { delegate ->
            val strategySuffix = info.delegationStrategy
                ?.let { " (${CodeFence.inlineCode(it.constantName)})" }
                .orEmpty()
            add(SemanticNote("Delegate", "${CodeFence.inlineCode(delegate)}$strategySuffix"))
        }
        info.ownerType?.let { owner ->
            add(SemanticNote("Owner", CodeFence.inlineCode(owner)))
        }
    }
}

private fun buildClosureSpecialVariableModel(info: ClosureSpecialVariableInfo): HoverModel {
    val type = info.resolvedType ?: "Object"
    return when (info.kind) {
        ClosureSpecialVariableKind.IT -> {
            val tag = if (info.resolvedType != null) {
                ProvenanceTag("inferred", BadgeTone.TYPE_ACCENT)
            } else {
                ProvenanceTag("implicit", BadgeTone.MUTED)
            }
            HoverModel(
                kind = HoverSymbolKind.PARAMETER,
                provenance = ProvenanceHeader(container = "closure parameter", tags = listOf(tag)),
                signature = SignatureBlock("$type it"),
            )
        }
        ClosureSpecialVariableKind.DELEGATE -> buildClosureContextVarModel(
            tag = "delegate",
            signature = "$type delegate",
            notes = listOfNotNull(
                info.closureInfo.delegationStrategy?.let {
                    SemanticNote("Strategy", CodeFence.inlineCode(it.constantName))
                },
                info.closureInfo.ownerType?.let { SemanticNote("Owner", CodeFence.inlineCode(it)) },
            ),
        )
        ClosureSpecialVariableKind.OWNER -> buildClosureContextVarModel(
            tag = "owner",
            signature = "$type owner",
            notes = info.closureInfo.thisObjectType
                ?.takeIf { it != type }
                ?.let { listOf(SemanticNote("thisObject", CodeFence.inlineCode(it))) }
                .orEmpty(),
        )
        ClosureSpecialVariableKind.THIS_OBJECT -> buildClosureContextVarModel("thisObject", "$type thisObject")
    }
}

private fun buildClosureContextVarModel(
    tag: String,
    signature: String,
    notes: List<SemanticNote> = emptyList(),
): HoverModel = HoverModel(
    kind = HoverSymbolKind.LOCAL_VARIABLE,
    provenance = ProvenanceHeader(
        container = "closure",
        tags = listOf(ProvenanceTag(tag, BadgeTone.TYPE_ACCENT)),
    ),
    signature = SignatureBlock(signature),
    semanticNotes = notes,
)

private fun buildDestructuredVariableModel(info: DestructuredVariableInfo): HoverModel {
    val rhsDisplay = info.rhsDisplayType
    val noteValue = if (rhsDisplay != null) {
        "element ${info.index} of ${CodeFence.inlineCode(rhsDisplay)}"
    } else {
        "element ${info.index}"
    }
    val destructuredNote = SemanticNote("Destructured", noteValue)
    if (info.isExplicitlyTyped) {
        val displayType = if (info.variable.declaresObject()) {
            "Object"
        } else {
            SignatureFormatter.formatType(info.variable.originType)
        }
        return HoverModel(
            kind = HoverSymbolKind.LOCAL_VARIABLE,
            signature = SignatureBlock("$displayType ${info.variable.name}"),
            semanticNotes = listOf(destructuredNote),
        )
    }
    val base = buildDynamicLocalModel(info.variable.name, info.elementType)
    return base.copy(semanticNotes = base.semanticNotes + destructuredNote)
}

private fun renderDestructuringDeclaration(
    node: DeclarationExpression,
    moduleNode: ModuleNode?,
    semantics: GroovySemantics,
): HoverModel {
    val entries = if (moduleNode != null) {
        semantics.resolveDestructuredDeclaration(node, moduleNode)
    } else {
        emptyList()
    }
    val tupleText = entries.joinToString(", ", "(", ")") { (variable, type) ->
        val typeText = if (!variable.isDynamicTyped) {
            SignatureFormatter.formatType(variable.originType)
        } else {
            SemanticTypeFormatter.formatForDeclaration(type)
        }
        if (typeText == "def") variable.name else "$typeText ${variable.name}"
    }
    val signature = if (entries.isNotEmpty()) "def $tupleText" else node.text
    return HoverModel(
        kind = HoverSymbolKind.LOCAL_VARIABLE,
        provenance = ProvenanceHeader(
            container = "local",
            tags = listOf(ProvenanceTag("destructured", BadgeTone.MUTED)),
        ),
        signature = SignatureBlock(signature),
    )
}

internal fun resolveBaseExprTypeForTrait(
    expression: Expression,
    moduleNode: ModuleNode?,
    semantics: GroovySemantics,
): String? {
    if (!ClassHelper.isDynamicTyped(expression.type)) {
        return expression.type.displayName()
    }
    moduleNode ?: return null
    return when (val type = semantics.resolveType(expression, moduleNode)) {
        is SemanticType.Dynamic, is SemanticType.Unknown, is SemanticType.Null -> null
        else -> SemanticTypeFormatter.formatForHover(type)
    }
}

internal fun resolveBaseReceiverClassForTrait(
    expression: Expression,
    moduleNode: ModuleNode?,
    semantics: GroovySemantics,
    loadClassFileNode: ((String) -> ClassNode?)? = null,
): ClassNode? {
    if (!ClassHelper.isDynamicTyped(expression.type)) {
        return expression.type.redirect()
    }
    val fqn = (moduleNode?.let { semantics.resolveType(expression, it) } as? SemanticType.Known)?.fqn ?: return null
    return moduleNode.classes.find { it.name == fqn } ?: loadClassFileNode?.invoke(fqn)
}

private fun buildDynamicLocalModel(name: String, type: SemanticType): HoverModel {
    val displayType = SemanticTypeFormatter.formatForDeclaration(type)
    if (type.isInformative() && displayType != "def") {
        return HoverModel(
            kind = HoverSymbolKind.LOCAL_VARIABLE,
            provenance = ProvenanceHeader(
                container = "local",
                tags = listOf(ProvenanceTag("inferred", BadgeTone.TYPE_ACCENT)),
            ),
            signature = SignatureBlock("$displayType $name"),
        )
    }
    val description = SemanticTypeFormatter.formatForHover(type)
    val notes = if (type !is SemanticType.Dynamic && type !is SemanticType.Unknown && description != displayType) {
        listOf(SemanticNote("Inferred", CodeFence.inlineCode(description)))
    } else {
        emptyList()
    }
    return HoverModel(
        kind = HoverSymbolKind.LOCAL_VARIABLE,
        provenance = ProvenanceHeader(
            container = "local",
            tags = listOf(ProvenanceTag("dynamic", BadgeTone.WARNING)),
        ),
        signature = SignatureBlock("def $name"),
        semanticNotes = notes,
    )
}

private fun VariableExpression.declaresObject(): Boolean {
    // An unbound Object-shaped expression alone is also how Groovy represents dynamic reads.
    val binding = accessedVariable ?: return false
    return !binding.isDynamicTyped && binding.originType.name == "java.lang.Object"
}

private fun propertyExpressionType(
    expression: Expression,
    moduleNode: ModuleNode?,
    semantics: GroovySemantics,
): String? {
    if (!ClassHelper.isDynamicTyped(expression.type)) {
        return expression.type.displayName()
    }
    if (moduleNode == null) {
        return null
    }

    return when (val type = semantics.resolveType(expression, moduleNode)) {
        is SemanticType.Dynamic, is SemanticType.Unknown, is SemanticType.Null -> null
        else -> SemanticTypeFormatter.formatForHover(type)
    }
}

private fun renderContextualNumberLiteral(node: ConstantExpression, value: Number, rawSource: String): HoverModel? {
    val integral = when (value) {
        is BigInteger -> value
        is Byte, is Short, is Int, is Long -> BigInteger.valueOf(value.toLong())
        else -> return null
    }
    val (tagLabel, formattedValue) = when {
        HEX_LITERAL_REGEX.matches(rawSource) ->
            "hex literal" to "$integral · ${formatSignedRadix(integral, "0b", RADIX_BINARY)}"
        BINARY_LITERAL_REGEX.matches(rawSource) ->
            "binary literal" to "$integral · ${formatSignedRadix(integral, "0x", RADIX_HEX)}"
        OCTAL_LITERAL_REGEX.matches(rawSource) ->
            "octal literal" to "$integral · ${formatSignedRadix(integral, "0x", RADIX_HEX)}"
        else -> return null
    }
    return HoverModel(
        kind = HoverSymbolKind.LITERAL_CONTEXTUAL,
        provenance = ProvenanceHeader(tags = listOf(ProvenanceTag(tagLabel, BadgeTone.MUTED))),
        signature = SignatureBlock("${node.type.displayName()} $rawSource"),
        semanticNotes = listOf(SemanticNote("Value", formattedValue)),
    )
}

private fun formatSignedRadix(value: BigInteger, prefix: String, radix: Int): String {
    val sign = if (value.signum() < 0) "-" else ""
    val digits = value.abs().toString(radix).uppercase()
    return "$sign$prefix$digits"
}

private fun renderContextualStringLiteral(slice: SourceSlice): HoverModel? {
    val escapes = slice.unicodeEscapes
    if (escapes.isEmpty()) return null

    val decoded = escapes.joinToString(", ") { hex ->
        val codePoint = hex.toInt(RADIX_HEX)
        val char = codePoint.toChar()
        if (Character.isISOControl(codePoint)) {
            "`\\u$hex` (U+$hex)"
        } else {
            "`\\u$hex` → ${CodeFence.inlineCode(char.toString())} (U+$hex)"
        }
    }
    return HoverModel(
        kind = HoverSymbolKind.LITERAL_CONTEXTUAL,
        provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("unicode escape", BadgeTone.MUTED))),
        signature = SignatureBlock(slice.preview),
        semanticNotes = listOf(SemanticNote("Decoded", decoded)),
    )
}

private fun isGStringMapKey(node: GStringExpression, model: GroovyAstModel?): Boolean {
    val parent = model?.getParent(node) ?: return false
    val map = parent as? MapExpression ?: (model.getParent(parent) as? MapExpression) ?: return false
    return map.mapEntryExpressions.any { it.keyExpression === node }
}

/** Whether the type names something: not unknown, dynamic or `null`, in any of its parts. */
private fun SemanticType.isInformative(): Boolean = when (this) {
    is SemanticType.Unknown, is SemanticType.Dynamic, SemanticType.Null -> false
    is SemanticType.Primitive -> true
    is SemanticType.Known -> typeArgs.all { it.isInformative() }
    is SemanticType.Array -> componentType.isInformative()
    is SemanticType.Union -> types.all { it.isInformative() }
}

/**
 * The type as declared: Groovy boxes a primitive in [VariableExpression.getType] and keeps what was written. Any other
 * expression has only its type.
 */
private fun Expression.writtenType(): ClassNode =
    (this as? VariableExpression)?.originType?.takeIf { ClassHelper.isPrimitiveType(it) } ?: type
