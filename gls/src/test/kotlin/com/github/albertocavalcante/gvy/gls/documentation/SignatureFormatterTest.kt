// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.documentation

import org.codehaus.groovy.ast.AnnotationNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.CompileUnit
import org.codehaus.groovy.ast.ConstructorNode
import org.codehaus.groovy.ast.FieldNode
import org.codehaus.groovy.ast.GenericsType
import org.codehaus.groovy.ast.InnerClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.Parameter
import org.codehaus.groovy.ast.expr.AnnotationConstantExpression
import org.codehaus.groovy.ast.expr.ClassExpression
import org.codehaus.groovy.ast.expr.ConstantExpression
import org.codehaus.groovy.ast.expr.ListExpression
import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.Phases
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier

class SignatureFormatterTest {

    @Test
    fun `formatClass does not request a JVM class for a resolved dependency`() {
        val dependency = object : ClassNode("pkg.Outer\$Inner", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE) {
            override fun isResolved(): Boolean = true
            override fun getTypeClass(): Class<*> = error("signature formatting tried to load the dependency")
        }
        assertEquals("public class Inner", SignatureFormatter.formatClass(dependency))
        assertEquals("public class Inner", SignatureFormatter.formatClass(dependency.plainNodeReference))
    }

    @Test
    fun `formatClass retains dollars in declared names`() {
        val unit = CompilationUnit()
        unit.addSource("Names.groovy", "package demo\nclass Dollar\$Part { static class In\$ner {} }")
        unit.compile(Phases.SEMANTIC_ANALYSIS)
        val outer = unit.ast.modules.single().classes.first { it.name == "demo.Dollar\$Part" }
        assertEquals("public class Dollar\$Part", SignatureFormatter.formatClass(outer))
        assertTrue(SignatureFormatter.formatClass(outer.innerClasses.next()).endsWith("class In\$ner"))
    }

    @Test
    fun `formatMethod - simple public method`() {
        val method = MethodNode(
            "greet",
            Modifier.PUBLIC,
            ClassHelper.STRING_TYPE,
            arrayOf(
                Parameter(ClassHelper.STRING_TYPE, "name"),
            ),
            ClassNode.EMPTY_ARRAY,
            null,
        )

        val result = SignatureFormatter.formatMethod(method)
        assertEquals("public String greet(String name)", result)
    }

    @Test
    fun `formatMethod - a constructor is written with its class name and no return type`() {
        val constructor = ConstructorNode(
            Modifier.PUBLIC,
            arrayOf(Parameter(ClassHelper.STRING_TYPE, "name")),
            ClassNode.EMPTY_ARRAY,
            null,
        ).apply { declaringClass = ClassNode("demo.Outer\$Dog", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE) }

        assertEquals("public Dog(String name)", SignatureFormatter.formatMethod(constructor))
    }

