// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParserDiagnostic
import com.github.albertocavalcante.nativeapi.ParserPosition
import com.github.albertocavalcante.nativeapi.ParserRange
import com.github.albertocavalcante.nativeapi.ParserSeverity
import groovy.transform.AnnotationCollector
import groovy.transform.AnnotationCollectorMode
import groovy.transform.Undefined
import org.codehaus.groovy.ast.AnnotatedNode
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.decompiled.AsmDecompiler
import org.codehaus.groovy.ast.decompiled.AsmReferenceResolver
import org.codehaus.groovy.ast.decompiled.ClassStub
import org.codehaus.groovy.ast.decompiled.DecompiledClassNode
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.control.ClassNodeResolver
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.transform.AnnotationCollectorTransform
import java.io.IOException
import java.lang.annotation.AnnotationFormatError

/**
 * Applies the analysis policy to classes the compiler resolves from the class path.
 *
 * The policy for sources ([com.github.albertocavalcante.groovyparser.api.AnalysisCompilerPolicy]) runs as a compile
 * customizer, so it only ever sees classes being compiled. A class that arrives precompiled reaches the compiler
 * through this resolver instead, and is replaced here by an [AnalysisClassNode]. The rule for it is stricter than the
 * source policy's, which keeps a workspace collector's own annotations: a precompiled collector either is one the
 * server itself ships, and is declared as the server's copy declares it, or is not expanded at all.
 *
 * Every class node handed to the compiler is either the server's own class or built here from a class file; any
 * other node is rebuilt from its class file or, when that is not possible, left unresolved.
 */
internal open class AnalysisClassNodeResolver : ClassNodeResolver() {
    override fun findClassNode(name: String, compilationUnit: CompilationUnit): LookupResult? {
        val found = super.findClassNode(name, compilationUnit) ?: return null
        // A source to compile: the source policy applies to it.
        if (!found.isClassNode) return found
        val node = found.classNode
        if (node is AnalysisClassNode || isServerClass(node)) return found
        // Build the policy's node from the class file (for a class the compiler just decompiled, a cache lookup).
        // A class that cannot be read here is left unresolved: handing back the unrestricted node would skip
        // the policy.
        val stub = readStub(name, compilationUnit) ?: return null
        val policyNode = AnalysisClassNode(stub, AsmReferenceResolver(this, compilationUnit))
        return if (policyNode.name == name) LookupResult(null, policyNode) else null
    }

    /** A node of a class the server itself loaded, such as `Object`: its annotations are the server's own. */
    private fun isServerClass(node: ClassNode): Boolean {
        if (node is DecompiledClassNode || !node.isResolved) return false
        val type = node.typeClass
        return type.isPrimitive || serverClass(type.name) === type
    }

