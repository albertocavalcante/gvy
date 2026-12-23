// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast.visitor

import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.PropertyNode
import org.codehaus.groovy.ast.expr.Expression
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression

/** A place the AST spells the name of a member. The kinds differ in where the source writes the name. */
sealed interface MemberNameSite {
    val use: MemberUse

    /** [node] covers the name and nothing else. */
    class Reference(val node: ASTNode, override val use: MemberUse) : MemberNameSite

    /** Another field or property of the same name. */
    class OfField(val field: FieldNode) : MemberNameSite {
        override val use get() = MemberUse.OTHER
    }

    class OfMethod(val method: MethodNode) : MemberNameSite {
        override val use get() = MemberUse.OTHER
    }

    class OfParameter(val parameter: Parameter) : MemberNameSite {
        override val use get() = MemberUse.OTHER
    }

    /** A call of a static method without a receiver, which starts with the name. */
    class OfStaticCall(val call: StaticMethodCallExpression) : MemberNameSite {
        override val use get() = MemberUse.OTHER
    }

    /** `@Column(name = 'x')`: the name stands in [annotation], right before the `=` and [value]. */
    class OfAnnotationMember(val annotation: AnnotationNode, val value: Expression) : MemberNameSite {
        override val use get() = MemberUse.OTHER
    }
}

/**
 * What one module says about the field or property [name].
 *
 * @property sites every place the module's code spells the name, as far as the walk knows; others may exist
 * @property headers the package and imports, whose segments never name the member
 * @property redeclaredBy a class above or below the member's own that declares the property again, so that an access
 *   through the parent type reaches either one
 */
class MemberUses private constructor(
    val name: String,
    val sites: List<MemberNameSite>,
    val headers: List<ASTNode>,
    val redeclaredBy: String?,
) {
    companion object {
        /** The uses of [definition] in [module]; null when it is not a field or property. */
        fun of(definition: ASTNode, module: ModuleNode): MemberUses? {
            val member = definition.propertyFieldOrSelf() as? FieldNode ?: return null
            val variables = InitialisedVariables()
            module.classes.forEach(variables::visitClass)
            val collector = MemberUseCollector(member, variables::typeOf)
            module.classes.forEach(collector::visitClass)
            return MemberUses(
                member.name,
                collector.sites,
                headers(module, member),
                module.classRedeclaring(member)?.nameWithoutPackage,
            )
        }

        /** A static import of a member of this name may be of the renamed one, so it is not among them. */
        private fun headers(module: ModuleNode, member: FieldNode): List<ASTNode> {
            val imports = module.imports + module.starImports +
                module.staticImports.values + module.staticStarImports.values
            return listOfNotNull(module.`package`) + imports.filter { it.fieldName != member.name }
        }

        /** Private and static fields are bound to the class that declares them, so they never clash. */
        private fun ModuleNode.classRedeclaring(member: FieldNode): ClassNode? = classes.firstOrNull { other ->
            val field = other.getDeclaredField(member.name)
            val isRelated = other.isOrExtends(member.owner) || member.owner.isOrExtends(other)
            field != null && field !== member && isRelated && field.isOverridable() && member.isOverridable()
        }

        /** The field behind a property is private, though the property is not. */
        private fun FieldNode.isOverridable(): Boolean =
            !isStatic && (!isPrivate || owner.properties.any { it.name == name })
    }
}

/** A property and its field are one symbol: a bare use resolves to the field, a qualified one to either. */
fun ASTNode.propertyFieldOrSelf(): ASTNode = (this as? PropertyNode)?.field ?: this
