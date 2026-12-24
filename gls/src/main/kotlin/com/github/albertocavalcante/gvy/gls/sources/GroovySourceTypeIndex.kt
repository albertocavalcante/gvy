package com.github.albertocavalcante.gvy.gls.sources

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.groovyparser.annotations.CompilerSourceRanges
import com.github.albertocavalcante.groovyparser.annotations.sourceTypeDeclarationName
import com.github.albertocavalcante.groovyparser.ast.isScriptSafe
import com.github.albertocavalcante.gvy.gls.utils.skipSourceTrivia
import com.github.albertocavalcante.gvy.gls.utils.sourceIdentifierEnd
import com.github.albertocavalcante.nativeapi.AnnotationCoverage
import com.github.albertocavalcante.nativeapi.AnnotationReferenceKind
import com.github.albertocavalcante.nativeapi.ParseMode
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import com.github.albertocavalcante.nativeapi.ParserRange
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassCodeVisitorSupport
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ConstructorNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.GenericsType
import org.codehaus.groovy.ast.ImportNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.ArrayExpression
import org.codehaus.groovy.ast.expr.CastExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ClosureExpression
import org.codehaus.groovy.ast.expr.ConstructorCallExpression
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.MethodCallExpression
import org.codehaus.groovy.ast.expr.TupleExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.CatchStatement
import org.codehaus.groovy.ast.stmt.ForStatement
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.ResolveVisitor
import org.codehaus.groovy.control.SourceUnit
import org.eclipse.lsp4j.Position
import java.net.URI
import java.util.Collections
import java.util.IdentityHashMap

