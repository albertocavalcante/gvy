// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.nativeapi.ParserDiagnostic
import com.github.albertocavalcante.nativeapi.ParserRange
import com.github.albertocavalcante.nativeapi.ParserSeverity
import groovy.lang.GroovyClassLoader
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.classgen.GeneratorContext
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilePhase
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.transform.ASTTestTransformation
import org.codehaus.groovy.transform.ASTTransformation
import org.codehaus.groovy.transform.StaticTypesTransformation
import org.codehaus.groovy.transform.stc.GroovyTypeCheckingExtensionSupport
import org.codehaus.groovy.transform.stc.StaticTypeCheckingVisitor
import org.codehaus.groovy.transform.stc.TypeCheckingExtension
import java.lang.reflect.Modifier

/** Diagnostic code of the notice for a local AST transform that analysis refused to run. */
internal const val PROJECT_TRANSFORM_REFUSED = "project-transform-refused"

/**
 * A use, in one source, of an annotation whose local transform or type-checking extension analysis refused.
 * [transform] says which, as the notice names it.
 */
internal data class RefusedTransformUse(val annotation: String, val transform: String, val range: ParserRange)

/** The refused transform uses in [source], in source order, recorded while it was compiled. */
internal fun refusedTransformUses(source: SourceUnit): List<RefusedTransformUse> {
    val uses = source.ast?.getNodeMetaData<Set<RefusedTransformUse>>(RefusedTransformUse::class.java)
    return uses.orEmpty().sortedWith(compareBy({ it.range.start.line }, { it.range.start.character }))
}

/**
 * Not an error in the user's code: the annotation asks the compiler to run a transform that analysis does not run.
 * Whatever the transform would have added or checked is missing from the analysed class, so the notice says so;
 * staying silent would make the result look complete.
 */
internal fun refusedTransformNotice(use: RefusedTransformUse): ParserDiagnostic = ParserDiagnostic(
    range = use.range,
    severity = ParserSeverity.INFORMATION,
    message = "${use.transform} (declared by ${use.annotation}) is not run during analysis; what it " +
        "would add or check is not applied",
    source = "groovy-parser",
    code = PROJECT_TRANSFORM_REFUSED,
)

/**
 * A compilation unit that applies the analysis policy to local AST transforms.
 *
 * The compiler decides which local transforms to run from the `@GroovyASTTransformationClass` declaration of each
 * annotation used in a source. For an annotation read from a class file that declaration is the project's choice,
 * and the transform it names runs inside the server. So the transforms the compiler collected for a class are
 * screened before any operation can run them ([AnalysisTransformPolicy]).
 *
 * The compiler offers no place between collecting the transforms and running the first of them, and both happen in
 * operations it registers itself. The screening is therefore queued in front of every operation that can run
 * transforms, from `SEMANTIC_ANALYSIS` on, the phase in which they are first collected:
 *
 * - every per-class operation, which covers the compiler's own transform operation of each phase and transforms
 *   that one transform schedules for a later phase;
 * - every operation a transform adds to the running phase. That is how the transforms of a class created during
 *   the phase are run, such as the helper class of a trait, which gets the trait's annotations.
 */
internal class AnalysisCompilationUnit(
    configuration: CompilerConfiguration,
    loader: GroovyClassLoader,
    transformLoader: GroovyClassLoader,
) : CompilationUnit(configuration, null, loader, transformLoader) {
    // Called by the superclass constructor, so it must not touch any state of this class.
    override fun addPhaseOperation(op: IPrimaryClassNodeOperation, phase: Int) {
        if (phase >= Phases.SEMANTIC_ANALYSIS) super.addPhaseOperation(TransformScreening, phase)
        super.addPhaseOperation(op, phase)
    }

    override fun addFirstPhaseOperation(op: IPrimaryClassNodeOperation, phase: Int) {
        super.addFirstPhaseOperation(op, phase)
        if (phase >= Phases.SEMANTIC_ANALYSIS) super.addFirstPhaseOperation(TransformScreening, phase)
    }

    override fun addNewPhaseOperation(op: ISourceUnitOperation, phase: Int) {
        if (phase >= Phases.SEMANTIC_ANALYSIS) super.addNewPhaseOperation(SourceTransformScreening, phase)
        super.addNewPhaseOperation(op, phase)
    }

    /**
     * Whether the calling thread is inside this unit's compile: class-file nodes answer the compiler differently
     * from later readers. A unit compiles on one thread, so the state belongs to that thread.
     */
    val compiling: Boolean get() = compilingThread.get() === this

    /** A queued source can still declare more classes than the one that triggered its lookup. */
    val hasQueuedSources: Boolean get() = queuedSources.isNotEmpty()

    override fun compile(throughPhase: Int) = withCompilerPolicy { super.compile(throughPhase) }

    fun withCompilerPolicy(action: () -> Unit) {
        val outer = compilingThread.get()
        compilingThread.set(this)
        try {
            action()
        } finally {
            if (outer == null) compilingThread.remove() else compilingThread.set(outer)
        }
    }

    private companion object {
        /** The unit the current thread is compiling, if any. */
        val compilingThread = ThreadLocal<AnalysisCompilationUnit>()
    }
}

private object TransformScreening : CompilationUnit.IPrimaryClassNodeOperation {
    override fun call(source: SourceUnit?, context: GeneratorContext?, classNode: ClassNode) {
        AnalysisTransformPolicy.screen(classNode, source)
    }
}