    @Test
    fun `formatMethod - a constructor of a nested class or of a class with a dollar in its name`() {
        fun constructorOf(owner: ClassNode) =
            ConstructorNode(Modifier.PUBLIC, Parameter.EMPTY_ARRAY, ClassNode.EMPTY_ARRAY, null)
                .apply { declaringClass = owner }
        val outer = ClassNode("demo.Outer", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val nested = InnerClassNode(outer, "demo.Outer\$Dog", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val dollar = ClassNode("demo.My\$Thing", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        ModuleNode(null as CompileUnit?).addClass(dollar)

        assertEquals("public Dog()", SignatureFormatter.formatMethod(constructorOf(nested)))
        assertEquals("public My\$Thing()", SignatureFormatter.formatMethod(constructorOf(dollar)))
    }

    @Test
    fun `formatMethod - private static method`() {
        val method = MethodNode(
            "calculate",
            Modifier.PRIVATE or Modifier.STATIC,
            ClassHelper.int_TYPE,
            arrayOf(
                Parameter(ClassHelper.int_TYPE, "x"),
                Parameter(ClassHelper.int_TYPE, "y"),
            ),
            ClassNode.EMPTY_ARRAY,
            null,
        )

        val result = SignatureFormatter.formatMethod(method)
        assertEquals("private static int calculate(int x, int y)", result)
    }

    @Test
    fun `formatMethod - protected final method`() {
        val method = MethodNode(
            "process",
            Modifier.PROTECTED or Modifier.FINAL,
            ClassHelper.VOID_TYPE,
            Parameter.EMPTY_ARRAY,
            ClassNode.EMPTY_ARRAY,
            null,
        )

        val result = SignatureFormatter.formatMethod(method)
        assertEquals("protected final void process()", result)
    }

    @Test
    fun `formatMethod - abstract method`() {
        val method = MethodNode(
            "compute",
            Modifier.PUBLIC or Modifier.ABSTRACT,
            ClassHelper.OBJECT_TYPE,
            Parameter.EMPTY_ARRAY,
            ClassNode.EMPTY_ARRAY,
            null,
        )

        val result = SignatureFormatter.formatMethod(method)
        assertEquals("public abstract Object compute()", result)
    }

    @Test
    fun `formatMethod - method with default parameter value`() {
        val param = Parameter(ClassHelper.int_TYPE, "age")
        param.initialExpression = ConstantExpression(25)

        val method = MethodNode(
            "greetUser",
            Modifier.PUBLIC,
            ClassHelper.STRING_TYPE,
            arrayOf(
                Parameter(ClassHelper.STRING_TYPE, "name"),
                param,
            ),
            ClassNode.EMPTY_ARRAY,
            null,
        )

        val result = SignatureFormatter.formatMethod(method)
        assertTrue(result.contains("age = 25"))
    }

    @Test
    fun `formatMethod - method with throws clause`() {
        val method = MethodNode(
            "riskyOperation",
            Modifier.PUBLIC,
            ClassHelper.VOID_TYPE,
            Parameter.EMPTY_ARRAY,
            arrayOf(ClassHelper.make(IllegalArgumentException::class.java)),
            null,
        )

        val result = SignatureFormatter.formatMethod(method)
        assertTrue(result.contains("throws IllegalArgumentException"))
    }

    @Test
    fun `formatMethod - method with multiple exceptions`() {
        val method = MethodNode(
            "dangerousMethod",
            Modifier.PUBLIC,
            ClassHelper.VOID_TYPE,
            Parameter.EMPTY_ARRAY,
            arrayOf(
                ClassHelper.make(IllegalArgumentException::class.java),
                ClassHelper.make(IllegalStateException::class.java),
            ),
            null,
        )

        val result = SignatureFormatter.formatMethod(method)
        assertTrue(result.contains("throws IllegalArgumentException, IllegalStateException"))
    }

    @Test
    fun `formatMethod - generic method with type parameter`() {
        val typeParam = GenericsType(ClassHelper.make("T"))
        val genericType = ClassHelper.make("T")
        genericType.genericsTypes = arrayOf(typeParam)

        val method = MethodNode(
            "identity",
            Modifier.PUBLIC,
            genericType,
            arrayOf(Parameter(genericType, "value")),
            ClassNode.EMPTY_ARRAY,
            null,
        )
        method.genericsTypes = arrayOf(typeParam)

        val result = SignatureFormatter.formatMethod(method)
        assertTrue(result.contains("<T>"))
        assertTrue(result.contains("identity"))
    }

    @Test
    fun `formatMethod - multiline parameters when long`() {
        val method = MethodNode(
            "methodWithManyParameters",
            Modifier.PUBLIC,
            ClassHelper.VOID_TYPE,
            arrayOf(
                Parameter(ClassHelper.STRING_TYPE, "firstParameter"),
                Parameter(ClassHelper.STRING_TYPE, "secondParameter"),
                Parameter(ClassHelper.int_TYPE, "thirdParameter"),
                Parameter(ClassHelper.OBJECT_TYPE, "fourthParameter"),
            ),
            ClassNode.EMPTY_ARRAY,
            null,
        )

        val result = SignatureFormatter.formatMethod(method)
        // Should break to multiple lines
        assertTrue(result.contains("\n    "), "Expected parameters to be on multiple lines")
        assertFalse(
            result.contains("firstParameter, secondParameter"),
            "Expected parameters not to be on a single line",
        )
    }

    @Test
    fun `formatMethod - disable modifiers option`() {
        val method = MethodNode(
            "test",
            Modifier.PUBLIC or Modifier.STATIC,
            ClassHelper.VOID_TYPE,
            Parameter.EMPTY_ARRAY,
            ClassNode.EMPTY_ARRAY,
            null,
        )

        val options = SignatureFormatter.Options(showModifiers = false)
        val result = SignatureFormatter.formatMethod(method, options)
        assertEquals("void test()", result)
    }

    @Test
    fun `formatClass - simple public class`() {
        val classNode = ClassNode("MyClass", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)

        val result = SignatureFormatter.formatClass(classNode)
        assertEquals("public class MyClass", result)
    }

    @Test
    fun `formatClass - interface`() {
        val classNode = ClassHelper.make(Runnable::class.java)

        val result = SignatureFormatter.formatClass(classNode)
        assertTrue(result.contains("interface Runnable"))
    }

    @Test
    fun `formatClass - abstract class`() {
        val classNode = ClassNode("AbstractClass", Modifier.PUBLIC or Modifier.ABSTRACT, ClassHelper.OBJECT_TYPE)

        val result = SignatureFormatter.formatClass(classNode)
        assertTrue(result.contains("abstract"))
        assertTrue(result.contains("class AbstractClass"))
    }

    @Test
    fun `formatClass - enum class`() {
        // Use an actual enum class
        val classNode = ClassHelper.make(Thread.State::class.java)

        val result = SignatureFormatter.formatClass(classNode)
        assertTrue(result.contains("enum"))
    }

    @Test
    fun `formatClass - class with superclass`() {
        val superClass = ClassHelper.make(ArrayList::class.java)
        val classNode = ClassNode("MyList", Modifier.PUBLIC, superClass)

        val result = SignatureFormatter.formatClass(classNode)
        assertTrue(result.contains("extends ArrayList"))
    }

    @Test
    fun `formatClass - class with interfaces`() {
        val classNode = ClassNode("MyClass", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        classNode.setInterfaces(
            arrayOf(ClassHelper.make(Runnable::class.java), ClassHelper.make(Cloneable::class.java)),
        )

        val result = SignatureFormatter.formatClass(classNode)
        assertTrue(result.contains("implements Runnable, Cloneable"))
    }

    @Test
    fun `formatClass - class with superclass and interfaces`() {
        val superClass = ClassHelper.make(ArrayList::class.java)
        val classNode = ClassNode("MyList", Modifier.PUBLIC, superClass)
        classNode.setInterfaces(arrayOf(ClassHelper.make(Cloneable::class.java)))

        val result = SignatureFormatter.formatClass(classNode)
        assertTrue(result.contains("extends ArrayList"))
        assertTrue(result.contains("implements Cloneable"))
    }

    @Test
    fun `formatClass - generic class with type parameters`() {
        // Use List<E> as an example of a generic class
        val classNode = ClassHelper.LIST_TYPE

        val result = SignatureFormatter.formatClass(classNode)
        // Should contain List and generic parameter E
        assertTrue(result.contains("List"))
    }

    @Test
    fun `formatClass - generic class with bounded type parameter`() {
        // Use Comparable<T> which has a bounded type parameter
        val classNode = ClassHelper.make(Comparable::class.java)

        val result = SignatureFormatter.formatClass(classNode)
        assertTrue(result.contains("Comparable"))
    }

    @Test
    fun `formatField - public field`() {
        val classNode = ClassNode("Owner", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val field = FieldNode("name", Modifier.PUBLIC, ClassHelper.STRING_TYPE, classNode, null)

        val result = SignatureFormatter.formatField(field)
        assertEquals("public String name", result)
    }

    @Test
    fun `formatField - private static final field`() {
        val classNode = ClassNode("Owner", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val field = FieldNode(
            "CONSTANT",
            Modifier.PRIVATE or Modifier.STATIC or Modifier.FINAL,
            ClassHelper.int_TYPE,
            classNode,
            null,
        )

        val result = SignatureFormatter.formatField(field)
        assertTrue(result.contains("private static final"))
        assertTrue(result.contains("int CONSTANT"))
    }

    @Test
    fun `formatField - field with initial value`() {
        val classNode = ClassNode("Owner", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val field = FieldNode("count", Modifier.PRIVATE, ClassHelper.int_TYPE, classNode, ConstantExpression(0))

        val result = SignatureFormatter.formatField(field)
        assertTrue(result.contains("count = 0"))
    }

    @Test
    fun `formatField - volatile field`() {
        val classNode = ClassNode("Owner", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val field = FieldNode("flag", Modifier.VOLATILE, ClassHelper.boolean_TYPE, classNode, null)

        val result = SignatureFormatter.formatField(field)
        assertTrue(result.contains("volatile"))
        assertTrue(result.contains("boolean flag"))
    }

    @Test
    fun `formatParameter - simple parameter`() {
        val param = Parameter(ClassHelper.STRING_TYPE, "text")

        val result = SignatureFormatter.formatParameter(param)
        assertEquals("String text", result)
    }

    @Test
    fun `formatParameter - parameter with default value`() {
        val param = Parameter(ClassHelper.int_TYPE, "count")
        param.initialExpression = ConstantExpression(10)

        val result = SignatureFormatter.formatParameter(param)
        assertEquals("int count = 10", result)
    }

    @Test
    fun `formatParameter preserves quoted string default values`() {
        val param = Parameter(ClassHelper.STRING_TYPE, "currency", ConstantExpression("USD"))

        assertEquals("String currency = 'USD'", SignatureFormatter.formatParameter(param))
    }

    @Test
    fun `formatParameter - disable default values option`() {
        val param = Parameter(ClassHelper.int_TYPE, "count")
        param.initialExpression = ConstantExpression(10)

        val options = SignatureFormatter.Options(showDefaultValues = false)
        val result = SignatureFormatter.formatParameter(param, options)
        assertEquals("int count", result)
    }

    @Test
    fun `formatMethod - package-private method has no modifier`() {
        val method = MethodNode(
            "packageMethod",
            0, // no modifiers = package-private
            ClassHelper.VOID_TYPE,
            Parameter.EMPTY_ARRAY,
            ClassNode.EMPTY_ARRAY,
            null,
        )

        val result = SignatureFormatter.formatMethod(method)
        // Should just have "void packageMethod()" without any access modifier
        assertTrue(result.startsWith("void packageMethod()") || result.trim() == "void packageMethod()")
    }

    @Test
    fun `formatClass - nested class names`() {
        val classNode = ClassNode("com.example.OuterClass\$InnerClass", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)

        val result = SignatureFormatter.formatClass(classNode)
        // Should show the simple name without package
        assertEquals("public class InnerClass", result)
    }

    @Test
    fun `formatMethod - synchronized method`() {
        val method = MethodNode(
            "threadSafeMethod",
            Modifier.PUBLIC or Modifier.SYNCHRONIZED,
            ClassHelper.VOID_TYPE,
            Parameter.EMPTY_ARRAY,
            ClassNode.EMPTY_ARRAY,
            null,
        )

        val result = SignatureFormatter.formatMethod(method)
        assertTrue(result.contains("synchronized"))
    }

    @Test
    fun `formatMethod - disable throws option`() {
        val method = MethodNode(
            "throwingMethod",
            Modifier.PUBLIC,
            ClassHelper.VOID_TYPE,
            Parameter.EMPTY_ARRAY,
            arrayOf(ClassHelper.make(Exception::class.java)),
            null,
        )

        val options = SignatureFormatter.Options(showThrows = false)
        val result = SignatureFormatter.formatMethod(method, options)
        assertTrue(!result.contains("throws"))
    }

    @Test
    fun `formatMethod - force single line parameters`() {
        val method = MethodNode(
            "methodWithManyParameters",
            Modifier.PUBLIC,
            ClassHelper.VOID_TYPE,
            arrayOf(
                Parameter(ClassHelper.STRING_TYPE, "first"),
                Parameter(ClassHelper.STRING_TYPE, "second"),
                Parameter(ClassHelper.STRING_TYPE, "third"),
            ),
            ClassNode.EMPTY_ARRAY,
            null,
        )

        val options = SignatureFormatter.Options(multilineParams = false)
        val result = SignatureFormatter.formatMethod(method, options)
        // Should not contain newlines in parameters
        assertTrue(!result.contains("\n    String"))
    }

    @Test
    fun `formatClass formats annotation definitions without abstract or implements Annotation`() {
        val unit = CompilationUnit()
        unit.addSource("Marker.groovy", "package demo\n@interface Marker {}")
        unit.compile(Phases.SEMANTIC_ANALYSIS)
        val marker = unit.ast.modules.single().classes.single { it.name == "demo.Marker" }

        assertEquals("public @interface Marker", SignatureFormatter.formatClass(marker))
    }

    @Test
    fun `formatClass formats enums without extends Enum`() {
        val unit = CompilationUnit()
        unit.addSource("Color.groovy", "package demo\nenum Color { RED, GREEN }")
        unit.compile(Phases.SEMANTIC_ANALYSIS)
        val color = unit.ast.modules.single().classes.single { it.name == "demo.Color" }

        val formatted = SignatureFormatter.formatClass(color)
        assertEquals("public enum Color", formatted)
        assertFalse(formatted.contains("extends Enum"), formatted)
    }

    @Test
    fun `formatField preserves quoted string initial value`() {
        val unit = CompilationUnit()
        unit.addSource("Release.groovy", "class Release { static final String KIND = 'final release' }")
        unit.compile(Phases.SEMANTIC_ANALYSIS)
        val release = unit.ast.modules.single().classes.single { it.name == "Release" }
        val kindField = release.getField("KIND")

        val formatted = SignatureFormatter.formatField(kindField)
        assertTrue(formatted.contains("KIND = 'final release'"), formatted)
    }

    @Test
    fun `omitDefaultPublic strips public while preserving non-default modifiers`() {
        val options = SignatureFormatter.Options(maxLineLength = 56, omitDefaultPublic = true)
        val owner = ClassNode("demo.Sample", Modifier.PUBLIC or Modifier.ABSTRACT, ClassHelper.OBJECT_TYPE)
        val publicStaticMethod = MethodNode(
            "compute",
            Modifier.PUBLIC or Modifier.STATIC,
            ClassHelper.int_TYPE,
            arrayOf(Parameter(ClassHelper.STRING_TYPE, "input")),
            ClassNode.EMPTY_ARRAY,
            null,
        )
        val privateField = FieldNode(
            "secret",
            Modifier.PRIVATE or Modifier.FINAL,
            ClassHelper.STRING_TYPE,
            owner,
            null,
        )
        val publicField = FieldNode("count", Modifier.PUBLIC, ClassHelper.int_TYPE, owner, null)

        assertEquals("abstract class Sample", SignatureFormatter.formatClass(owner, options))
        assertEquals("static int compute(String input)", SignatureFormatter.formatMethod(publicStaticMethod, options))
        assertEquals("private final String secret", SignatureFormatter.formatField(privateField, options))
        assertEquals("int count", SignatureFormatter.formatField(publicField, options))
    }

    @Test
    fun `maxLineLength 56 wraps method parameters that exceed 56 characters`() {
        val options = SignatureFormatter.Options(maxLineLength = 56, omitDefaultPublic = true)
        val method = MethodNode(
            "transferFunds",
            Modifier.PUBLIC,
            ClassHelper.boolean_TYPE,
            arrayOf(
                Parameter(ClassHelper.STRING_TYPE, "sourceAccount"),
                Parameter(ClassHelper.STRING_TYPE, "targetAccount"),
            ),
            ClassNode.EMPTY_ARRAY,
            null,
        )

        val formatted = SignatureFormatter.formatMethod(method, options)
        assertTrue(formatted.contains("\n    String sourceAccount,"), formatted)
        assertTrue(formatted.contains("\n    String targetAccount\n)"), formatted)
    }

    @Test
    fun `formatClass omits classfile ACC_SUPER bit as synchronized while keeping method synchronized`() {
        // Classfile ACC_SUPER (0x0020) shares its bit value with Modifier.SYNCHRONIZED.
        val binaryWithSuper = ClassNode(
            "java.lang.System",
            Modifier.PUBLIC or Modifier.FINAL or Modifier.SYNCHRONIZED,
            ClassHelper.OBJECT_TYPE,
        )
        assertEquals("public final class System", SignatureFormatter.formatClass(binaryWithSuper))
        assertFalse(SignatureFormatter.formatClass(ClassHelper.make(System::class.java)).contains("synchronized"))

        val syncMethod = MethodNode(
            "syncOp",
            Modifier.PUBLIC or Modifier.SYNCHRONIZED,
            ClassHelper.VOID_TYPE,
            Parameter.EMPTY_ARRAY,
            ClassNode.EMPTY_ARRAY,
            null,
        )
        assertEquals("public synchronized void syncOp()", SignatureFormatter.formatMethod(syncMethod))
    }

    @Test
    fun `formatClass emits extends for interfaces extending one or more parent interfaces`() {
        val singleParent = ClassNode(
            "demo.Shape",
            Modifier.PUBLIC or Modifier.INTERFACE or Modifier.ABSTRACT,
            ClassHelper.OBJECT_TYPE,
            arrayOf(ClassHelper.make(java.io.Serializable::class.java)),
            null,
        )
        assertEquals("public interface Shape extends Serializable", SignatureFormatter.formatClass(singleParent))

        val multiParent = ClassNode(
            "demo.Combined",
            Modifier.PUBLIC or Modifier.INTERFACE or Modifier.ABSTRACT,
            ClassHelper.OBJECT_TYPE,
            arrayOf(
                ClassHelper.make(Runnable::class.java),
                ClassHelper.make(java.io.Serializable::class.java),
            ),
            null,
        )
        assertEquals(
            "public interface Combined extends Runnable, Serializable",
            SignatureFormatter.formatClass(multiParent),
        )
    }

    @Test
    fun `formatClass quotes string and list-of-string annotation values while keeping numbers and classes valid`() {
        val classNode = ClassNode("demo.Legacy", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val deprecated = AnnotationNode(ClassHelper.make("java.lang.Deprecated")).apply {
            addMember("since", ConstantExpression("1.0"))
            addMember("forRemoval", ConstantExpression(true))
        }
        val suppress = AnnotationNode(ClassHelper.make("java.lang.SuppressWarnings")).apply {
            addMember("value", ListExpression(listOf(ConstantExpression("A"), ConstantExpression("B"))))
        }
        val custom = AnnotationNode(ClassHelper.make("demo.Meta")).apply {
            addMember("priority", ConstantExpression(10))
            addMember("target", ClassExpression(ClassHelper.STRING_TYPE))
        }
        classNode.addAnnotation(deprecated)
        classNode.addAnnotation(suppress)
        classNode.addAnnotation(custom)

        val formatted = SignatureFormatter.formatClass(classNode)
        assertEquals(
            "@Deprecated(since = '1.0', forRemoval = true)\n" +
                "@SuppressWarnings(value = ['A', 'B'])\n" +
                "@Meta(priority = 10, target = String)\n" +
                "public class Legacy",
            formatted,
        )
    }

    @Test
    fun `formatClass quotes char and recursively formats nested annotation member values`() {
        val classNode = ClassNode("demo.Configured", Modifier.PUBLIC, ClassHelper.OBJECT_TYPE)
        val innerA = AnnotationNode(ClassHelper.make("demo.Inner")).apply {
            addMember("name", ConstantExpression("a"))
            addMember("sep", ConstantExpression('\''))
        }
        val innerB = AnnotationNode(ClassHelper.make("demo.Inner")).apply {
            addMember("name", ConstantExpression("b"))
        }
        val outer = AnnotationNode(ClassHelper.make("demo.Outer")).apply {
            addMember("delimiter", ConstantExpression(','))
            addMember("primary", AnnotationConstantExpression(innerA))
            addMember(
                "items",
                ListExpression(listOf(AnnotationConstantExpression(innerA), AnnotationConstantExpression(innerB))),
            )
        }
        classNode.addAnnotation(outer)

        val formatted = SignatureFormatter.formatClass(classNode)
        assertEquals(
            "@Outer(delimiter = ',', primary = @Inner(name = 'a', sep = '\\''), " +
                "items = [@Inner(name = 'a', sep = '\\''), @Inner(name = 'b')])\n" +
                "public class Configured",
            formatted,
        )
    }

    @Test
    fun `formatClass formats enum implementing interface with constant-specific body without abstract`() {
        val unit = CompilationUnit()
        unit.addSource(
            "Color.groovy",
            """
            package demo
            enum Color implements Runnable {
                RED {
                    void run() {}
                }
            }
            """.trimIndent(),
        )
        unit.compile(Phases.SEMANTIC_ANALYSIS)
        val color = unit.ast.modules.single().classes.single { it.name == "demo.Color" }
        // Ensure ACC_SUPER bit is also stripped alongside ACC_ABSTRACT/ACC_FINAL on enums.
        color.modifiers = color.modifiers or Modifier.SYNCHRONIZED

        assertEquals("public enum Color implements Runnable", SignatureFormatter.formatClass(color))
    }
}
