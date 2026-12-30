// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.junit4

import com.github.albertocavalcante.groovyparser.ast.superClassChain
import com.github.albertocavalcante.gvy.junit.matchesJUnitType
import com.github.albertocavalcante.gvy.testing.api.TestFramework
import com.github.albertocavalcante.gvy.testing.api.TestFrameworkDetector
import com.github.albertocavalcante.gvy.testing.api.TestItem
import com.github.albertocavalcante.gvy.testing.api.TestItemKind
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ModuleNode

class JUnit4TestDetector : TestFrameworkDetector {
    override val framework: TestFramework = TestFramework.JUNIT4

    companion object {
        private const val JUNIT4_TEST_ANNOTATION = "org.junit.Test"
        private const val JUNIT4_TEST_CASE_CLASS = "junit.framework.TestCase"
        private const val JUNIT4_RUN_WITH_ANNOTATION = "org.junit.runner.RunWith"
        private val TEST_ANNOTATION_FQNS = setOf(JUNIT4_TEST_ANNOTATION)
        private val TEST_CASE_FQNS = setOf(JUNIT4_TEST_CASE_CLASS)
        private val RUN_WITH_ANNOTATION_FQNS = setOf(JUNIT4_RUN_WITH_ANNOTATION)
    }

    override fun appliesTo(classNode: ClassNode, module: ModuleNode?, classLoader: ClassLoader?): Boolean {
        val resolvedModule = module ?: classNode.module
        val hasRunWithAnnotation = classNode.annotations.any {
            matchesJUnitType(it.classNode.name, resolvedModule, RUN_WITH_ANNOTATION_FQNS)
        }
        val isTestCase = isTestCase(classNode, resolvedModule)
        val hasTestMethod = classNode.methods.any { method ->
            method.annotations.any {
                matchesJUnitType(it.classNode.name, resolvedModule, TEST_ANNOTATION_FQNS)
            }
        }

        return hasRunWithAnnotation || isTestCase || hasTestMethod
    }

    override fun extractTests(classNode: ClassNode): List<TestItem> {
        val tests = mutableListOf<TestItem>()
        val className = classNode.name

        // Add class item
        tests.add(
            TestItem(
                id = className,
                name = classNode.nameWithoutPackage,
                kind = TestItemKind.CLASS,
                framework = TestFramework.JUNIT4,
                line = classNode.lineNumber.coerceAtLeast(1),
            ),
        )

        // Add methods
        classNode.methods.slice(testDeclarationOrdinals(classNode)).forEach { method ->
            tests.add(
                TestItem(
                    id = "$className.${method.name}",
                    name = method.name,
                    kind = TestItemKind.METHOD,
                    framework = TestFramework.JUNIT4,
                    line = method.lineNumber.coerceAtLeast(1),
                    parent = className,
                ),
            )
        }

        return tests
    }

    override fun testDeclarationOrdinals(classNode: ClassNode): List<Int> {
        val module = classNode.module
        val isTestCase = isTestCase(classNode, module)
        val methods = classNode.methods

        return methods.indices.filter { ordinal ->
            val method = methods[ordinal]
            val isAnnotated = method.annotations.any {
                matchesJUnitType(it.classNode.name, module, TEST_ANNOTATION_FQNS)
            }
            val isLegacyTest =
                isTestCase && method.name.startsWith("test") && method.isPublic &&
                    method.returnType.name == "void" && method.parameters.isEmpty()

            isAnnotated || isLegacyTest
        }
    }

    private fun isTestCase(classNode: ClassNode, module: ModuleNode?): Boolean {
        // superClassChain stops at an inheritance cycle, which Groovy leaves in the AST after reporting it.
        return (sequenceOf(classNode) + classNode.superClassChain())
            .takeWhile { it.name != "java.lang.Object" }
            .any { candidate ->
                val superName = candidate.superClass?.name
                candidate.name == JUNIT4_TEST_CASE_CLASS ||
                    (superName != null && matchesJUnitType(superName, candidate.module ?: module, TEST_CASE_FQNS))
            }
    }
}
