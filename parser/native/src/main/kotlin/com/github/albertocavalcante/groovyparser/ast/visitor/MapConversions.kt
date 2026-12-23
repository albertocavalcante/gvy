// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.visitor

import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.expr.Expression

/** What the value of an expression becomes. Groovy turns a map into an object by setting a property for each key. */
internal sealed interface MapTarget {
    /** It stays what it is. */
    data object Unchanged : MapTarget

    /** It is converted to a type the source does not state. */
    data object Unknown : MapTarget

    /** It is converted to [type]; for an element of a list only later, when it is read from the list. */
    data class Typed(val type: ClassNode, val isListElement: Boolean = false) : MapTarget

    companion object {
        private val UNCONVERTED = setOf(ClassHelper.VOID_TYPE, ClassHelper.STRING_TYPE)

        fun of(type: ClassNode?): MapTarget {
            val isList = type != null && !type.isArray && holdsElements(type)
            val element = generateSequence(type) { it.takeIf(::holdsElements)?.elementType() }.lastOrNull()
            val stays = element == null ||
                !isConcreteKnownType(element) ||
                element.isMap() ||
                holdsElements(element) ||
                element in UNCONVERTED ||
                ClassHelper.isPrimitiveType(element)
            return if (stays) Unchanged else Typed(element, isList)
        }

        /** A class of the document that is iterable is still made from a map like any other. */
        private fun holdsElements(type: ClassNode): Boolean =
            type.isArray || (type.isContainer() && !type.isPrimaryClassNode)
    }
}

/**
 * Whether the document may turn a map into the member's class away from where the map is written (`new C(args)`,
 * `C c = settings`). The keys of any map in the document may then name the member.
 */
internal class MapConversions(private val receivers: MemberReceivers) {
    var mayReachMember = false
        private set

    /** Notes that the value of [expression] becomes [target]. */
    fun note(target: MapTarget, expression: Expression?, scope: MemberScope) {
        val isConvertedLater = target is MapTarget.Typed && target.isListElement
        if (expression == null || isConvertedLater || !target.mayBeMember()) return
        if (receivers.mayBeMap(expression, scope)) mayReachMember = true
    }

    /** Notes a construct that may convert any map. */
    fun noteAny() {
        mayReachMember = true
    }

    private fun MapTarget.mayBeMember(): Boolean = when (this) {
        MapTarget.Unchanged -> false
        MapTarget.Unknown -> true
        is MapTarget.Typed -> receivers.isRelated(type)
    }

    /** What the entry [key] of a map becomes when the map becomes [target]. */
    fun entryTarget(target: MapTarget, key: String?): MapTarget = when (target) {
        MapTarget.Unchanged, MapTarget.Unknown -> target
        is MapTarget.Typed -> if (key == null) MapTarget.Unknown else propertyTarget(target.type, key)
    }

    /**
     * What a value assigned to [name] of a [type] becomes. An untyped property keeps it, unless a setter takes another
     * type.
     */
    fun propertyTarget(type: ClassNode, name: String): MapTarget = when {
        type.isMap() -> MapTarget.Unchanged
        type.memberNamed(name) == null -> MapTarget.Unknown
        else -> receivers.propertyType(type, name)?.let(MapTarget::of) ?: untypedTarget(type, name)
    }

    private fun untypedTarget(type: ClassNode, name: String): MapTarget {
        val isDeclared = type.memberNamed(name)?.declaredType() != null
        return if (isDeclared || MemberAccessors(name).anyVisibleOn(type)) MapTarget.Unknown else MapTarget.Unchanged
    }

    /** What a key spelled like the member is in a map that becomes [target]; null when that depends on the document. */
    fun keyUse(target: MapTarget): MemberUse? =
        if (target is MapTarget.Unchanged || !target.mayBeMember()) null else MemberUse.UNPROVEN
}
