// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.diagnostics.codenarc

import groovyjarjarasm.asm.ClassWriter
import groovyjarjarasm.asm.Opcodes
import java.io.IOException
import java.lang.annotation.ElementType
import java.lang.annotation.RetentionPolicy
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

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
 * Trust: the class files are written from these constants, never from workspace input, into one private directory per
 * process ([directory]) that only the compiles of Jenkins-profile files put on their class path. They are not on the
 * server's own class path, so they cannot stand in for a real plugin class anywhere else. An annotation type has no
 * code, and the compiler reads these as class files through the facade's analysis resolver, like Groovy's own module
 * jars.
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
     * The directory of the class files, one per process: [DIRECTORY_NAME] inside the private CodeNarc temp tree that
     * [DefaultCodeAnalyzer] creates and deletes at shutdown ([registerTreeCleanup]).
     *
     * The path must stay the same for the whole process: Groovy's `AsmDecompiler` caches the stub of every class file
     * it reads by URL, statically and without eviction, so a new directory per compile would grow that cache by two
     * entries per compile.
     */
    fun directory(): Path = directory(DefaultCodeAnalyzer.baseTempDir)

    /**
     * [directory] under [base], made ready for a compile: the directories exist and are readable by this user only,
     * and class files that are missing or differ on disk (the system may purge old temporary files, macOS after a few
     * days) are written again. This repairs a purge or corruption of these files; it is not protection against the
     * same user rewriting them, since Groovy caches a stub for the life of the process once it has read a file.
     * A purge of the whole CodeNarc temp tree fails analysis before this runs (#2770). Thread-safe; a compile that
     * reads while another call repairs a file sees the old or the new file whole, as files are replaced by an atomic
     * move.
     */
    @Synchronized
    internal fun directory(base: Path): Path {
        val directory = base.resolve(DIRECTORY_NAME)
        ensurePrivateDirectory(base)
        ensurePrivateDirectory(directory)
        classFiles.forEach { (path, bytes) ->
            val file = directory.resolve(path)
            if (!holds(file, bytes)) replace(file, bytes)
        }
        return directory
    }

    private fun holds(file: Path, bytes: ByteArray): Boolean =
        Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.readAllBytes(file).contentEquals(bytes)

    private fun replace(file: Path, bytes: ByteArray) {
        Files.createDirectories(file.parent)
        val staged = Files.createTempFile(file.parent, file.fileName.toString(), ".tmp")
        try {
            Files.write(staged, bytes)
            try {
                Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    /**
     * Creates [directory] when missing; on a POSIX file system, readable by this user only. A directory that exists is
     * kept only as a real directory, and its permissions are narrowed to the owner: if this user does not own it, that
     * fails, and so does the compile, rather than read class files someone else could have written.
     */
    private fun ensurePrivateDirectory(directory: Path) {
        val posix = directory.fileSystem.supportedFileAttributeViews().contains("posix")
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            try {
                if (posix) {
                    Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(OWNER_ONLY))
                } else {
                    Files.createDirectory(directory)
                }
            } catch (_: FileAlreadyExistsException) {
                // Created by another process between the check and here; it is checked below like any other.
            }
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Not a directory, refusing to use it for trusted classes: $directory")
        }
        if (posix && Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS) != OWNER_ONLY) {
            Files.setPosixFilePermissions(directory, OWNER_ONLY)
        }
    }

    /** The directory's name inside the CodeNarc temp tree. */
    const val DIRECTORY_NAME = "jenkins-annotations"

    private val OWNER_ONLY: Set<PosixFilePermission> = PosixFilePermissions.fromString("rwx------")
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