/** The screening for every class of a source, including classes added to it while the phase ran. */
private object SourceTransformScreening : CompilationUnit.ISourceUnitOperation {
    override fun call(source: SourceUnit) {
        // A copy: screening only removes transforms, but the list belongs to the module.
        source.ast?.classes?.toList()?.forEach { AnalysisTransformPolicy.screen(it, source) }
    }
}

/**
 * Which local AST transforms analysis runs.
 *
 * - `ASTTestTransformation` never runs, whichever annotation names it: it compiles a closure taken from the source
 *   and runs it inside the compiler.
 * - A transform named by an annotation read from a class file runs only when it is one of Groovy's own, as the
 *   server ships it. That keeps Groovy's annotations working when Groovy itself is on the project class path, where
 *   they are read from the project's jar like any other class.
 * - An annotation that is the server's own class may name any transform the server ships.
 * - A type-checking extension (`@TypeChecked(extensions = ...)`, `@CompileStatic(extensions = ...)`) runs only when
 *   it is a class of Groovy's own that the server ships. Any other name is taken off the annotation: the type
 *   checker would look it up as a script on the class path of the analysed source, compile it and run it.
 *
 * Transform classes are only ever loaded from the server (the transform loader does not see the project), so this
 * decides which of the server's classes a project can make it run, not whether project classes run as transforms.
 */
internal object AnalysisTransformPolicy {
    private val GROOVY_PACKAGES = listOf("groovy.", "org.codehaus.groovy.", "org.apache.groovy.")

    /** Removes the transforms of [classNode] that analysis does not run and records each on its source. */
    fun screen(classNode: ClassNode, source: SourceUnit?) {
        for (phase in CompilePhase.values()) {
            val transforms = classNode.getTransforms(phase)
            if (transforms.isNullOrEmpty()) continue
            val entries = transforms.entries.iterator()
            while (entries.hasNext()) {
                val (transform, nodes) = entries.next()
                val refused = nodes.filter { refuses(transform, it) }
                screenExtensions(transform, nodes - refused.toSet(), source)
                if (refused.isEmpty()) continue
                nodes.removeAll(refused.toSet())
                if (nodes.isEmpty()) entries.remove()
                refused.forEach { record(transform, it, source) }
            }
        }
    }

    private fun refuses(transform: Class<out ASTTransformation>, declaredAt: ASTNode): Boolean {
        if (ASTTestTransformation::class.java.isAssignableFrom(transform)) return true
        val annotation = (declaredAt as? AnnotationNode)?.classNode ?: return false
        return !isGroovyTransform(transform) && !isServerClass(annotation.redirect())
    }

    private fun screenExtensions(transform: Class<*>, declaredAt: Collection<ASTNode>, source: SourceUnit?) {
        if (!StaticTypesTransformation::class.java.isAssignableFrom(transform)) return
        declaredAt.filterIsInstance<AnnotationNode>().forEach { screenExtensions(it, source) }
    }

    private fun screenExtensions(annotation: AnnotationNode, source: SourceUnit?) {
        val declared = extensionNames(annotation.getMember(EXTENSIONS))
        val refused = declared.filterNot { isGroovyExtension(it.value) }
        if (refused.isEmpty()) return
        val kept = declared - refused.toSet()
        if (kept.isEmpty()) {
            annotation.members.remove(EXTENSIONS)
        } else {
            annotation.setMember(EXTENSIONS, ListExpression(kept.toMutableList<Expression>()))
        }
        refused.forEach { record("Type-checking extension '${it.value}'", annotation, source) }
    }

    /** The constants the transform reads as extension names; it ignores any other expression. */
    private fun extensionNames(member: Expression?): List<ConstantExpression> = when (member) {
        is ConstantExpression -> listOf(member)
        is ListExpression -> member.expressions.flatMap(::extensionNames)
        else -> emptyList()
    }

    /**
     * A concrete class of Groovy's own, in the server, with the constructor the type checker calls for an extension
     * of its kind. For any other name the type checker goes on to look for a script named [name].
     */
    private fun isGroovyExtension(name: Any?): Boolean {
        if (name !is String || GROOVY_PACKAGES.none(name::startsWith)) return false
        val type = serverClass(name) ?: return false
        if (Modifier.isAbstract(type.modifiers)) return false
        return try {
            when {
                GroovyTypeCheckingExtensionSupport.TypeCheckingDSL::class.java.isAssignableFrom(type) ->
                    type.getDeclaredConstructor()
                TypeCheckingExtension::class.java.isAssignableFrom(type) ->
                    type.getDeclaredConstructor(StaticTypeCheckingVisitor::class.java)
                else -> return false
            }
            true
        } catch (_: NoSuchMethodException) {
            false
        } catch (_: LinkageError) {
            false
        }
    }

    /** One of Groovy's own transforms, as the server's class loader has it. */
    private fun isGroovyTransform(transform: Class<*>): Boolean =
        GROOVY_PACKAGES.any(transform.name::startsWith) && serverClass(transform.name) === transform

    private fun record(transform: Class<*>, declaredAt: ASTNode, source: SourceUnit?) =
        record("Transform ${transform.name}", declaredAt, source)

    private fun record(transform: String, declaredAt: ASTNode, source: SourceUnit?) {
        val module = source?.ast ?: return
        val key = RefusedTransformUse::class.java
        val uses = module.getNodeMetaData<MutableSet<RefusedTransformUse>>(key) ?: LinkedHashSet()
        module.putNodeMetaData(key, uses)
        val annotation = (declaredAt as? AnnotationNode)?.classNode?.name ?: "the compiler"
        uses.add(RefusedTransformUse(annotation, transform, sourceRange(declaredAt)))
    }

    private const val EXTENSIONS = "extensions"
}
