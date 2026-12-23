// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.rename

import com.github.albertocavalcante.groovyparser.ast.visitor.MemberNameSite
import com.github.albertocavalcante.groovyparser.ast.visitor.MemberUse
import com.github.albertocavalcante.groovyparser.ast.visitor.MemberUses
import com.github.albertocavalcante.gvy.gls.compilation.CompiledDocumentSnapshot
import com.github.albertocavalcante.gvy.gls.providers.references.memberName
import com.github.albertocavalcante.gvy.gls.utils.DeclarationRanges
import com.github.albertocavalcante.gvy.gls.utils.ParameterSourceRanges
import com.github.albertocavalcante.gvy.gls.utils.TextIndex
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import java.net.URI

/**
 * The complete edit of a field or property rename in the document that declares it: every token that spells the name
 * is an edit or proven to be something else (see [ClassUseCoverage]), or the rename is refused with
 * [RenameRefusedException].
 */
internal object MemberRenameUses {
    /** The edits renaming [target] makes; [located], as it came, when the target is not a field or property. */
    fun covering(target: RenameProvider.RenameTarget, located: List<Location>): List<Location> {
        val module = target.compiled.parseResult.ast ?: return located
        val member = MemberUses.of(target.definition, module) ?: return located
        return covering(member, target.compiled, target.documentUri, located)
    }

    private fun covering(
        member: MemberUses,
        compiled: CompiledDocumentSnapshot,
        documentUri: URI,
        located: List<Location>,
    ): List<Location> {
        val name = member.name
        val source = TextIndex(compiled.sourceText)
        val occurrences = compiled.parseResult.tokenIndex?.nameOccurrences(compiled.sourceText, name)
            ?: refuse("Cannot rename '$name': the source cannot be read as complete tokens")
        if (located.any { URI.create(it.uri) != documentUri }) {
            refuse("Cannot rename '$name': an edit it found is outside the document being renamed")
        }
        member.redeclaredBy?.let {
            refuse("Cannot rename '$name': '$it' declares it as well, and may override it")
        }
        fun lineOf(offset: Int) = source.positionOf(offset).line + 1

        val names = MemberNames(member, source, occurrences.map { NameSpan(it.start, it.end) })
        names.unproven?.let {
            refuse("Cannot rename '$name': a use at line ${lineOf(it)} could not be classified")
        }
        val account = NameAccount(
            name,
            names.occurrences,
            located = names.uses + located
                .map { NameSpan(source.offsetOf(it.range.start), source.offsetOf(it.range.end)) }
                // Find-references also lists `p.name` where `getName()` answers it, which keeps its name.
                .filter { it !in names.others },
            uses = emptyList(),
            others = names.others,
        )
        return when (val uses = ClassUseCoverage.check(account, ::lineOf)) {
            is ClassUses.Complete -> uses.edits.map {
                Location(documentUri.toString(), Range(source.positionOf(it.start), source.positionOf(it.end)))
            }
            is ClassUses.Refused -> refuse(uses.reason)
        }
    }

    private fun refuse(message: String): Nothing =
        throw RenameRefusedException(ResponseError(ResponseErrorCode.RequestFailed, message, null))
}

/** Which of the [occurrences] of a member's name in one source are uses of it, and which are other names. */
private class MemberNames(member: MemberUses, private val source: TextIndex, val occurrences: List<NameSpan>) {
    private val ranges = DeclarationRanges(source)
    private val parameters = ParameterSourceRanges(source)
    private val written = member.sites.map { it to nameAt(it) }

    val uses: List<NameSpan> = written.mapNotNull { (site, span) -> span.takeIf { site.use == MemberUse.MEMBER } }

    val others: List<NameSpan> =
        written.mapNotNull { (site, span) -> span.takeIf { site.use == MemberUse.OTHER } } +
            member.headers.mapNotNull { ranges.range(it) }.map(::span)
                .flatMap { header -> occurrences.filter { it in header } }

    /**
     * The offset of a use that may be of the member, or that is but whose name is not a token of its own (`c.'name'`),
     * so that no edit covers it. It refuses the rename whatever else the same name was found to be.
     */
    val unproven: Int? = written.firstNotNullOfOrNull { (site, span) ->
        (site as? MemberNameSite.Reference)
            ?.takeIf { it.use == MemberUse.UNPROVEN || (it.use == MemberUse.MEMBER && span == null) }
            ?.let { ranges.range(it.node) }
            ?.let { source.offsetOf(it.start) }
    }

    private fun nameAt(site: MemberNameSite): NameSpan? {
        val window = when (site) {
            is MemberNameSite.Reference -> ranges.range(site.node)?.let(::span)
            is MemberNameSite.OfField -> site.field.memberName(ranges, source)?.let(::span)
            is MemberNameSite.OfMethod -> ranges.methodName(site.method)?.let(::span)
            is MemberNameSite.OfParameter -> parameters.name(site.parameter)?.let {
                val start = source.offsetOf(Position(it.line, it.start))
                NameSpan(start, start + it.length)
            }
            is MemberNameSite.OfStaticCall -> ranges.range(site.call)?.let(::span)
                ?.let { NameSpan(it.start, it.start + site.call.method.length) }
            is MemberNameSite.OfAnnotationMember -> return annotationMember(site)
        }
        return window?.let { occurrences.singleOrNull { name -> name in it } }
    }

    private fun annotationMember(site: MemberNameSite.OfAnnotationMember): NameSpan? {
        val start = ranges.range(site.annotation)?.let(::span)?.start ?: return null
        val end = ranges.range(site.value)?.let(::span)?.start ?: return null
        return occurrences.lastOrNull { it in NameSpan(start, end) }
            ?.takeIf { source.text.substring(it.end, end).trim() == "=" }
    }

    private fun span(range: Range) = NameSpan(source.offsetOf(range.start), source.offsetOf(range.end))

    private operator fun NameSpan.contains(name: NameSpan): Boolean = start <= name.start && name.end <= end
}
