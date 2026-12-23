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

    /** It is converted to [type]. */
    data class Typed(val type: ClassNode) : MapTarget

    companion object {
        private val UNCONVERTED = setOf(ClassHelper.VOID_TYPE, ClassHelper.STRING_TYPE)

        fun of(type: ClassNode?): MapTarget {
            val element = generateSequence(type) { it.componentType }.lastOrNull()
            val stays = element == null ||
                !isConcreteKnownType(element) ||
                element.isMap() ||
                element in UNCONVERTED ||
                ClassHelper.isPrimitiveType(element) ||
                element.isOrExtends(ClassHelper.make(Iterable::class.java))
            return if (stays) Unchanged else Typed(element)
        }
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
        if (expression != null && target.mayBeMember() && receivers.mayBeMap(expression, scope)) mayReachMember = true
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
        is MapTarget.Typed -> {
            val property = key?.let(target.type::memberNamed)
            if (property == null) MapTarget.Unknown else MapTarget.of(property.declaredType())
        }
    }

    /** What a key spelled like the member is in a map that becomes [target]; null when that depends on the document. */
    fun keyUse(target: MapTarget): MemberUse? =
        if (target is MapTarget.Unchanged || !target.mayBeMember()) null else MemberUse.UNPROVEN
}
