// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.integration

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.definition.DefinitionProvider
import com.github.albertocavalcante.gvy.gls.providers.definition.provideDefinitions
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.eclipse.lsp4j.Position
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Phase -2: Comprehensive FAILING integration tests for full cross-file semantic resolution.
 *
 * Covers cross-file symbol resolution (fields, methods, constructors, properties, static members)
 * and inheritance chain resolution (parent classes, interfaces, transitive and diamond inheritance).
 */
class FullCrossFileResolutionTest {

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var definitionProvider: DefinitionProvider

    @BeforeEach
    fun setUp() {
        compilationService = GroovyCompilationService()
        definitionProvider = DefinitionProvider(compilationService)
    }

    @AfterEach
    fun tearDown() {
        compilationService.clearCaches()
    }

    // ==========================================================================
    // Category 1: Cross-file Symbol Resolution
    // ==========================================================================

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `cross-file field access resolution`(): Unit = runTest {
        // Setup: ServiceB has a field, ServiceA accesses it
        val fileB = URI.create("file:///ServiceB.groovy")
        val fileBContent = """
            class ServiceB {
                static String sharedField = "shared"
            }
        """.trimIndent()

        val fileA = URI.create("file:///ServiceA.groovy")
        val fileAContent = """
            class ServiceA {
                def useService() {
                    return ServiceB.sharedField
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(fileB, fileBContent)
        compilationService.compile(fileA, fileAContent)

        // Act: Request definition at 'sharedField' reference in ServiceA
        // Line 2, column 36 points to 'sharedField' in 'ServiceB.sharedField'
        val definitions = definitionProvider.provideDefinitions(fileA.toString(), Position(2, 36)).toList()

        // Assert: Should navigate to field definition in ServiceB
        assertFalse(definitions.isEmpty(), "Should find cross-file field definition")
        assertEquals(1, definitions.size)
        assertEquals(fileB.toString(), definitions[0].uri)
        assertEquals(1, definitions[0].range.start.line) // Line where sharedField is declared
        assertTrue(definitions[0].range.start.character >= 18) // Column of 'sharedField'
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `cross-file method call resolution`(): Unit = runTest {
        // Setup: HelperClass has a method, UtilClass calls it
        val helperFile = URI.create("file:///HelperClass.groovy")
        val helperContent = """
            class HelperClass {
                static String helperMethod(String input) {
                    return input.toUpperCase()
                }
            }
        """.trimIndent()

        val utilFile = URI.create("file:///UtilClass.groovy")
        val utilContent = """
            class UtilClass {
                def process(String data) {
                    return HelperClass.helperMethod(data)
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(helperFile, helperContent)
        compilationService.compile(utilFile, utilContent)

        // Act: Request definition at 'helperMethod' call in UtilClass
        // Line 2, column 38 points to 'helperMethod' in the method call
        val definitions = definitionProvider.provideDefinitions(utilFile.toString(), Position(2, 38)).toList()

        // Assert: Should navigate to method definition in HelperClass
        assertFalse(definitions.isEmpty(), "Should find cross-file method definition")
        assertEquals(helperFile.toString(), definitions[0].uri)
        assertEquals(1, definitions[0].range.start.line) // Line where helperMethod is declared
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `cross-file constructor call resolution`(): Unit = runTest {
        // Setup: PersonModel class, PersonFactory creates instances
        val modelFile = URI.create("file:///PersonModel.groovy")
        val modelContent = """
            class PersonModel {
                String name
                int age

                PersonModel(String name, int age) {
                    this.name = name
                    this.age = age
                }
            }
        """.trimIndent()

        val factoryFile = URI.create("file:///PersonFactory.groovy")
        val factoryContent = """
            class PersonFactory {
                def createPerson(String name, int age) {
                    return new PersonModel(name, age)
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(modelFile, modelContent)
        compilationService.compile(factoryFile, factoryContent)

        // Act: Request definition at 'PersonModel' constructor call
        // Line 2, column 28 points to 'PersonModel' in the constructor call
        val definitions = definitionProvider.provideDefinitions(factoryFile.toString(), Position(2, 28)).toList()

        // Assert: Should navigate to constructor definition in PersonModel
        assertFalse(definitions.isEmpty(), "Should find cross-file constructor definition")
        assertEquals(modelFile.toString(), definitions[0].uri)
        // Should point to constructor or class definition
        assertTrue(definitions[0].range.start.line <= 4) // Constructor is at line 4
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `cross-file property access resolution`(): Unit = runTest {
        // Setup: ConfigHolder with a property, ConfigUser accesses it
        val holderFile = URI.create("file:///ConfigHolder.groovy")
        val holderContent = """
            class ConfigHolder {
                String configValue

                String getConfigValue() { return configValue }
                void setConfigValue(String val) { configValue = val }
            }
        """.trimIndent()

        val userFile = URI.create("file:///ConfigUser.groovy")
        val userContent = """
            class ConfigUser {
                def readConfig(ConfigHolder holder) {
                    return holder.configValue
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(holderFile, holderContent)
        compilationService.compile(userFile, userContent)

        // Act: Request definition at 'configValue' property access
        // Line 2, column 33 points to 'configValue' in property access
        val definitions = definitionProvider.provideDefinitions(userFile.toString(), Position(2, 33)).toList()

        // Assert: Should navigate to property/field definition or getter
        assertFalse(definitions.isEmpty(), "Should find cross-file property definition")
        assertEquals(holderFile.toString(), definitions[0].uri)
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `cross-file static member access resolution`(): Unit = runTest {
        // Setup: Constants class with static members, Application uses them
        val constantsFile = URI.create("file:///Constants.groovy")
        val constantsContent = """
            class Constants {
                static final String APP_NAME = "MyApp"
                static final int MAX_CONNECTIONS = 100

                static String getVersion() { return "1.0.0" }
            }
        """.trimIndent()

        val appFile = URI.create("file:///Application.groovy")
        val appContent = """
            class Application {
                def initialize() {
                    println Constants.APP_NAME
                    def max = Constants.MAX_CONNECTIONS
                    def ver = Constants.getVersion()
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(constantsFile, constantsContent)
        compilationService.compile(appFile, appContent)

        // Act: Request definition at 'APP_NAME' static field access
        // Line 2, column 34 points to 'APP_NAME'
        val appNameDefs = definitionProvider.provideDefinitions(appFile.toString(), Position(2, 34)).toList()

        // Assert: Should navigate to static field definition
        assertFalse(appNameDefs.isEmpty(), "Should find static field definition")
        assertEquals(constantsFile.toString(), appNameDefs[0].uri)
        assertEquals(1, appNameDefs[0].range.start.line)

        // Act: Request definition at 'getVersion' static method call
        // Line 4, column 40 points to 'getVersion'
        val versionDefs = definitionProvider.provideDefinitions(appFile.toString(), Position(4, 40)).toList()

        // Assert: Should navigate to static method definition
        assertFalse(versionDefs.isEmpty(), "Should find static method definition")
        assertEquals(constantsFile.toString(), versionDefs[0].uri)
    }

    // ==========================================================================
    // Category 2: Inheritance Chain Resolution
    // ==========================================================================

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `inherited field from parent class in different file`(): Unit = runTest {
        // Setup: BaseEntity in one file, UserEntity extends it in another
        val baseFile = URI.create("file:///BaseEntity.groovy")
        val baseContent = """
            class BaseEntity {
                String id
                Date createdAt
            }
        """.trimIndent()

        val userFile = URI.create("file:///UserEntity.groovy")
        val userContent = """
            class UserEntity extends BaseEntity {
                String username

                def printId() {
                    println this.id
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(baseFile, baseContent)
        compilationService.compile(userFile, userContent)

        // Act: Request definition at inherited 'id' field access
        // Line 4, column 26 points to 'id' in this.id
        val definitions = definitionProvider.provideDefinitions(userFile.toString(), Position(4, 26)).toList()

        // Assert: Should navigate to field definition in parent class
        assertFalse(definitions.isEmpty(), "Should find inherited field definition")
        assertEquals(baseFile.toString(), definitions[0].uri)
        assertEquals(1, definitions[0].range.start.line) // Line where id is declared
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `inherited method from parent class in different file`(): Unit = runTest {
        // Setup: BaseService with method, UserService extends it
        val baseFile = URI.create("file:///BaseService.groovy")
        val baseContent = """
            class BaseService {
                protected void log(String message) {
                    println message
                }
            }
        """.trimIndent()

        val userFile = URI.create("file:///UserService.groovy")
        val userContent = """
            class UserService extends BaseService {
                def performAction() {
                    log("Action performed")
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(baseFile, baseContent)
        compilationService.compile(userFile, userContent)

        // Act: Request definition at inherited 'log' method call
        // Line 2, column 20 points to 'log' method call
        val definitions = definitionProvider.provideDefinitions(userFile.toString(), Position(2, 20)).toList()

        // Assert: Should navigate to method definition in parent class
        assertFalse(definitions.isEmpty(), "Should find inherited method definition")
        assertEquals(baseFile.toString(), definitions[0].uri)
        assertEquals(1, definitions[0].range.start.line)
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `interface method implementation resolution`(): Unit = runTest {
        // Setup: Runnable interface, Task implements it
        val interfaceFile = URI.create("file:///Runnable.groovy")
        val interfaceContent = """
            interface Runnable {
                void run()
            }
        """.trimIndent()

        val implFile = URI.create("file:///Task.groovy")
        val implContent = """
            class Task implements Runnable {
                @Override
                void run() {
                    println "Task running"
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(interfaceFile, interfaceContent)
        compilationService.compile(implFile, implContent)

        // Act: Request definition at 'Runnable' interface reference
        // Line 0, column 24 points to 'Runnable'
        val definitions = definitionProvider.provideDefinitions(implFile.toString(), Position(0, 24)).toList()

        // Assert: Should navigate to interface definition
        assertFalse(definitions.isEmpty(), "Should find interface definition")
        assertEquals(interfaceFile.toString(), definitions[0].uri)
        assertEquals(0, definitions[0].range.start.line)
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `transitive inheritance - grandparent class resolution`(): Unit = runTest {
        // Setup: Three-level hierarchy across files
        val grandparentFile = URI.create("file:///Entity.groovy")
        val grandparentContent = """
            class Entity {
                String uuid
            }
        """.trimIndent()

        val parentFile = URI.create("file:///DomainEntity.groovy")
        val parentContent = """
            class DomainEntity extends Entity {
                String domain
            }
        """.trimIndent()

        val childFile = URI.create("file:///UserEntity.groovy")
        val childContent = """
            class UserEntity extends DomainEntity {
                String username

                def printUuid() {
                    println this.uuid
                }
            }
        """.trimIndent()

        // Compile all three files
        compilationService.compile(grandparentFile, grandparentContent)
        compilationService.compile(parentFile, parentContent)
        compilationService.compile(childFile, childContent)

        // Act: Request definition at 'uuid' field from grandparent
        // Line 4, column 26 points to 'uuid' in this.uuid
        val definitions = definitionProvider.provideDefinitions(childFile.toString(), Position(4, 26)).toList()

        // Assert: Should navigate to field in grandparent class
        assertFalse(definitions.isEmpty(), "Should find field in grandparent class")
        assertEquals(grandparentFile.toString(), definitions[0].uri)
        assertEquals(1, definitions[0].range.start.line)
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `diamond inheritance resolution`(): Unit = runTest {
        // Setup: Diamond pattern - A <- B, A <- C, D <- B & C
        val baseFile = URI.create("file:///BaseFeature.groovy")
        val baseContent = """
            interface BaseFeature {
                String getFeatureName()
            }
        """.trimIndent()

        val feature1File = URI.create("file:///Feature1.groovy")
        val feature1Content = """
            interface Feature1 extends BaseFeature {
                void feature1Method()
            }
        """.trimIndent()

        val feature2File = URI.create("file:///Feature2.groovy")
        val feature2Content = """
            interface Feature2 extends BaseFeature {
                void feature2Method()
            }
        """.trimIndent()

        val combinedFile = URI.create("file:///CombinedFeature.groovy")
        val combinedContent = """
            class CombinedFeature implements Feature1, Feature2 {
                @Override
                String getFeatureName() { return "Combined" }

                @Override
                void feature1Method() { println "F1" }

                @Override
                void feature2Method() { println "F2" }
            }
        """.trimIndent()

        // Compile all files
        compilationService.compile(baseFile, baseContent)
        compilationService.compile(feature1File, feature1Content)
        compilationService.compile(feature2File, feature2Content)
        compilationService.compile(combinedFile, combinedContent)

        // Act: Request definition at 'Feature1' interface reference
        // Line 0, column 42 points to 'Feature1'
        val feature1Defs = definitionProvider.provideDefinitions(combinedFile.toString(), Position(0, 42)).toList()

        // Assert: Should navigate to Feature1 interface
        assertFalse(feature1Defs.isEmpty(), "Should find Feature1 interface")
        assertEquals(feature1File.toString(), feature1Defs[0].uri)

        // Act: Request definition at 'Feature2' interface reference
        // Line 0, column 52 points to 'Feature2'
        val feature2Defs = definitionProvider.provideDefinitions(combinedFile.toString(), Position(0, 52)).toList()

        // Assert: Should navigate to Feature2 interface
        assertFalse(feature2Defs.isEmpty(), "Should find Feature2 interface")
        assertEquals(feature2File.toString(), feature2Defs[0].uri)
    }
}
