// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import groovyjarjarasm.asm.ClassWriter
import groovyjarjarasm.asm.Opcodes
import java.lang.annotation.ElementType
import java.lang.annotation.RetentionPolicy
import java.nio.file.Files
import java.nio.file.Path

/**
 * The server's own declarations of the Jenkins Pipeline annotations that a pipeline script names without a plugin on
 * its class path, for the later-phase compile of Jenkins-profile files ([AnalysisCompileProfile.JenkinsPipeline]).
 *
 * Each is declared as upstream declares it, with the same name, retention, targets and members, and nothing else:
 * - `com.cloudbees.groovy.cps.NonCPS`: `@Target(METHOD) @Retention(RUNTIME)`, no members (workflow-cps-plugin commit
 *   `05c0cb8`, module `lib`, lines 17-19). Source:
 *   [NonCPS.java](https://github.com/jenkinsci/workflow-cps-plugin/blob/05c0cb8fb8271dc462ebb81d497eb77506c83cf5/lib/src/main/java/com/cloudbees/groovy/cps/NonCPS.java#L17-L19)
 * - `org.jenkinsci.plugins.workflow.libs.Library`: no `@Target` and no `@Retention` (so `CLASS`), one member
 *   `String[] value()` without a default (pipeline-groovy-lib-plugin commit `c95f70d`, lines 35-42). Source:
 *   [Library.java](https://github.com/jenkinsci/pipeline-groovy-lib-plugin/blob/c95f70deadb72a2e95c3f530de56d7b35b59a4bf/src/main/java/org/jenkinsci/plugins/workflow/libs/Library.java#L35-L42)
 *
 * Trust: the class files are written from these constants, never from workspace input, into a new private directory
 * that only the compile which asked for it puts on its class path ([materialize]). They are not on the server's own
 * class path, so they cannot stand in for a real plugin class anywhere else. An annotation type has no code, and the
 * compiler reads these as class files through the facade's analysis resolver, like Groovy's own module jars.
 */
internal object JenkinsPipelineAnnotations {
    val declarations: List<AnnotationDeclaration> = listOf(
        AnnotationDeclaration(
            name = "com.cloudbees.groovy.cps.NonCPS",
            retention = RetentionPolicy.RUNTIME,
            targets = listOf(ElementType.METHOD),
        ),
        AnnotationDeclaration(
            name = "org.jenkinsci.plugins.workflow.libs.Library",
            stringArrayMembers = listOf("value"),
        ),
    )

    /** Class file bytes by class file path (`com/cloudbees/groovy/cps/NonCPS.class`); computed once, never changed. */
    private val classFiles: Map<String, ByteArray> by lazy {
        declarations.associate { it.name.replace('.', '/') + ".class" to it.classFile() }
    }

    /**
     * Writes the class files into a new directory of the system's temporary directory, readable by this user only,
     * and returns it. The caller owns it and closes it, which deletes it.
     */
    fun materialize(): TrustedClassDirectory {
        val directory = TrustedClassDirectory(Files.createTempDirectory("gvy-codenarc-trusted-"))
        try {
            classFiles.forEach { (path, bytes) ->
                val file = directory.path.resolve(path)
                Files.createDirectories(file.parent)
                Files.write(file, bytes)
            }
        } catch (failure: java.io.IOException) {
            runCatching { directory.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        return directory
    }
}

/** A directory of server-written class files for one compile; [close] deletes it. */
internal class TrustedClassDirectory(val path: Path) : AutoCloseable {
    override fun close() {
        path.toFile().deleteRecursively()
    }
}

/**
 * An annotation type as a class file declares it. Null [retention] or [targets] means the declaration has no
 * `@Retention` or `@Target` at all, which is not the same as an empty one.
 */
internal data class AnnotationDeclaration(
    val name: String,
    val retention: RetentionPolicy? = null,
    val targets: List<ElementType>? = null,
    /** Members of type `String[]` without a default value. */
    val stringArrayMembers: List<String> = emptyList(),
) {
    /** The class file javac writes for this declaration, without debug information. */
    fun classFile(): ByteArray {
        val writer = ClassWriter(0)
        val flags = Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE or Opcodes.ACC_ANNOTATION
        writer.visit(Opcodes.V1_8, flags, name.replace('.', '/'), null, OBJECT, arrayOf(ANNOTATION))
        retention?.let { policy ->
            writer.visitAnnotation(RETENTION, true).apply {
                visitEnum("value", RETENTION_POLICY, policy.name)
                visitEnd()
            }
        }
        targets?.let { types ->
            val target = writer.visitAnnotation(TARGET, true)
            target.visitArray("value").apply {
                types.forEach { visitEnum(null, ELEMENT_TYPE, it.name) }
                visitEnd()
            }
            target.visitEnd()
        }
        stringArrayMembers.forEach { member ->
            writer.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT, member, STRING_ARRAY_GETTER, null, null)
                .visitEnd()
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    private companion object {
        const val OBJECT = "java/lang/Object"
        const val ANNOTATION = "java/lang/annotation/Annotation"
        const val RETENTION = "Ljava/lang/annotation/Retention;"
        const val RETENTION_POLICY = "Ljava/lang/annotation/RetentionPolicy;"
        const val TARGET = "Ljava/lang/annotation/Target;"
        const val ELEMENT_TYPE = "Ljava/lang/annotation/ElementType;"
        const val STRING_ARRAY_GETTER = "()[Ljava/lang/String;"
    }
}
