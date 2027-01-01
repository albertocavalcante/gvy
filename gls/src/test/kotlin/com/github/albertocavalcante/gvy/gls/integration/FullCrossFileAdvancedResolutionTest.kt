// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.integration

import com.github.albertocavalcante.gvy.gls.compilation.GroovyCompilationService
import com.github.albertocavalcante.gvy.gls.providers.completion.CompletionProvider
import com.github.albertocavalcante.gvy.gls.providers.definition.DefinitionProvider
import com.github.albertocavalcante.gvy.gls.providers.definition.provideDefinitions
import com.github.albertocavalcante.gvy.semantics.native.ClasspathTypeLookup
import com.github.albertocavalcante.gvy.semantics.native.GroovySemantics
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Phase -2: Comprehensive FAILING integration tests for advanced cross-file semantic resolution.
 *
 * Covers type inference across files, star/static/aliased imports, cross-file completion,
 * and multi-file/inner-class/override resolution scenarios.
 */
class FullCrossFileAdvancedResolutionTest {

    private lateinit var compilationService: GroovyCompilationService
    private lateinit var definitionProvider: DefinitionProvider
    private lateinit var semantics: GroovySemantics

    @BeforeEach
    fun setUp() {
        compilationService = GroovyCompilationService()
        definitionProvider = DefinitionProvider(compilationService)
        semantics = GroovySemantics(ClasspathTypeLookup.jre())
    }

    @AfterEach
    fun tearDown() {
        compilationService.clearCaches()
    }

