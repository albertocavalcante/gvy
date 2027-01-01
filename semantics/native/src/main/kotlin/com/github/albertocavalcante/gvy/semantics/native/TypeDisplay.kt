// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.groovyparser.api.DeclaredVarargs
import com.github.albertocavalcante.gvy.semantics.SimpleClassName
import com.github.albertocavalcante.gvy.semantics.displayName
import com.github.albertocavalcante.gvy.semantics.sourceSimpleName
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.GenericsType
import org.codehaus.groovy.ast.InnerClassNode
import org.codehaus.groovy.ast.Parameter

/**
 * A type as source writes it, without its package: `String`, `String[]`, `int[][]`, `Outer.Inner`.
 *
 * An array's own [ClassNode.getNameWithoutPackage] is the tail of a JVM descriptor (`String;` for
 * `[Ljava.lang.String;`, `[I` for `int[]`), and a nested class's is its binary name (`Outer$Inner`),
 * so every user-facing type display goes through this instead.
 *
 * Classes that source never names keep their `$` binary form (`Outer$1`, `Script$_run_closure1`),
 * which stays valid inside arrays and signatures (#1407).
 */
fun ClassNode.displayName(): String {
    if (isArray) return componentType.displayName() + "[]"
    // A type variable (`T value`) redirects to its bound once resolved; source names the variable.
    if (isGenericsPlaceHolder) return unresolvedName
    val node = redirect()
    val inner = node as? InnerClassNode
    val outer = inner?.outerClass ?: return binaryNameDisplay(node)
    // Everything after `Outer$`: a trait's `Foo$Trait$Helper` is one generated name under `Foo`.
    val prefix = outer.name + "$"
    val own = inner.name.removePrefix(prefix).takeIf { it != inner.name } ?: inner.name.substringAfterLast('$')
    // Structural facts first: a user-declared `class _Helper` is named, whatever its spelling.
    val separator = if (inner.isAnonymous || inner.hasSyntheticMarker() || inner.isClosureClass()) "$" else "."
    return outer.displayName() + separator + own
}

private const val MAX_TYPE_DISPLAY_DEPTH = 12

/**
 * A type as source writes it, with its type arguments: `String`, `List<String>`, `Map<String, List<Integer>>`,
 * `List<String>[]`. [displayName] is the same type without the arguments.
 */
fun ClassNode.displayNameWithArguments(): String = displayNameWithArguments(depth = 0)

private fun ClassNode.displayNameWithArguments(depth: Int): String {
    if (isArray) return componentType.displayNameWithArguments(depth) + "[]"
    // A type variable carries its own declaration (`K extends Comparable<K>`) where a type carries arguments.
    if (isGenericsPlaceHolder || depth >= MAX_TYPE_DISPLAY_DEPTH) return displayName()
    val arguments = genericsTypes?.takeIf { it.isNotEmpty() } ?: return displayName()
    return displayName() + arguments.joinToString(", ", "<", ">") { it.displayText(depth + 1) }
}

/**
 * A type argument or type parameter as source writes it: `String`, `List<Integer>`, `T`,
 * `T extends Comparable<T> & Serializable`, `? extends Number`, `? super Integer`, `?`.
 */
fun GenericsType.displayText(): String = displayText(depth = 0)

private fun GenericsType.displayText(depth: Int): String {
    if (depth >= MAX_TYPE_DISPLAY_DEPTH) return name ?: "?"
    val lower = lowerBound
    // A concrete argument is a type of its own and may carry arguments: `Map<String, List<Integer>>`. Only a
    // parameter or a wildcard has bounds, and before resolution a parameter is not yet marked as a placeholder.
    val concrete = type?.takeUnless { isPlaceholder || isWildcard || upperBounds != null || lower != null }
    if (concrete != null) return concrete.displayNameWithArguments(depth)
    if (isWildcard && upperBounds == null && lower == null) return "?"
    val upper = upperBounds?.filter { it.isGenericsPlaceHolder || it.name != "java.lang.Object" }.orEmpty()
    return buildString {
        append(name)
        if (upper.isNotEmpty()) {
            append(" extends ")
            append(upper.joinToString(" & ") { it.displayNameWithArguments(depth + 1) })
        }
        if (lower != null) append(" super ").append(lower.displayNameWithArguments(depth + 1))
    }
}

// Either form of the synthetic marker: AST's own flag, or the ACC_SYNTHETIC modifier bit.
private fun ClassNode.hasSyntheticMarker(): Boolean = isSynthetic || (modifiers and ACC_SYNTHETIC) != 0

private const val ACC_SYNTHETIC = 0x1000

/**
 * Groovy's closure and lambda classes (`Script$_run_closure1`, `Script$_run_lambda1`), which Groovy
 * never marks synthetic. A user class may extend Closure too, so the declared superclass (read
 * without resolving a hierarchy) counts only together with the generated name shape.
 */
private fun InnerClassNode.isClosureClass(): Boolean =
    unresolvedSuperClass?.name == CLOSURE_CLASS && GENERATED_CLOSURE_NAME.matches(name.substringAfterLast('$'))

private const val CLOSURE_CLASS = "groovy.lang.Closure"
private val GENERATED_CLOSURE_NAME = Regex("_.*(closure|lambda)\\d+")

/**
 * The display for nodes without inner-class structure (decompiled or reflected). A synthetic node
 * (Kotlin's `Foo$WhenMappings`) keeps its whole binary name. Otherwise segments after a `$` join
 * with `.`, except that from the first segment that is empty (`Foo$$Lambda$1`) or starts with a
 * digit (anonymous) or `_` (Groovy-generated) the rest keeps its `$` form.
 */
private fun binaryNameDisplay(node: ClassNode): String {
    val name = node.nameWithoutPackage
    if (node.hasSyntheticMarker()) return name
    if (node.module != null) return node.sourceSimpleName()
    return SimpleClassName(name).displayName()
}

/**
 * Whether this parameter was written `Type... name`. The AST models it as an array, exactly like
 * `Type[] name`; only the [DeclaredVarargs] mark the native parser leaves on the parameter records the `...`.
 * A parameter from any other source (binary classes, hand-built nodes) reads as not varargs.
 */
fun Parameter.isVarargs(): Boolean = type.isArray && getNodeMetaData<Any>(DeclaredVarargs) != null

/**
 * A parameter's type as source writes it, with [render] formatting each type: `String... parts` renders
 * its element type followed by `...`; every other parameter renders its own type (`String[]` stays an array).
 * The single varargs display rule; callers with their own type renderer pass it here.
 */
fun Parameter.displayType(render: (ClassNode) -> String): String =
    if (isVarargs()) render(type.componentType) + "..." else render(type)

/** [displayType] with the shared [displayName] rule. */
fun Parameter.displayType(): String = displayType(ClassNode::displayName)
