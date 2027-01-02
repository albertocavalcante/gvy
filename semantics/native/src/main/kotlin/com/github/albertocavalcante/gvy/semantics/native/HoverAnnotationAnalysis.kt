// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.AnnotationConstantExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.ast.expr.PropertyExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import org.codehaus.groovy.ast.stmt.ReturnStatement
import org.codehaus.groovy.ast.stmt.Statement

private const val MAX_DISPLAYED_DEFAULTS = 6
private const val MAX_DEFAULT_VALUE_LENGTH = 36
private const val ELLIPSIS_LENGTH = 3
private const val TARGET_ANNOTATION_FQN = "java.lang.annotation.Target"
private const val RETENTION_ANNOTATION_FQN = "java.lang.annotation.Retention"

private val OBJECT_AND_ANNOTATION_METHODS = setOf("equals", "hashCode", "toString", "annotationType")

/**
 * Exact-FQN registry of Groovy AST transform annotations and what they generate at compile time.
 * Matched strictly by FQN so custom annotations with the same simple name never produce false positives.
 */
private val AST_TRANSFORM_GENERATES_BY_FQN: Map<String, String> = mapOf(
    "groovy.util.logging.Slf4j" to "private static final org.slf4j.Logger log field",
    "groovy.util.logging.Log" to "private static final java.util.logging.Logger log field",
    "groovy.util.logging.Log4j" to "private static final org.apache.log4j.Logger log field",
    "groovy.util.logging.Log4j2" to "private static final org.apache.logging.log4j.Logger log field",
    "groovy.util.logging.Commons" to "private static final org.apache.commons.logging.Log log field",
    "groovy.util.logging.PlatformLog" to "private static final System.Logger log field",
    "groovy.transform.CompileStatic" to
        "statically compiled bytecode with compile-time type checking (bypasses MOP)",
    "groovy.transform.TypeChecked" to
        "compile-time static type checking while preserving dynamic runtime dispatch",
    "groovy.transform.CompileDynamic" to
        "dynamic dispatch opt-out inside an enclosing @CompileStatic scope",
    "groovy.transform.Canonical" to
        "toString(), equals(), hashCode(), and tuple/map constructors",
    "groovy.transform.Immutable" to
        "final class, final properties, defensive copies, " +
        "equals(), hashCode(), toString(), and constructors",
    "groovy.transform.ImmutableBase" to
        "immutable class mechanics (final class, constructors, and property handling)",
    "groovy.transform.RecordType" to
        "record-like final class, constructors, toString(), equals(), and hashCode()",
    "groovy.transform.ToString" to "toString() method from class properties and fields",
    "groovy.transform.EqualsAndHashCode" to "equals(Object), canEqual(Object), and hashCode() methods",
    "groovy.transform.TupleConstructor" to "positional tuple constructors matching class properties and fields",
    "groovy.transform.MapConstructor" to "Map-based named-argument constructor for class properties",
    "groovy.transform.NamedVariant" to "Map-argument overload delegating to the annotated method or constructor",
    "groovy.transform.builder.Builder" to "fluent builder() factory and inner builder class/methods",
    "groovy.transform.InheritConstructors" to "constructors matching each accessible superclass constructor",
    "groovy.transform.AutoClone" to "clone() implementation (and copy constructor depending on style)",
    "groovy.transform.AutoExternalize" to "Externalizable writeExternal() and readExternal() methods",
    "groovy.transform.Sortable" to "Comparable implementation, compareTo(), and comparatorBy*() helpers",
    "groovy.transform.IndexedProperty" to "indexed getter and setter methods for List or array properties",
    "groovy.lang.Delegate" to "forwarding methods and interfaces delegated to the annotated field or getter",
    "groovy.transform.Memoized" to "thread-safe result cache wrapping the annotated method",
    "groovy.lang.Singleton" to "private constructor, static instance field, and getInstance() accessor",
    "groovy.transform.Synchronized" to "private lock field and synchronized wrapper around the method body",
    "groovy.transform.WithReadLock" to "ReentrantReadWriteLock field and read-lock try/finally wrapper",
    "groovy.transform.WithWriteLock" to "ReentrantReadWriteLock field and write-lock try/finally wrapper",
    "groovy.lang.Lazy" to "backing field with lazy initialization on first access",
    "groovy.lang.Newify" to "constructor-style shorthand calls without the new keyword",
    "groovy.transform.Field" to "script class field instead of a local run() variable",
    "groovy.transform.BaseScript" to "custom Script base class for the enclosing Groovy script",
    "groovy.transform.PackageScope" to "package-private visibility instead of Groovy's default public visibility",
    "groovy.transform.TailRecursive" to "iterative loop replacing self-tail-recursive calls without stack growth",
    "groovy.transform.TimedInterrupt" to "periodic execution-time limit checks inside loops and methods",
    "groovy.transform.ThreadInterrupt" to "Thread.currentThread().isInterrupted() checks inside loops and methods",
    "groovy.transform.ConditionalInterrupt" to "closure-guarded interrupt checks inside loops and methods",
    "groovy.transform.AutoFinal" to "final modifier on all parameters of the annotated class, method, or constructor",
    "groovy.transform.NullCheck" to "explicit null-check guards at method or constructor entry",
    "groovy.transform.SelfType" to "compile-time self-type constraint on a Groovy trait",
    "groovy.lang.Category" to "static category extension methods attached to the target receiver type",
    "groovy.lang.Mixin" to "runtime mixin methods registered onto the target class",
    "groovy.transform.AnnotationCollector" to
        "meta-annotation expanding into its collected annotations at compile time",
    "groovy.transform.Final" to "final modifier on the annotated class, method, or field",
)

