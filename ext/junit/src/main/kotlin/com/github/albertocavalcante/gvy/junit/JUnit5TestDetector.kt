// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.junit

import com.github.albertocavalcante.gvy.testing.api.TestFramework
import com.github.albertocavalcante.gvy.testing.api.TestFrameworkDetector
import com.github.albertocavalcante.gvy.testing.api.TestItem
import com.github.albertocavalcante.gvy.testing.api.TestItemKind
import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ModuleNode

/**
 * Detector for JUnit 5 tests.
 */
class JUnit5TestDetector : TestFrameworkDetector {

    override val framework: TestFramework = TestFramework.JUNIT5

    companion object {
        private val TEST_METHOD_ANNOTATION_FQNS = setOf(
            "org.junit.jupiter.api.Test",
            "org.junit.jupiter.params.ParameterizedTest",
            "org.junit.jupiter.api.RepeatedTest",
            "org.junit.jupiter.api.TestFactory",
            "org.junit.jupiter.api.TestTemplate",
        )
        private val NESTED_ANNOTATION_FQNS = setOf(
            "org.junit.jupiter.api.Nested",
        )
    }

    override fun appliesTo(classNode: ClassNode, module: ModuleNode?, classLoader: ClassLoader?): Boolean {
        val resolvedModule = module ?: classNode.module
        return hasNestedAnnotation(classNode, resolvedModule) ||
            hasTestMethod(classNode, resolvedModule) ||
            hasNestedTestClass(classNode, resolvedModule)
    }

    override fun extractTests(classNode: ClassNode): List<TestItem> {
        val tests = mutableListOf<TestItem>()
        val className = classNode.name

        // Add the class itself
        tests.add(
            TestItem(
                id = className,
                name = classNode.nameWithoutPackage,
                kind = TestItemKind.CLASS,
                framework = TestFramework.JUNIT5,
                line = classNode.lineNumber.coerceAtLeast(1),
            ),
        )

        // Add test methods
        classNode.methods.slice(testDeclarationOrdinals(classNode)).forEach { method ->
            tests.add(
                TestItem(
                    id = "$className.${method.name}",
                    name = method.name, // TODO: Support @DisplayName
                    kind = TestItemKind.METHOD,
                    framework = TestFramework.JUNIT5,
                    line = method.lineNumber.coerceAtLeast(1),
                    parent = className,
                ),
            )
        }

        return tests
    }

    override fun testDeclarationOrdinals(classNode: ClassNode): List<Int> {
        val module = classNode.module
        val methods = classNode.methods
        return methods.indices.filter { index ->
            methods[index].annotations.any { isTestMethodAnnotation(it, module) }
        }
    }

    private fun hasTestMethod(classNode: ClassNode, module: ModuleNode?): Boolean =
        classNode.methods.any { method -> method.annotations.any { isTestMethodAnnotation(it, module) } }

    private fun hasNestedAnnotation(classNode: ClassNode, module: ModuleNode?): Boolean =
        classNode.annotations.any { matchesJUnitType(it.classNode.name, module, NESTED_ANNOTATION_FQNS) }

    private fun hasNestedTestClass(
        classNode: ClassNode,
        module: ModuleNode?,
        visited: MutableSet<ClassNode> = mutableSetOf(),
    ): Boolean {
        if (!visited.add(classNode)) return false
        return classNode.innerClasses?.asSequence().orEmpty().any { inner ->
            hasNestedAnnotation(inner, module) || hasNestedTestClass(inner, module, visited)
        }
    }

    private fun isTestMethodAnnotation(annotation: AnnotationNode, module: ModuleNode?): Boolean =
        matchesJUnitType(annotation.classNode.name, module, TEST_METHOD_ANNOTATION_FQNS)
}

internal fun matchesJUnitType(rawName: String, module: ModuleNode?, targetFqns: Set<String>): Boolean = when {
    '.' in rawName -> rawName in targetFqns
    module == null -> targetFqns.any { it.substringAfterLast('.') == rawName }
    else -> matchesImportedType(rawName, module, targetFqns)
}

private fun matchesImportedType(rawName: String, module: ModuleNode, targetFqns: Set<String>): Boolean {
    val explicitImport = module.imports.firstOrNull { importNode ->
        val alias = importNode.alias
        alias == rawName || (alias == null && importNode.className?.substringAfterLast('.') == rawName)
    }
    val sameFileClass = module.classes.firstOrNull { it.nameWithoutPackage == rawName }
    return when {
        explicitImport != null -> explicitImport.className in targetFqns
        sameFileClass != null -> sameFileClass.name in targetFqns
        else -> matchesPackageOrStarImport(rawName, module, targetFqns)
    }
}

private fun matchesPackageOrStarImport(rawName: String, module: ModuleNode, targetFqns: Set<String>): Boolean {
    val targetPackages = targetFqns
        .filter { it.substringAfterLast('.') == rawName }
        .map { it.substringBeforeLast('.') }
    if (targetPackages.isEmpty()) return false
    val packageName = module.packageName?.removeSuffix(".")
    val hasMatchingStarImport = module.starImports.any { it.packageName?.removeSuffix(".") in targetPackages }
    return packageName in targetPackages || hasMatchingStarImport
}