    @Suppress("TooGenericExceptionCaught") // ASM reports a truncated or malformed class file as an index error.
    private fun readStub(name: String, compilationUnit: CompilationUnit): ClassStub? = try {
        compilationUnit.classLoader.getResource(name.replace('.', '/') + ".class")?.let(AsmDecompiler::parseClass)
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    companion object {
        /** Installs the policy's resolver on [unit]. */
        fun install(unit: CompilationUnit) {
            unit.classNodeResolver = AnalysisClassNodeResolver()
        }
    }
}

/** The class [name] as the server's own class loader has it, without initialising it, or null. */
private fun serverClass(name: String): Class<*>? = try {
    Class.forName(name, false, AnalysisClassNode::class.java.classLoader)
} catch (_: ClassNotFoundException) {
    null
} catch (_: LinkageError) {
    null
}

/** Diagnostic code of the notice for a project-jar annotation collector that analysis does not expand. */
internal const val PROJECT_COLLECTOR_NOT_EXPANDED = "project-collector-not-expanded"

/** A use, in one source, of a precompiled collector that analysis did not expand. */
internal data class UnexpandedCollectorUse(val collector: String, val range: ParserRange)

/** The uses of unexpanded collectors in [source], in source order, recorded while it was compiled. */
internal fun unexpandedCollectorUses(source: SourceUnit): List<UnexpandedCollectorUse> {
    val uses = source.ast?.getNodeMetaData<Set<UnexpandedCollectorUse>>(UnexpandedCollectorUse::class.java)
    return uses.orEmpty().sortedWith(compareBy({ it.range.start.line }, { it.range.start.character }))
}

/**
 * Not an error in the user's code: expanding a collector from a project jar means running that jar's code, which the
 * server never does. The annotations it stands for are missing from the analysed class, so the notice says so;
 * staying silent would make the result look complete.
 */
internal fun projectCollectorNotice(use: UnexpandedCollectorUse): ParserDiagnostic = ParserDiagnostic(
    range = use.range,
    severity = ParserSeverity.INFORMATION,
    message = "Annotation collector ${use.collector} comes from the project classpath and is not expanded during " +
        "analysis; the annotations it stands for are not applied",
    source = "groovy-parser",
    code = PROJECT_COLLECTOR_NOT_EXPANDED,
)

/**
 * A class read from a class file, with the analysis policy applied to its `@AnnotationCollector` declaration.
 *
 * Every member of that declaration makes the compiler act on the collector's behalf. `value` lists annotations it
 * adds to each use, whatever they are (`@ASTTest` included, after the source policy has stripped it); `processor`
 * names a class it loads and constructs; `serializeClass` names a class it loads and whose static `value()` it
 * invokes, and without it the collector class itself; `mode` is evaluated, which for anything but a constant means
 * generating a class and running it. Read from a project jar, every one of them is the jar's choice.
 *
 * So none of them is read from the class file. A collector the server's own Groovy ships is declared exactly as the
 * server's copy of it is declared, read by reflection, and keeps expanding as it does in a plain compile. Any other
 * collector gets a processor of the server's that expands it to nothing and records the use, which becomes a notice
 * on the file ([UnexpandedCollectorTransform]).
 */
internal class AnalysisClassNode(
    stub: ClassStub,
    references: AsmReferenceResolver,
) : DecompiledClassNode(stub, references) {
    override fun getAnnotations(): MutableList<AnnotationNode> = super.getAnnotations().also(::applyCollectorPolicy)

    override fun getAnnotations(type: ClassNode): MutableList<AnnotationNode> =
        super.getAnnotations(type).also(::applyCollectorPolicy)

    private fun applyCollectorPolicy(annotations: List<AnnotationNode>) {
        for (annotation in annotations) {
            val isCollector = annotation.classNode.name == COLLECTOR
            if (isCollector && annotation.getNodeMetaData<Any>(AnalysisClassNode::class.java) == null) {
                annotation.setNodeMetaData(AnalysisClassNode::class.java, true)
                annotation.members.clear()
                val server = serverCollector(name)
                if (server == null) {
                    doNotExpand(annotation)
                } else {
                    declareAsServer(annotation, server)
                }
            }
        }
    }

    private fun declareAsServer(annotation: AnnotationNode, declaration: ServerCollectorDeclaration) {
        val collected = declaration.collected.mapTo(ArrayList<Expression>()) { ClassExpression(ClassHelper.make(it)) }
        if (collected.isNotEmpty()) annotation.setMember(VALUE, ListExpression(collected))
        // The default processor is the one the compiler constructs itself when the member is absent.
        if (declaration.processor != DEFAULT_PROCESSOR) {
            annotation.setMember(PROCESSOR, ConstantExpression(declaration.processor))
        }
        // The enum constant itself: any other expression is evaluated by generating a class and running it.
        annotation.setMember(MODE, ConstantExpression(declaration.mode))
        annotation.setMember(DATA_CLASS, ClassExpression(ClassHelper.make(declaration.dataClass)))
    }

    private fun doNotExpand(annotation: AnnotationNode) {
        annotation.setMember(PROCESSOR, ConstantExpression(UnexpandedCollectorTransform::class.java.name))
        // Not consulted by that processor; set so that nothing falls back to the collector class itself.
        annotation.setMember(DATA_CLASS, ClassExpression(ClassHelper.make(NoCollectorData::class.java)))
    }

    /** The declaration of the collector [name] as the server's own Groovy ships it, or null for any other. */
    private fun serverCollector(name: String): ServerCollectorDeclaration? {
        if (GROOVY_PACKAGES.none(name::startsWith)) return null
        val collector = serverClass(name) ?: return null
        val declaration = try {
            collector.getAnnotation(AnnotationCollector::class.java)
        } catch (_: AnnotationFormatError) {
            null
        }
        return declaration?.let { ServerCollectorDeclaration.read(collector, it) }
    }

    private companion object {
        val COLLECTOR: String = AnnotationCollector::class.java.name
        val DEFAULT_PROCESSOR: String = AnnotationCollectorTransform::class.java.name
        const val VALUE = "value"
        const val PROCESSOR = "processor"
        const val MODE = "mode"
        const val DATA_CLASS = "serializeClass"
        val GROOVY_PACKAGES = listOf("groovy.", "org.codehaus.groovy.", "org.apache.groovy.")
    }
}

/** The four members of a server collector's declaration, read once, so that a missing class surfaces in [read]. */
internal class ServerCollectorDeclaration private constructor(
    val collected: List<Class<*>>,
    val processor: String,
    val mode: AnnotationCollectorMode,
    val dataClass: Class<*>,
) {
    companion object {
        /**
         * [declaration] of [collector], or null when one of its members names a class the server cannot load. The JDK
         * reports that only when the member is read, as `TypeNotPresentException`; such a collector is then treated
         * like any other the server does not ship, and is not expanded.
         */
        fun read(collector: Class<*>, declaration: AnnotationCollector): ServerCollectorDeclaration? = try {
            val data = declaration.serializeClass.java
            ServerCollectorDeclaration(
                collected = declaration.value.map { it.java },
                processor = declaration.processor,
                mode = declaration.mode,
                // Without its own data class a collector is its own; the server's copy then, never the project's.
                dataClass = if (data == Undefined.CLASS::class.java) collector else data,
            )
        } catch (_: TypeNotPresentException) {
            null
        }
    }
}

/**
 * The processor of a precompiled collector that analysis does not expand. It adds no annotation, so it reports no
 * unmapped member either, and records the use on its source for the notice.
 *
 * The compiler constructs it from its name through the transform loader, which sees only the server's classes.
 */
internal class UnexpandedCollectorTransform : AnnotationCollectorTransform() {
    override fun visit(
        collector: AnnotationNode,
        aliasAnnotationUsage: AnnotationNode,
        aliasAnnotated: AnnotatedNode,
        source: SourceUnit,
    ): List<AnnotationNode> {
        val module = source.ast ?: return emptyList()
        val key = UnexpandedCollectorUse::class.java
        val uses = module.getNodeMetaData<MutableSet<UnexpandedCollectorUse>>(key) ?: LinkedHashSet()
        module.putNodeMetaData(key, uses)
        uses.add(UnexpandedCollectorUse(aliasAnnotationUsage.classNode.name, rangeOf(aliasAnnotationUsage)))
        return emptyList()
    }

    /** The compiler's 1-based line and column, 0-based; the start of the file when the use has no position. */
    private fun rangeOf(node: AnnotationNode): ParserRange {
        if (node.lineNumber < 1 || node.columnNumber < 1) return ParserRange.point(0, 0)
        val start = ParserPosition(node.lineNumber - 1, node.columnNumber - 1)
        val end = ParserPosition(node.lastLineNumber - 1, node.lastColumnNumber - 1)
        val ordered = end.line > start.line || (end.line == start.line && end.character >= start.character)
        return ParserRange(start, if (ordered) end else start)
    }
}

/** The data of a collector that analysis does not expand: it collects nothing. The compiler calls [value]. */
internal object NoCollectorData {
    @JvmStatic
    fun value(): Array<Array<Any?>> = emptyArray()
}
