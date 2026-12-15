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
import groovyjarjarasm.asm.ClassReader
import groovyjarjarasm.asm.ClassVisitor
import groovyjarjarasm.asm.ClassWriter
import groovyjarjarasm.asm.Opcodes
import groovyjarjarasm.asm.Type
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotatedNode
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.InnerClassNode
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
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.transform.AnnotationCollectorTransform
import org.codehaus.groovy.transform.GroovyASTTransformationClass
import java.io.IOException
import java.lang.annotation.AnnotationFormatError
import java.net.URL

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
        return classFileNode(name, compilationUnit)?.let { LookupResult(null, it) }
    }

    /** The policy's node for the class file of [name] on the unit's class path, or null when it has none. */
    private fun classFileNode(name: String, compilationUnit: CompilationUnit): AnalysisClassNode? {
        val stub = readStub(name, compilationUnit) ?: return null
        // Outside an analysis unit there is no "after the compile": the node then always answers as during one.
        val compiling = (compilationUnit as? AnalysisCompilationUnit)?.let { unit -> { unit.compiling } } ?: { true }
        val references = AsmReferenceResolver(this, compilationUnit)
        val node = AnalysisClassNode(
            stub,
            references,
            compiling,
            readPermitsSubclasses = { permitsSubclasses(name, compilationUnit) },
            classFileNode = { classFileNode(it, compilationUnit) },
        )
        return node.takeIf { it.name == name }
    }

    /** Whether the class file of [name] lists permitted subclasses, which is what makes a Java type sealed. */
    private fun permitsSubclasses(name: String, compilationUnit: CompilationUnit): Boolean {
        var permits = false
        val visitor = object : ClassVisitor(CompilerConfiguration.ASM_API_VERSION) {
            override fun visitPermittedSubclass(permittedSubclass: String?) {
                permits = true
            }
        }
        val skipped = ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES
        readClassFile(name, compilationUnit) { url ->
            url.openStream().use { ClassReader(it).accept(visitor, skipped) }
        }
        return permits
    }

    private fun readStub(name: String, compilationUnit: CompilationUnit): ClassStub? =
        readClassFile(name, compilationUnit, AsmDecompiler::parseClass)

    /** What [read] makes of the class file of [name] on the unit's class path; null without one that can be read. */
    @Suppress("TooGenericExceptionCaught") // ASM reports a truncated or malformed class file as an index error.
    private fun <T> readClassFile(name: String, compilationUnit: CompilationUnit, read: (URL) -> T): T? = try {
        compilationUnit.classLoader.getResource(name.replace('.', '/') + ".class")?.let(read)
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

/** A node of a class the server itself loaded, such as `Object`: its annotations are the server's own. */
internal fun isServerClass(node: ClassNode): Boolean {
    if (node is DecompiledClassNode || !node.isResolved) return false
    val type = node.typeClass
    return type.isPrimitive || serverClass(type.name) === type
}

/** The class [name] as the server's own class loader has it, without initialising it, or null. */
internal fun serverClass(name: String): Class<*>? = try {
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
 *
 * While its unit compiles ([compiling]), the node also never hands the compiler the loaded class. Whatever the
 * compiler does with a loaded project class runs or can run its code: a reflective annotation read makes the JDK
 * build every annotation of the class or member, which initialises the enums their members name, and reading a
 * static field initialises the class. After the compile the node behaves like any other class-file node.
 *
 * - [getTypeClass] answers a class of the server's ([TransformDeclarationClass]). The compiler asks for the class
 *   of every type used as an annotation, to read its `@GroovyASTTransformationClass` declaration reflectively; for
 *   an annotation type the answer carries that declaration, as the class file states it, and nothing else. The
 *   compiler's other uses of the class get the same answer, so during analysis a constant of a project class is
 *   not inlined into an annotation member, a project class is not recognised as a generated closure, and
 *   `@Builder` with `ExternalStrategy` finds no properties in a class-file `forClass` (it introspects the class).
 * - [getInnerClasses] answers the helper classes of a precompiled trait as nodes read from their class files.
 *   `Traits.findHelpers` takes a trait's inner classes for its helpers when it has any, which is the case for a
 *   trait compiled from source, and otherwise loads the helpers and reflects over them. The helpers are looked up
 *   on the class path only ([classFileNode]): a helper a trait does not have must not be looked for in sources.
 * - [isSealed] is answered from the class file's permitted subclasses instead of the loaded class.
 */
@Suppress("LongParameterList") // One class file's node: its two readers and the two questions asked of the unit.
internal class AnalysisClassNode(
    stub: ClassStub,
    references: AsmReferenceResolver,
    private val compiling: () -> Boolean,
    readPermitsSubclasses: () -> Boolean,
    private val classFileNode: (String) -> ClassNode?,
) : DecompiledClassNode(stub, references) {
    private val permitsSubclasses: Boolean by lazy(readPermitsSubclasses)
    private val transformDeclaration: Class<*> by lazy { TransformDeclarationClass.of(declaredTransforms()) }
    private val traitHelpers: List<ClassNode> by lazy(::findTraitHelpers)

    override fun getTypeClass(): Class<*> = if (compiling()) transformDeclaration else super.getTypeClass()

    override fun isSealed(): Boolean = super.isSealed() || permitsSubclasses

    override fun getInnerClasses(): MutableIterator<InnerClassNode> {
        if (!compiling() || traitHelpers.isEmpty()) return super.getInnerClasses()
        // Only Traits.findHelpers and SuperCallTraitTransformer ask a class-file trait for its inner classes, and
        // they read them as plain class nodes, by name; a class-file node is never an InnerClassNode.
        @Suppress("UNCHECKED_CAST")
        return ArrayList(traitHelpers).iterator() as MutableIterator<InnerClassNode>
    }

    /** The transforms this annotation type declares, by name; null when it declares none or is no annotation type. */
    private fun declaredTransforms(): List<String>? {
        if (!isAnnotationDefinition) return null
        val declaration = annotations.firstOrNull { it.classNode.name == TRANSFORM_CLASS } ?: return null
        return TRANSFORM_MEMBERS.flatMap { classNames(declaration.getMember(it)) }
    }

    /** Names in a `value` (strings) or `classes` (types) member; a type missing from the class path has no entry. */
    private fun classNames(member: Expression?): List<String> = when (member) {
        is ListExpression -> member.expressions.flatMap { classNames(it) }
        is ClassExpression -> listOf(member.type.name)
        is ConstantExpression -> listOfNotNull(member.value as? String)
        else -> emptyList()
    }

    /** The helper class, then the field helpers a trait with fields has; empty when this is not a trait. */
    private fun findTraitHelpers(): List<ClassNode> {
        if (!isInterface || annotations.none { it.classNode.name == TRAIT }) return emptyList()
        val helper = classFileNode(name + TRAIT_HELPER) ?: return emptyList()
        return listOf(helper) + TRAIT_FIELD_HELPERS.mapNotNull { classFileNode(name + it) }
    }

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
        val TRANSFORM_CLASS: String = GroovyASTTransformationClass::class.java.name
        val TRANSFORM_MEMBERS = listOf(VALUE, "classes")
        const val TRAIT = "groovy.transform.Trait"

        // The names the compiler itself derives (Traits.helperClassName and its two siblings).
        const val TRAIT_HELPER = "\$Trait\$Helper"
        val TRAIT_FIELD_HELPERS = listOf("\$Trait\$FieldHelper", "\$Trait\$StaticFieldHelper")
    }
}

/**
 * Classes of the server's that stand for a project class while the compiler asks for its loaded class.
 *
 * Such a class is an empty annotation type that carries one annotation at most: a `@GroovyASTTransformationClass`
 * naming the given transforms. Reading its annotations therefore builds nothing but that declaration, whose members
 * are strings. Transforms the project type declares by class are named here by class name: the compiler loads
 * every declared transform by name from the server anyway, and nothing has to load the class the project named.
 * A type the declaration names that is missing from the class path has no entry, and a declaration that names
 * transforms both ways is not reported as an error, unlike in the compiler.
 */
internal object TransformDeclarationClass {
    private const val NAME = "com.github.albertocavalcante.groovyparser.ProjectClass"
    private val undeclaring: Class<*> by lazy { define(null) }

    /**
     * The class for a type that declares [transforms], or none when null. A declaring class is not kept: it is
     * collected with the node that asked for it.
     */
    fun of(transforms: List<String>?): Class<*> = if (transforms == null) undeclaring else define(transforms)

    private fun define(transforms: List<String>?): Class<*> {
        val writer = ClassWriter(0)
        val access = Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT or Opcodes.ACC_ANNOTATION
        val supertypes = arrayOf("java/lang/annotation/Annotation")
        writer.visit(Opcodes.V1_8, access, NAME.replace('.', '/'), null, "java/lang/Object", supertypes)
        if (transforms != null) {
            val declaration = writer.visitAnnotation(Type.getDescriptor(GroovyASTTransformationClass::class.java), true)
            val names = declaration.visitArray("value")
            transforms.forEach { names.visit(null, it) }
            names.visitEnd()
            declaration.visitEnd()
        }
        writer.visitEnd()
        return Definer().define(writer.toByteArray())
    }

    /** One loader per class: they all have the same name. Its parent is the server, which has the declaration type. */
    private class Definer : ClassLoader(TransformDeclarationClass::class.java.classLoader) {
        fun define(bytes: ByteArray): Class<*> = defineClass(NAME, bytes, 0, bytes.size)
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
        uses.add(UnexpandedCollectorUse(aliasAnnotationUsage.classNode.name, sourceRange(aliasAnnotationUsage)))
        return emptyList()
    }
}

/** The compiler's 1-based line and column, 0-based; the start of the file when [node] has no position. */
internal fun sourceRange(node: ASTNode): ParserRange {
    if (node.lineNumber < 1 || node.columnNumber < 1) return ParserRange.point(0, 0)
    val start = ParserPosition(node.lineNumber - 1, node.columnNumber - 1)
    val end = ParserPosition(node.lastLineNumber - 1, node.lastColumnNumber - 1)
    val ordered = end.line > start.line || (end.line == start.line && end.character >= start.character)
    return ParserRange(start, if (ordered) end else start)
}

/** The data of a collector that analysis does not expand: it collects nothing. The compiler calls [value]. */
internal object NoCollectorData {
    @JvmStatic
    fun value(): Array<Array<Any?>> = emptyArray()
}
