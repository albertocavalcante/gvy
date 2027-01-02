// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.hover

import com.github.albertocavalcante.gvy.gls.providers.hover.model.BadgeTone
import com.github.albertocavalcante.gvy.gls.providers.hover.model.CodeFence
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverModel
import com.github.albertocavalcante.gvy.gls.providers.hover.model.HoverSymbolKind
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceHeader
import com.github.albertocavalcante.gvy.gls.providers.hover.model.ProvenanceTag
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SemanticNote
import com.github.albertocavalcante.gvy.gls.providers.hover.model.SignatureBlock
import com.github.albertocavalcante.gvy.gls.providers.hover.model.StructuredDocumentation
import com.github.albertocavalcante.gvy.semantics.native.AnnotationMetaInfo
import com.github.albertocavalcante.gvy.semantics.native.StarImportUsage
import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.PackageNode

private const val MAX_STAR_IMPORT_SYMBOLS = 10

/**
 * Renders metadata nodes (imports, packages, annotations) into structured [HoverModel] cards.
 */
internal object MetadataNodeRenderer {
    private val logger = KotlinLogging.logger {}

    fun renderImportNode(node: ImportNode, starUsage: StarImportUsage? = null): HoverModel {
        val formatted = formatImport(node)
        logger.debug { "formatImport result: '$formatted'" }
        val pkg = node.packageName
            ?.removeSuffix(".")
            ?.takeIf { it.isNotBlank() }
            ?: node.className?.substringBeforeLast('.', "")?.takeIf { it.isNotBlank() }
        val tags = listOfNotNull(
            ProvenanceTag("static import", BadgeTone.MUTED).takeIf { node.isStatic },
            ProvenanceTag("star import", BadgeTone.MUTED).takeIf { node.isStar },
        ).take(ProvenanceHeader.MAX_PROVENANCE_TAGS)
        val provenance = if (pkg != null || tags.isNotEmpty()) {
            ProvenanceHeader(container = pkg, tags = tags)
        } else {
            null
        }
        val usageDoc = starUsage?.let { StructuredDocumentation(summary = formatStarImportSummary(it)) }
        return HoverModel(
            kind = HoverSymbolKind.IMPORT,
            provenance = provenance,
            signature = SignatureBlock(code = formatted),
            documentation = usageDoc,
        )
    }

    fun renderPackageNode(node: PackageNode): HoverModel = HoverModel(
        kind = HoverSymbolKind.PACKAGE,
        provenance = ProvenanceHeader(tags = listOf(ProvenanceTag("package", BadgeTone.MUTED))),
        signature = SignatureBlock(code = "package ${node.name.removeSuffix(".")}"),
    )

    fun renderAnnotationNode(node: AnnotationNode, metaInfo: AnnotationMetaInfo? = null): HoverModel {
        val pkg = node.classNode.packageName?.takeIf { it.isNotBlank() }
        val members = if (node.members.isNotEmpty()) {
            "(${node.members.entries.joinToString(", ") { "${it.key} = ${it.value.displayArgument()}" }})"
        } else {
            ""
        }
        return HoverModel(
            kind = HoverSymbolKind.ANNOTATION_TYPE,
            provenance = ProvenanceHeader(
                container = pkg,
                tags = listOf(ProvenanceTag("annotation", BadgeTone.TYPE_ACCENT)),
            ),
            signature = SignatureBlock(code = "@${node.classNode.nameWithoutPackage}$members"),
            semanticNotes = buildAnnotationMetaNotes(metaInfo),
        )
    }

    private fun formatImport(node: ImportNode): String = buildString {
        append("import ")
        // A package star import has no class node; Groovy stores its package with a trailing dot.
        if (node.isStar && !node.isStatic) {
            append(node.packageName.removeSuffix("."))
            append(".*")
            return@buildString
        }
        if (node.isStatic) append("static ")
        append(node.className)
        if (node.isStatic && node.fieldName != null && !node.isStar) {
            append(".${node.fieldName}")
        }
        if (node.isStar) append(".*")

        val simpleClassName = node.className.substringAfterLast('.')
        node.alias?.let {
            if (it != simpleClassName) {
                append(" as $it")
            }
        }
    }
}

private fun formatStarImportSummary(usage: StarImportUsage): String {
    val symbols = usage.usedSymbols
    if (symbols.isEmpty()) return "*Not used in this file*"
    val displayed = symbols.take(MAX_STAR_IMPORT_SYMBOLS).joinToString(", ") { CodeFence.inlineCode(it) }
    val overflow = symbols.size - MAX_STAR_IMPORT_SYMBOLS
    val suffix = if (overflow > 0) ", (+$overflow more)" else ""
    return "*Used in this file (${symbols.size}):* $displayed$suffix"
}

internal fun buildAnnotationMetaNotes(meta: AnnotationMetaInfo?): List<SemanticNote> {
    if (meta == null || meta.isEmpty) return emptyList()
    return buildList {
        meta.generates?.let { add(SemanticNote("Generates", it)) }
        if (meta.targets.isNotEmpty()) {
            add(SemanticNote("Target", meta.targets.joinToString(", ") { CodeFence.inlineCode(it) }))
        }
        meta.retention?.let { add(SemanticNote("Retention", CodeFence.inlineCode(it))) }
        if (meta.memberDefaults.isNotEmpty()) {
            val formatted = meta.memberDefaults.joinToString(", ") { member ->
                CodeFence.inlineCode("${member.name} = ${member.defaultValue}")
            }
            val overflow = meta.totalMemberDefaultCount - meta.memberDefaults.size
            val suffix = if (overflow > 0) ", (+$overflow more)" else ""
            add(SemanticNote("Defaults", "$formatted$suffix"))
        }
    }
}
