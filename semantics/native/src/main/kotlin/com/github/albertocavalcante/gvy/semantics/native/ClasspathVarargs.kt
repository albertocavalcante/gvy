// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.gvy.semantics.QualifiedClassName
import groovy.lang.GroovyObject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Opcodes
import java.lang.reflect.Executable

/**
 * A reflected method's or constructor's parameter types as source writes them, with [render] formatting
 * each class: the last renders as `Component...` when [isDeclaredVarargs], every other one as is
 * (`int[]` stays an array). The classpath counterpart of [displayType] (#1418).
 */
fun Executable.displayParameterTypes(render: (Class<*>) -> String = Class<*>::getSimpleName): List<String> {
    val types = parameterTypes
    val varargs = isDeclaredVarargs()
    return types.mapIndexed { index, type ->
        if (varargs && type.isArray && index == types.lastIndex) render(type.componentType) + "..." else render(type)
    }
}

/**
 * Whether source declared the last parameter `Type...`. The JVM varargs flag says so for Java, Kotlin
 * and other compilers, but Groovy sets it on every trailing array parameter, so a Groovy-compiled
 * declaring class reads as not varargs: an explicit `String[]` stays an array, and a Groovy
 * `String...` shows as `String[]` too, since its bytecode is the same.
 */
fun Executable.isDeclaredVarargs(): Boolean = isVarArgs && !GROOVY_COMPILED.get(declaringClass)

/**
 * Groovy-compiled classes are GroovyObjects (including `@CompileStatic` ones), traits carry `@Trait`,
 * and plain interfaces carry only their bytecode `SourceFile` attribute. The last two are read from the
 * class file, once per class: asking the class for its annotations would make the JDK build every one of
 * them, which initialises the enums their members name, and that is code from the user's class path.
 */
private val GROOVY_COMPILED = object : ClassValue<Boolean>() {
    override fun computeValue(type: Class<*>): Boolean = GroovyObject::class.java.isAssignableFrom(type) ||
        classFileFacts(type).let { it.isTrait || it.sourceFile?.endsWith(GROOVY_SOURCE) == true }
}

private val logger = KotlinLogging.logger {}
private const val GROOVY_SOURCE = ".groovy"
private const val TRAIT_DESCRIPTOR = "Lgroovy/transform/Trait;"

/** What the class file says about a class: its `SourceFile` attribute and whether it carries `@Trait`. */
private class ClassFileFacts(val sourceFile: String?, val isTrait: Boolean)

private val NO_FACTS = ClassFileFacts(sourceFile = null, isTrait = false)

/**
 * The facts of [type]'s class file, or none when the bytes are unavailable (classes defined in memory) or
 * unreadable (a class file newer than ASM supports, or malformed bytes, which ASM reports as assorted
 * runtime exceptions such as `ArrayIndexOutOfBoundsException`): such classes then read as not Groovy, and
 * the answer is cached like any other so a bad class costs one parse, not one per call.
 */
@Suppress("TooGenericExceptionCaught") // ASM's failure modes on user-classpath bytes are unbounded
private fun classFileFacts(type: Class<*>): ClassFileFacts = try {
    type.getResourceAsStream("/" + QualifiedClassName(type.name).toInternal().value + ".class")?.use { input ->
        var source: String? = null
        var trait = false
        ClassReader(input).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitSource(file: String?, debug: String?) {
                    source = file
                }

                override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor? {
                    if (descriptor == TRAIT_DESCRIPTOR) trait = true
                    return null
                }
            },
            ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES,
        )
        ClassFileFacts(source, trait)
    } ?: NO_FACTS
} catch (e: Exception) {
    logger.debug(e) { "Could not inspect class file metadata for ${type.name}" }
    NO_FACTS
}