    // ==========================================================================
    // Category 3: Type Inference Across Files
    // ==========================================================================

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `infer type from cross-file method return`(): Unit = runTest {
        // Setup: DataProvider returns DataModel from another file
        val modelFile = URI.create("file:///DataModel.groovy")
        val modelContent = """
            class DataModel {
                String value
                int count
            }
        """.trimIndent()

        val providerFile = URI.create("file:///DataProvider.groovy")
        val providerContent = """
            class DataProvider {
                DataModel getData() {
                    return new DataModel(value: "test", count: 42)
                }
            }
        """.trimIndent()

        val consumerFile = URI.create("file:///DataConsumer.groovy")
        val consumerContent = """
            class DataConsumer {
                def process(DataProvider provider) {
                    def data = provider.getData()
                    return data.value
                }
            }
        """.trimIndent()

        // Compile all files
        compilationService.compile(modelFile, modelContent)
        compilationService.compile(providerFile, providerContent)
        compilationService.compile(consumerFile, consumerContent)

        // Act: Request definition at 'value' field access on inferred type
        // Line 3, column 28 points to 'value' in data.value
        val definitions = definitionProvider.provideDefinitions(consumerFile.toString(), Position(3, 28)).toList()

        // Assert: Should resolve to DataModel.value field through type inference
        assertFalse(definitions.isEmpty(), "Should find field via cross-file type inference")
        assertEquals(modelFile.toString(), definitions[0].uri)
        assertEquals(1, definitions[0].range.start.line)
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `infer type from cross-file field`(): Unit = runTest {
        // Setup: Repository has field of type from another file
        val entityFile = URI.create("file:///UserEntity.groovy")
        val entityContent = """
            class UserEntity {
                String username
                String email
            }
        """.trimIndent()

        val repoFile = URI.create("file:///UserRepository.groovy")
        val repoContent = """
            class UserRepository {
                UserEntity currentUser

                def getUsername() {
                    return currentUser.username
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(entityFile, entityContent)
        compilationService.compile(repoFile, repoContent)

        // Act: Request definition at 'username' field access
        // Line 4, column 36 points to 'username' in currentUser.username
        val definitions = definitionProvider.provideDefinitions(repoFile.toString(), Position(4, 36)).toList()

        // Assert: Should resolve to UserEntity.username through field type
        assertFalse(definitions.isEmpty(), "Should find field via cross-file field type")
        assertEquals(entityFile.toString(), definitions[0].uri)
        assertEquals(1, definitions[0].range.start.line)
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `generic type parameter resolution across files`(): Unit = runTest {
        // Setup: Generic Container class, concrete usage in another file
        val containerFile = URI.create("file:///Container.groovy")
        val containerContent = """
            class Container<T> {
                T value

                T getValue() { return value }
                void setValue(T val) { value = val }
            }
        """.trimIndent()

        val itemFile = URI.create("file:///Item.groovy")
        val itemContent = """
            class Item {
                String name
                int id
            }
        """.trimIndent()

        val usageFile = URI.create("file:///ContainerUsage.groovy")
        val usageContent = """
            class ContainerUsage {
                Container<Item> itemContainer

                def getItemName() {
                    def item = itemContainer.getValue()
                    return item.name
                }
            }
        """.trimIndent()

        // Compile all files
        compilationService.compile(containerFile, containerContent)
        compilationService.compile(itemFile, itemContent)
        compilationService.compile(usageFile, usageContent)

        // Act: Request definition at 'name' field on generic type
        // Line 5, column 28 points to 'name' in item.name
        val definitions = definitionProvider.provideDefinitions(usageFile.toString(), Position(5, 28)).toList()

        // Assert: Should resolve to Item.name through generic type resolution
        assertFalse(definitions.isEmpty(), "Should resolve field through generic type parameter")
        assertEquals(itemFile.toString(), definitions[0].uri)
        assertEquals(1, definitions[0].range.start.line)
    }

    // ==========================================================================
    // Category 4: Import Resolution
    // ==========================================================================

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `star import resolution`(): Unit = runTest {
        // Setup: Package with multiple classes, star import
        val class1File = URI.create("file:///models/Person.groovy")
        val class1Content = """
            package models

            class Person {
                String name
            }
        """.trimIndent()

        val class2File = URI.create("file:///models/Address.groovy")
        val class2Content = """
            package models

            class Address {
                String street
            }
        """.trimIndent()

        val usageFile = URI.create("file:///UserService.groovy")
        val usageContent = """
            import models.*

            class UserService {
                def createUser() {
                    return new Person()
                }
            }
        """.trimIndent()

        // Compile all files
        compilationService.compile(class1File, class1Content)
        compilationService.compile(class2File, class2Content)
        compilationService.compile(usageFile, usageContent)

        // Act: Request definition at 'Person' class usage
        // Line 4, column 28 points to 'Person'
        val definitions = definitionProvider.provideDefinitions(usageFile.toString(), Position(4, 28)).toList()

        // Assert: Should resolve through star import
        assertFalse(definitions.isEmpty(), "Should resolve class through star import")
        assertEquals(class1File.toString(), definitions[0].uri)
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `static import resolution`(): Unit = runTest {
        // Setup: Utility class with static methods, static import
        val utilFile = URI.create("file:///StringUtils.groovy")
        val utilContent = """
            class StringUtils {
                static String capitalize(String input) {
                    return input ? input[0].toUpperCase() + input.substring(1) : ""
                }

                static String reverse(String input) {
                    return input?.reverse() ?: ""
                }
            }
        """.trimIndent()

        val usageFile = URI.create("file:///TextProcessor.groovy")
        val usageContent = """
            import static StringUtils.capitalize
            import static StringUtils.reverse

            class TextProcessor {
                def process(String text) {
                    def cap = capitalize(text)
                    def rev = reverse(text)
                    return [cap, rev]
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(utilFile, utilContent)
        compilationService.compile(usageFile, usageContent)

        // Act: Request definition at 'capitalize' method call
        // Line 5, column 26 points to 'capitalize'
        val capDefs = definitionProvider.provideDefinitions(usageFile.toString(), Position(5, 26)).toList()

        // Assert: Should resolve through static import
        assertFalse(capDefs.isEmpty(), "Should resolve method through static import")
        assertEquals(utilFile.toString(), capDefs[0].uri)
        assertEquals(1, capDefs[0].range.start.line)

        // Act: Request definition at 'reverse' method call
        // Line 6, column 26 points to 'reverse'
        val revDefs = definitionProvider.provideDefinitions(usageFile.toString(), Position(6, 26)).toList()

        // Assert: Should resolve through static import
        assertFalse(revDefs.isEmpty(), "Should resolve method through static import")
        assertEquals(utilFile.toString(), revDefs[0].uri)
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `aliased import resolution`(): Unit = runTest {
        // Setup: Class with alias import
        val originalFile = URI.create("file:///com/example/LongClassName.groovy")
        val originalContent = """
            package com.example

            class LongClassName {
                String value

                static void staticMethod() {
                    println "Static method"
                }
            }
        """.trimIndent()

        val usageFile = URI.create("file:///ShortUsage.groovy")
        val usageContent = """
            import com.example.LongClassName as Short

            class ShortUsage {
                def useShort() {
                    def instance = new Short()
                    return instance.value
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(originalFile, originalContent)
        compilationService.compile(usageFile, usageContent)

        // Act: Request definition at 'Short' (aliased class) usage
        // Line 4, column 36 points to 'Short'
        val definitions = definitionProvider.provideDefinitions(usageFile.toString(), Position(4, 36)).toList()

        // Assert: Should resolve through alias to original class
        assertFalse(definitions.isEmpty(), "Should resolve class through alias import")
        assertEquals(originalFile.toString(), definitions[0].uri)
    }

    // ==========================================================================
    // Category 5: Completion Across Files
    // ==========================================================================

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `complete methods from cross-file type`(): Unit = runTest {
        // Setup: Service class in one file, usage in another
        val serviceFile = URI.create("file:///EmailService.groovy")
        val serviceContent = """
            class EmailService {
                void sendEmail(String to, String subject) {
                    println "Sending email to ${'$'}to"
                }

                void sendBulkEmail(List<String> recipients) {
                    println "Sending bulk email"
                }

                String getSmtpServer() {
                    return "smtp.example.com"
                }
            }
        """.trimIndent()

        val usageFile = URI.create("file:///NotificationService.groovy")
        val usageContent = """
            class NotificationService {
                EmailService emailService

                def notify(String recipient) {
                    emailService.
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(serviceFile, serviceContent)
        compilationService.compile(usageFile, usageContent)

        // Act: Request completions at 'emailService.' (after the dot)
        // Line 4, column 33 is right after the dot
        val completions = CompletionProvider.getContextualCompletions(
            usageFile.toString(),
            4,
            33,
            compilationService,
            semantics,
            usageContent,
        )

        // Assert: Should suggest methods from EmailService
        val labels = completions.map { it.label }
        assertTrue(labels.contains("sendEmail"), "Should suggest sendEmail method")
        assertTrue(labels.contains("sendBulkEmail"), "Should suggest sendBulkEmail method")
        assertTrue(labels.contains("getSmtpServer"), "Should suggest getSmtpServer method")
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `complete inherited members from parent in different file`(): Unit = runTest {
        // Setup: Base class in one file, child class in another
        val baseFile = URI.create("file:///BaseController.groovy")
        val baseContent = """
            class BaseController {
                protected void render(String view) {
                    println "Rendering ${'$'}view"
                }

                protected void redirect(String url) {
                    println "Redirecting to ${'$'}url"
                }

                protected String getSession() {
                    return "session-id"
                }
            }
        """.trimIndent()

        val childFile = URI.create("file:///UserController.groovy")
        val childContent = """
            class UserController extends BaseController {
                def index() {
                    this.
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(baseFile, baseContent)
        compilationService.compile(childFile, childContent)

        // Act: Request completions at 'this.' inside child class
        // Line 2, column 25 is right after the dot
        val completions = CompletionProvider.getContextualCompletions(
            childFile.toString(),
            2,
            25,
            compilationService,
            semantics,
            childContent,
        )

        // Assert: Should suggest inherited methods from BaseController
        val labels = completions.map { it.label }
        assertTrue(labels.contains("render"), "Should suggest inherited render method")
        assertTrue(labels.contains("redirect"), "Should suggest inherited redirect method")
        assertTrue(labels.contains("getSession"), "Should suggest inherited getSession method")
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `complete static members from other file`(): Unit = runTest {
        // Setup: Utility class with static members
        val utilFile = URI.create("file:///MathUtils.groovy")
        val utilContent = """
            class MathUtils {
                static final double PI = 3.14159
                static final double E = 2.71828

                static int add(int a, int b) {
                    return a + b
                }

                static int multiply(int a, int b) {
                    return a * b
                }
            }
        """.trimIndent()

        val usageFile = URI.create("file:///Calculator.groovy")
        val usageContent = """
            class Calculator {
                def calculate() {
                    MathUtils.
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(utilFile, utilContent)
        compilationService.compile(usageFile, usageContent)

        // Act: Request completions at 'MathUtils.' (after the dot)
        // Line 2, column 30 is right after the dot
        val completions = CompletionProvider.getContextualCompletions(
            usageFile.toString(),
            2,
            30,
            compilationService,
            semantics,
            usageContent,
        )

        // Assert: Should suggest static members from MathUtils
        val labels = completions.map { it.label }
        assertTrue(labels.contains("PI"), "Should suggest static field PI")
        assertTrue(labels.contains("E"), "Should suggest static field E")
        assertTrue(labels.contains("add"), "Should suggest static method add")
        assertTrue(labels.contains("multiply"), "Should suggest static method multiply")
    }

    // ==========================================================================
    // Additional Edge Cases and Complex Scenarios
    // ==========================================================================

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `resolve through multiple file dependencies`(): Unit = runTest {
        // Setup: Chain of dependencies: A -> B -> C
        val fileC = URI.create("file:///CoreModel.groovy")
        val contentC = """
            class CoreModel {
                String coreValue
            }
        """.trimIndent()

        val fileB = URI.create("file:///MiddleLayer.groovy")
        val contentB = """
            class MiddleLayer {
                CoreModel model

                def getCoreValue() {
                    return model.coreValue
                }
            }
        """.trimIndent()

        val fileA = URI.create("file:///TopLayer.groovy")
        val contentA = """
            class TopLayer {
                MiddleLayer middle

                def processValue() {
                    def value = middle.getCoreValue()
                    return value
                }
            }
        """.trimIndent()

        // Compile all files
        compilationService.compile(fileC, contentC)
        compilationService.compile(fileB, contentB)
        compilationService.compile(fileA, contentA)

        // Act: Request definition at 'getCoreValue' in TopLayer
        // Line 4, column 38 points to 'getCoreValue'
        val definitions = definitionProvider.provideDefinitions(fileA.toString(), Position(4, 38)).toList()

        // Assert: Should resolve through dependency chain
        assertFalse(definitions.isEmpty(), "Should resolve through multiple file dependencies")
        assertEquals(fileB.toString(), definitions[0].uri)
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `resolve inner class from different file`(): Unit = runTest {
        // Setup: Outer class with inner class, usage in another file
        val outerFile = URI.create("file:///OuterClass.groovy")
        val outerContent = """
            class OuterClass {
                String outerField

                static class InnerClass {
                    String innerField
                }
            }
        """.trimIndent()

        val usageFile = URI.create("file:///InnerUsage.groovy")
        val usageContent = """
            class InnerUsage {
                def createInner() {
                    return new OuterClass.InnerClass()
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(outerFile, outerContent)
        compilationService.compile(usageFile, usageContent)

        // Act: Request definition at 'InnerClass'
        // Line 2, column 41 points to 'InnerClass'
        val definitions = definitionProvider.provideDefinitions(usageFile.toString(), Position(2, 41)).toList()

        // Assert: Should resolve to inner class definition
        assertFalse(definitions.isEmpty(), "Should resolve inner class from different file")
        assertEquals(outerFile.toString(), definitions[0].uri)
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `workspace-wide class resolution without explicit import`(): Unit = runTest {
        // Setup: Classes in same package, no explicit import needed
        val model1File = URI.create("file:///com/example/User.groovy")
        val model1Content = """
            package com.example

            class User {
                String name
            }
        """.trimIndent()

        val model2File = URI.create("file:///com/example/UserService.groovy")
        val model2Content = """
            package com.example

            class UserService {
                def getUser() {
                    return new User()
                }
            }
        """.trimIndent()

        // Compile both files
        compilationService.compile(model1File, model1Content)
        compilationService.compile(model2File, model2Content)

        // Act: Request definition at 'User' (no import, same package)
        // Line 4, column 28 points to 'User'
        val definitions = definitionProvider.provideDefinitions(model2File.toString(), Position(4, 28)).toList()

        // Assert: Should resolve within same package without import
        assertFalse(definitions.isEmpty(), "Should resolve class in same package without import")
        assertEquals(model1File.toString(), definitions[0].uri)
    }

    @Test
    @Disabled("Phase -2: TDD - Expected to FAIL initially")
    fun `resolve overridden method to both parent and child implementations`(): Unit = runTest {
        // Setup: Parent method, child overrides it
        val parentFile = URI.create("file:///Animal.groovy")
        val parentContent = """
            class Animal {
                String makeSound() {
                    return "Some sound"
                }
            }
        """.trimIndent()

        val childFile = URI.create("file:///Dog.groovy")
        val childContent = """
            class Dog extends Animal {
                @Override
                String makeSound() {
                    return "Woof"
                }
            }
        """.trimIndent()

        val usageFile = URI.create("file:///AnimalTest.groovy")
        val usageContent = """
            class AnimalTest {
                def test() {
                    Dog dog = new Dog()
                    return dog.makeSound()
                }
            }
        """.trimIndent()

        // Compile all files
        compilationService.compile(parentFile, parentContent)
        compilationService.compile(childFile, childContent)
        compilationService.compile(usageFile, usageContent)

        // Act: Request definition at 'makeSound' call on Dog instance
        // Line 3, column 31 points to 'makeSound'
        val definitions = definitionProvider.provideDefinitions(usageFile.toString(), Position(3, 31)).toList()

        // Assert: Should resolve to child's overridden method (type-aware resolution)
        assertFalse(definitions.isEmpty(), "Should resolve overridden method")
        assertNotNull(
            definitions.find { it.uri == childFile.toString() },
            "Should include child class implementation",
        )
    }
}