/** Detached, syntax-only type links for managed Groovy source. Dynamic member inference is deliberately absent. */
internal class GroovySourceTypeIndex private constructor(private val byLine: Map<Int, List<SourceTypeReference>>) :
    SourceTypeIndex {

    override fun at(position: Position): SourceTypeReference? {
        if (position.line < 0 || position.character < 0) return null
        return byLine[position.line].orEmpty().filter { it.range.contains(position) }
            .minWithOrNull(compareBy<SourceTypeReference> { it.range.endLine - it.range.startLine }
                .thenBy { it.range.endCharacter - it.range.startCharacter })
    }

    companion object {
        private const val MAX_CONTENT_CHARACTERS = 1024 * 1024
        private const val MAX_REFERENCES = 16_384
        private const val MAX_CANDIDATES = 128
        private val SOURCE_URI = URI.create("file:///__gvy_source__/Library.groovy")

        fun build(content: String, checkCancelled: () -> Unit = {}): GroovySourceTypeIndex {
            checkCancelled()
            if (content.length > MAX_CONTENT_CHARACTERS) return GroovySourceTypeIndex(emptyMap())
            val parsed = GroovyParserFacade().parse(
                ParseRequest(
                    SOURCE_URI, content, compilePhase = Phases.CONVERSION, parseMode = ParseMode.MINIMAL,
                    checkCancelled = checkCancelled,
                ),
            )
            // The request owns this loader; the index retains no compiler or loader objects.
            return parsed.compilationUnit.classLoader.use {
                if (parsed.isSuccessful && parsed.ast != null) Builder(content, parsed, checkCancelled).build()
                else GroovySourceTypeIndex(emptyMap())
            }
        }
    }

    @Suppress("TooManyFunctions") // One callback per Groovy source type position, with binding deferred until the walk ends.
    private class Builder(
        private val content: String,
        private val parsed: ParseResult,
        private val checkCancelled: () -> Unit,
    ) : ClassCodeVisitorSupport() {
        private val module = checkNotNull(parsed.ast)
        private val ranges = CompilerSourceRanges(content)
        private val packageName = module.packageName.orEmpty().removeSuffix(".")
        private val imports = module.imports.groupBy { it.alias }.mapValues { (_, nodes) -> nodes.map { it.className }.distinct() }
        private val staticImports = module.staticImports.mapValues { (_, node) -> "${node.className}.${node.fieldName}" }
        private val stars = (module.starImports.mapNotNull { it.packageName?.removeSuffix(".") } +
            module.staticStarImports.values.mapNotNull { it.className }).distinct()
        private val typeVariables = hashSetOf<String>()
        private val values = hashSetOf<String>()
        private val classes = identitySet<ClassNode>()
        private val types = identitySet<ClassNode>()
        private val declarations = linkedMapOf<String, Declaration>()
        private val classNodes = mutableMapOf<String, ClassNode>()
        private val pending = linkedMapOf<SourceSpan, Pending>()
        private val direct = linkedMapOf<SourceSpan, SourceTypeReference>()
        private var scope: ClassNode? = null
        private var hasLocalClasses = false

        override fun getSourceUnit(): SourceUnit = parsed.sourceUnit

        fun build(): GroovySourceTypeIndex {
            (module.imports + module.staticImports.values + module.staticStarImports.values).forEach(::importReference)
            module.classes.forEach(::visitClass)
            module.statementBlock?.visit(this)
            module.methods.forEach(::visitMethod)
            parsed.sourceAnnotations.references.forEach { reference ->
                val kind = if (reference.kind == AnnotationReferenceKind.HEAD) Kind.ANNOTATION else Kind.ARGUMENT
                if (kind == Kind.ARGUMENT && parsed.sourceAnnotations.coverage != AnnotationCoverage.Complete) return@forEach
                reference.nameSegments.forEach { segment ->
                    val span = segment.toSpan()
                    val enclosing = reference.enclosingBinaryName?.let(classNodes::get)
                    put(Pending(reference.spelling, span, kind, enclosing))
                }
            }
            val references = direct.values + pending.values.mapNotNull(::bind)
            val grouped = linkedMapOf<Int, MutableList<SourceTypeReference>>()
            references.forEach { reference ->
                for (line in reference.range.startLine..reference.range.endLine) {
                    grouped.getOrPut(line, ::mutableListOf).add(reference)
                }
            }
            val immutable = grouped.mapValues { (_, entries) -> Collections.unmodifiableList(entries.toList()) }
            return GroovySourceTypeIndex(Collections.unmodifiableMap(immutable))
        }

        private fun bind(reference: Pending): SourceTypeReference? {
            checkCancelled()
            val first = reference.spelling.substringBefore('.')
            if (first in typeVariables) return null
            if (reference.kind == Kind.ARGUMENT) {
                // Only an imported class prefix with no competing value namespace is safe in an expression.
                if (first !in imports || first in values || first in staticImports || module.staticStarImports.isNotEmpty()) return null
                if (hasHierarchy(reference.scope) || hasLocalClasses) return null
            }
            val explicit = exposed(reference.spelling)
            if (reference.kind == Kind.ANNOTATION && explicit != null) {
                return SourceTypeReference(reference.range, explicit)
            }
            local(reference)?.let { return SourceTypeReference(reference.range, emptyList(), it) }
            if (hasLocalClasses || hasHierarchy(reference.scope)) return null
            if (explicit != null) return SourceTypeReference(reference.range, explicit)
            val spelling = reference.spelling
            val samePackage = qualify(spelling)
            val candidates = buildList {
                add(if (spelling.contains('.')) listOf(spelling, samePackage).distinct() else listOf(samePackage))
                if (stars.size <= MAX_CANDIDATES) add(stars.map { "$it.$spelling" })
                else return null
                val defaults = ResolveVisitor.DEFAULT_IMPORTS.map { it + spelling }.toMutableList()
                if (spelling == "BigInteger" || spelling == "BigDecimal") defaults.add("java.math.$spelling")
                add(defaults.distinct())
            }.filter(List<String>::isNotEmpty)
            return SourceTypeReference(reference.range, candidates)
        }

        /** Longest explicit alias prefix follows Groovy's imported/nested-type spelling rules. */
        private fun exposed(spelling: String): List<List<String>>? {
            var prefix = spelling
            while (prefix.isNotEmpty()) {
                val imported = imports[prefix] ?: staticImports[prefix]?.let(::listOf)
                if (imported != null) {
                    val matches = imported.map { it + spelling.removePrefix(prefix) }.distinct()
                    return if (matches.size == 1) listOf(matches) else emptyList()
                }
                val dot = prefix.lastIndexOf('.')
                if (dot < 0) break
                prefix = prefix.substring(0, dot)
            }
            return null
        }

        private fun local(reference: Pending): SourceDefinition? {
            val owners = generateSequence(reference.scope) { it.outerClass }.map { sourceName(it) }.toList()
            val candidates = owners.map { "$it.${reference.spelling}" } +
                listOf(qualify(reference.spelling), reference.spelling)
            return candidates.firstNotNullOfOrNull { declarations[it]?.definition }
        }

        private fun hasHierarchy(node: ClassNode?): Boolean = generateSequence(node) { it.outerClass }.any { owner ->
            owner.interfaces.any { ranges.range(it) != null } ||
                owner.unresolvedSuperClass?.let { it.name != "java.lang.Object" && it.name != "Object" && ranges.range(it) != null } == true
        }

        private fun qualify(name: String): String = if (packageName.isEmpty()) name else "$packageName.$name"

        private fun sourceName(node: ClassNode): String = node.outerClass?.let { outer ->
            sourceName(outer) + "." + node.name.removePrefix(outer.name + '$')
        } ?: node.name

        private fun importReference(node: ImportNode) {
            val type = node.type ?: return
            val range = ranges.range(type) ?: return
            val name = node.className ?: return
            val pieces = typeName(range, name) ?: return
            pieces.second.forEach { piece ->
                val span = piece.toSpan()
                if (direct.size + pending.size < MAX_REFERENCES) {
                    direct[span] = SourceTypeReference(span, listOf(listOf(name)))
                }
            }
            if (!node.isStatic) importAlias(node, range, name)
        }

        private fun importAlias(node: ImportNode, typeRange: ParserRange, binaryName: String) {
            val alias = node.alias ?: return
            val declaration = ranges.range(node) ?: return
            val limit = ranges.offset(declaration.end)
            val keyword = skipSourceTrivia(content, ranges.offset(typeRange.end), limit)
            val keywordEnd = sourceIdentifierEnd(content, keyword, limit) ?: return
            if (content.substring(keyword, keywordEnd) != "as") return
            val start = skipSourceTrivia(content, keywordEnd, limit)
            val end = sourceIdentifierEnd(content, start, limit) ?: return
            if (content.substring(start, end) != alias || direct.size + pending.size >= MAX_REFERENCES) return
            val span = ParserRange(ranges.positionAt(start), ranges.positionAt(end)).toSpan()
            direct[span] = SourceTypeReference(span, listOf(listOf(binaryName)))
        }

        override fun visitClass(node: ClassNode) {
            checkCancelled()
            if (!classes.add(node)) return
            classNodes[node.name] = node
            if (node.enclosingMethod != null) hasLocalClasses = true
            val previous = scope
            scope = node
            try {
                if (!node.isScriptSafe()) {
                    val declarationRange = ranges.range(node)
                    val nameRange = declarationRange?.let { sourceTypeDeclarationName(node, content, ranges, it) }
                    if (declarationRange != null && nameRange != null) {
                        declarations[sourceName(node)] = Declaration(SourceDefinition(declarationRange.toSpan(), nameRange.toSpan()))
                    }
                }
                node.genericsTypes?.forEach { typeVariables.add(it.name) }
                generic(node.genericsTypes, node)
                type(node.unresolvedSuperClass, node)
                node.interfaces.forEach { type(it, node) }
                super.visitClass(node)
                node.innerClasses.forEachRemaining(::visitClass)
            } finally {
                scope = previous
            }
        }

        override fun visitMethod(node: MethodNode) {
            signature(node)
            super.visitMethod(node)
        }

        override fun visitConstructor(node: ConstructorNode) {
            signature(node)
            super.visitConstructor(node)
        }

        private fun signature(node: MethodNode) {
            node.genericsTypes?.forEach { typeVariables.add(it.name) }
            generic(node.genericsTypes, node)
            type(node.returnType, node)
            node.parameters.forEach(::parameter)
            node.exceptions?.forEach { type(it, node) }
        }

        private fun parameter(node: Parameter) {
            values.add(node.name)
            type(node.type, node)
        }

        override fun visitField(node: FieldNode) {
            values.add(node.name)
            type(node.type, node)
            super.visitField(node)
        }

        override fun visitProperty(node: PropertyNode) {
            values.add(node.name)
            type(node.type, node)
            super.visitProperty(node)
        }

        override fun visitDeclarationExpression(expression: DeclarationExpression) {
            when (val left = expression.leftExpression) {
                is VariableExpression -> values.add(left.name)
                is TupleExpression -> left.expressions.filterIsInstance<VariableExpression>().forEach { values.add(it.name) }
            }
            type(expression.leftExpression.type, expression)
            super.visitDeclarationExpression(expression)
        }

        override fun visitClosureExpression(expression: ClosureExpression) {
            expression.parameters?.forEach(::parameter)
            super.visitClosureExpression(expression)
        }

        override fun visitCatchStatement(statement: CatchStatement) {
            parameter(statement.variable)
            super.visitCatchStatement(statement)
        }

        override fun visitForLoop(statement: ForStatement) {
            parameter(statement.variable)
            super.visitForLoop(statement)
        }

        override fun visitClassExpression(expression: ClassExpression) {
            type(expression.type, expression)
            super.visitClassExpression(expression)
        }

        override fun visitConstructorCallExpression(call: ConstructorCallExpression) {
            type(call.type, call)
            super.visitConstructorCallExpression(call)
        }

        override fun visitCastExpression(expression: CastExpression) {
            type(expression.type, expression)
            super.visitCastExpression(expression)
        }

        override fun visitArrayExpression(expression: ArrayExpression) {
            type(expression.elementType, expression)
            super.visitArrayExpression(expression)
        }

        override fun visitMethodCallExpression(call: MethodCallExpression) {
            generic(call.genericsTypes, call)
            super.visitMethodCallExpression(call)
        }

        private fun generic(generics: Array<GenericsType>?, owner: ASTNode) {
            generics?.forEach { generic ->
                if (generic.isPlaceholder) typeVariables.add(generic.name)
                type(generic.type, owner)
                generic.upperBounds?.forEach { type(it, owner) }
                type(generic.lowerBound, owner)
            }
        }

        private fun type(node: ClassNode?, owner: ASTNode) {
            checkCancelled()
            if (node == null || !types.add(node)) return
            val range = ranges.range(node)
            val ownerRange = ranges.range(owner)
            if (range != null && ownerRange != null && ownerRange.toSpan().contains(range.toSpan())) {
                typeName(range, node.unresolvedName.removeSuffix("[]"))?.let { (spelling, pieces) ->
                    if (spelling !in NON_TYPES) pieces.forEach { put(Pending(spelling, it.toSpan(), Kind.TYPE, scope)) }
                }
            }
            if (node.isArray) type(node.componentType, owner)
            generic(node.genericsTypes, owner)
        }

        private fun typeName(range: ParserRange, expected: String): Pair<String, List<ParserRange>>? {
            val limit = ranges.offset(range.end)
            var start = skipSourceTrivia(content, ranges.offset(range.start), limit)
            var end = sourceIdentifierEnd(content, start, limit) ?: return null
            val names = mutableListOf(content.substring(start, end))
            val pieces = mutableListOf(ParserRange(ranges.positionAt(start), ranges.positionAt(end)))
            while (true) {
                val dot = skipSourceTrivia(content, end, limit)
                if (dot >= limit || content[dot] != '.') break
                start = skipSourceTrivia(content, dot + 1, limit)
                end = sourceIdentifierEnd(content, start, limit) ?: return null
                names.add(content.substring(start, end))
                pieces.add(ParserRange(ranges.positionAt(start), ranges.positionAt(end)))
            }
            val spelling = names.joinToString(".")
            if (spelling != expected && spelling != expected.substringAfterLast('.')) return null
            return spelling to pieces
        }

        private fun put(reference: Pending) {
            if (pending.size + direct.size < MAX_REFERENCES) pending.putIfAbsent(reference.range, reference)
        }

        private enum class Kind { TYPE, ANNOTATION, ARGUMENT }
        private data class Pending(val spelling: String, val range: SourceSpan, val kind: Kind, val scope: ClassNode?)
        private data class Declaration(val definition: SourceDefinition)
    }
}

private fun ParserRange.toSpan(): SourceSpan = SourceSpan(start.line, start.character, end.line, end.character)

private fun SourceSpan.contains(position: Position): Boolean =
    (position.line > startLine || position.line == startLine && position.character >= startCharacter) &&
        (position.line < endLine || position.line == endLine && position.character < endCharacter)

private fun <T> identitySet(): MutableSet<T> = Collections.newSetFromMap(IdentityHashMap<T, Boolean>())

private val NON_TYPES = setOf("def", "var", "void", "boolean", "byte", "short", "int", "long", "float", "double", "char")