/** Default value metadata for an annotation member (`String value() default 'log'`). */
data class AnnotationMemberDefault(val name: String, val type: String, val defaultValue: String)

/** Extracted AST-transform `Generates:` summary and meta-annotation info (`@Target`, `@Retention`, defaults). */
data class AnnotationMetaInfo(
    val fqn: String,
    val generates: String? = null,
    val targets: List<String> = emptyList(),
    val retention: String? = null,
    val memberDefaults: List<AnnotationMemberDefault> = emptyList(),
    val totalMemberDefaultCount: Int = memberDefaults.size,
) {
    val isEmpty: Boolean
        get() = generates == null && targets.isEmpty() && retention == null && memberDefaults.isEmpty()
}

/**
 * Analyzes an annotation usage (`@Slf4j`, `@MyTag(retries = 2)`) for AST-transform `Generates:` info,
 * `@Target`, `@Retention`, and member default values without reflective class loading.
 */
fun analyzeAnnotationUsage(
    annotationNode: AnnotationNode,
    loadDecompiledClassNode: ((String) -> ClassNode?)? = null,
    moduleNode: ModuleNode? = null,
): AnnotationMetaInfo = analyzeAnnotation(
    classNode = annotationNode.classNode,
    usageAnnotation = annotationNode,
    loadDecompiledClassNode = loadDecompiledClassNode,
    moduleNode = moduleNode,
)

/**
 * Analyzes an annotation definition [classNode] (`@interface Foo`) for AST-transform `Generates:` info,
 * `@Target`, `@Retention`, and member default values without reflective class loading.
 */
fun analyzeAnnotationDefinition(
    classNode: ClassNode,
    loadDecompiledClassNode: ((String) -> ClassNode?)? = null,
    moduleNode: ModuleNode? = null,
): AnnotationMetaInfo = analyzeAnnotation(
    classNode = classNode,
    usageAnnotation = null,
    loadDecompiledClassNode = loadDecompiledClassNode,
    moduleNode = moduleNode,
)

private fun analyzeAnnotation(
    classNode: ClassNode,
    usageAnnotation: AnnotationNode?,
    loadDecompiledClassNode: ((String) -> ClassNode?)?,
    moduleNode: ModuleNode?,
): AnnotationMetaInfo {
    val redirected = classNode.redirect()
    val resolved = resolveAnnotationClassNode(redirected, loadDecompiledClassNode, moduleNode)
    val fqn = resolveAnnotationFqn(resolved, moduleNode)
    val generates = resolveGeneratesSummary(fqn, usageAnnotation)
    val targets = extractTargets(resolved)
    val retention = extractRetention(resolved)
    val allDefaults = extractMemberDefaults(resolved)
    return AnnotationMetaInfo(
        fqn = fqn,
        generates = generates,
        targets = targets,
        retention = retention,
        memberDefaults = allDefaults.take(MAX_DISPLAYED_DEFAULTS),
        totalMemberDefaultCount = allDefaults.size,
    )
}

private fun resolveGeneratesSummary(fqn: String, usageAnnotation: AnnotationNode?): String? {
    val copyWithEnabled = (usageAnnotation?.getMember("copyWith") as? ConstantExpression)?.value == true
    return when {
        copyWithEnabled && fqn == "groovy.transform.Immutable" ->
            "final class, final properties, defensive copies, copyWith(), " +
                "equals(), hashCode(), toString(), and constructors"
        copyWithEnabled && fqn == "groovy.transform.RecordType" ->
            "record-like final class, constructors, toString(), equals(), hashCode(), and copyWith()"
        else -> AST_TRANSFORM_GENERATES_BY_FQN[fqn]
    }
}

private fun resolveAnnotationFqn(resolved: ClassNode, moduleNode: ModuleNode?): String {
    if ('.' in resolved.name || moduleNode == null) return resolved.name
    return findImportedAnnotationFqn(resolved.name, moduleNode) ?: resolved.name
}

private fun findImportedAnnotationFqn(simpleName: String, moduleNode: ModuleNode): String? =
    moduleNode.imports.orEmpty().firstNotNullOfOrNull { imp ->
        val alias = imp.alias?.takeIf { it.isNotBlank() } ?: imp.className?.substringAfterLast('.')
        imp.className?.takeIf { alias == simpleName }
    }

private fun resolveAnnotationClassNode(
    redirected: ClassNode,
    loadDecompiledClassNode: ((String) -> ClassNode?)?,
    moduleNode: ModuleNode?,
): ClassNode {
    if (redirected.isPrimaryClassNode) return redirected
    val importedFqn = if ('.' !in redirected.name && moduleNode != null) {
        findImportedAnnotationFqn(redirected.name, moduleNode)
    } else {
        null
    }
    val lookupFqn = importedFqn ?: redirected.name
    moduleNode?.classes?.firstOrNull { cls ->
        cls.isAnnotationDefinition && (
            cls.name == lookupFqn ||
                ('.' !in lookupFqn && cls.nameWithoutPackage == lookupFqn)
            )
    }?.let { return it }
    return try {
        loadDecompiledClassNode?.invoke(lookupFqn) ?: redirected
    } catch (_: LinkageError) {
        redirected
    } catch (_: TypeNotPresentException) {
        redirected
    }
}

private fun extractTargets(classNode: ClassNode): List<String> = try {
    val targetAnn = classNode.annotations.orEmpty().firstOrNull { ann ->
        val name = ann.classNode.redirect().name
        name == TARGET_ANNOTATION_FQN || (!ann.classNode.isResolved && ann.classNode.nameWithoutPackage == "Target")
    }
    targetAnn?.let { extractEnumConstantNames(it.getMember("value")) }.orEmpty()
} catch (_: LinkageError) {
    emptyList()
} catch (_: TypeNotPresentException) {
    emptyList()
}

private fun extractRetention(classNode: ClassNode): String? = try {
    val retentionAnn = classNode.annotations.orEmpty().firstOrNull { ann ->
        val name = ann.classNode.redirect().name
        name == RETENTION_ANNOTATION_FQN ||
            (!ann.classNode.isResolved && ann.classNode.nameWithoutPackage == "Retention")
    }
    retentionAnn?.let { extractEnumConstantNames(it.getMember("value")).firstOrNull() }
} catch (_: LinkageError) {
    null
} catch (_: TypeNotPresentException) {
    null
}

private fun extractEnumConstantNames(expr: Expression?): List<String> = when (expr) {
    is ListExpression -> expr.expressions.flatMap(::extractEnumConstantNames)
    is PropertyExpression -> listOfNotNull(expr.propertyAsString)
    is VariableExpression -> listOf(expr.name)
    is ConstantExpression -> listOfNotNull(expr.value?.toString())
    else -> emptyList()
}

private fun extractMemberDefaults(classNode: ClassNode): List<AnnotationMemberDefault> = try {
    classNode.methods.orEmpty()
        .asSequence()
        .filter { method ->
            !method.isSynthetic &&
                !method.isStatic &&
                method.parameters.isEmpty() &&
                method.name !in OBJECT_AND_ANNOTATION_METHODS
        }
        .mapNotNull(::extractSingleMemberDefault)
        .toList()
} catch (_: LinkageError) {
    emptyList()
} catch (_: TypeNotPresentException) {
    emptyList()
}

private fun extractSingleMemberDefault(method: MethodNode): AnnotationMemberDefault? = try {
    val expr = if (method.hasAnnotationDefault()) extractDefaultExpression(method.code) else null
    expr?.let {
        AnnotationMemberDefault(
            name = method.name,
            type = method.returnType.displayNameWithArguments(),
            defaultValue = formatAnnotationDefaultValue(it),
        )
    }
} catch (_: LinkageError) {
    null
} catch (_: TypeNotPresentException) {
    null
}

private fun extractDefaultExpression(code: Statement?): Expression? = when (code) {
    is ReturnStatement -> code.expression
    is ExpressionStatement -> code.expression
    is BlockStatement -> code.statements.singleOrNull()?.let(::extractDefaultExpression)
    else -> null
}

private fun formatAnnotationDefaultValue(expr: Expression): String {
    val raw = when (expr) {
        is ConstantExpression -> formatConstantDefault(expr)
        is ClassExpression -> "${expr.type.displayName()}.class"
        is PropertyExpression -> {
            val owner = (expr.objectExpression as? ClassExpression)?.type?.displayName()
            val prop = expr.propertyAsString ?: expr.property.text
            if (owner != null) "$owner.$prop" else prop
        }
        is VariableExpression -> expr.name
        is ListExpression -> expr.expressions.joinToString(", ", "[", "]") { formatAnnotationDefaultValue(it) }
        is AnnotationConstantExpression -> "@${expr.type.displayName()}"
        else -> expr.text
    }
    return if (raw.length > MAX_DEFAULT_VALUE_LENGTH) {
        raw.take(MAX_DEFAULT_VALUE_LENGTH - ELLIPSIS_LENGTH) + "..."
    } else {
        raw
    }
}

private fun formatConstantDefault(expr: ConstantExpression): String = when (val v = expr.value) {
    null -> "null"
    is String -> "'${escapeGroovySingleQuoted(v)}'"
    is Char -> "'${escapeGroovySingleQuoted(v.toString())}'"
    else -> v.toString()
}

private fun escapeGroovySingleQuoted(value: String): String = buildString(value.length) {
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '\'' -> append("\\'")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }
}
