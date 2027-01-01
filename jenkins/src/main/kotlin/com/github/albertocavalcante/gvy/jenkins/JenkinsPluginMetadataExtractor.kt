// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

@file:Suppress(
    "TooGenericExceptionCaught", // JAR/ClassGraph scanning uses catch-all for resilience
    "NestedBlockDepth", // JAR extraction has inherent nesting
    "UnusedParameter", // sourcesJarPath reserved for future Javadoc extraction
)

package com.github.albertocavalcante.gvy.jenkins

import com.github.albertocavalcante.gvy.common.text.extractSymbolName
import com.github.albertocavalcante.gvy.common.text.simpleClassName
import com.github.albertocavalcante.gvy.common.text.toPropertyName
import com.github.albertocavalcante.gvy.common.text.toStepName
import com.github.albertocavalcante.gvy.jenkins.extraction.FunctionNameExtractor
import com.github.albertocavalcante.gvy.jenkins.metadata.GlobalVariableMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.JenkinsStepMetadata
import com.github.albertocavalcante.gvy.jenkins.metadata.StepParameter
import io.github.classgraph.ClassGraph
import io.github.classgraph.ClassInfo
import io.github.classgraph.ScanResult
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.jar.JarFile

/**
 * Extracts Jenkins step and global variable metadata from plugin JARs using ClassGraph.
 *
 * Looks for:
 * - Steps: Classes annotated with @Symbol or extending StepDescriptor
 * - Global Variables: Classes implementing GlobalVariable
 * - Service Descriptors: META-INF/services entries
 */
class JenkinsPluginMetadataExtractor internal constructor(
    private val maxArchiveBytes: Long,
    private val maxArchiveEntries: Int,
) {
    constructor() : this(DEFAULT_MAX_ARCHIVE_BYTES, DEFAULT_MAX_ARCHIVE_ENTRIES)

    private val logger = KotlinLogging.logger {}
    private val functionNameExtractor = FunctionNameExtractor()

    /**
     * Extract all step definitions from a plugin JAR.
     *
     * @param jarPath Path to the plugin JAR file
     * @param pluginId Plugin identifier for metadata attribution
     * @return List of extracted step metadata
     */
    fun extractFromJar(jarPath: Path, pluginId: String): List<JenkinsStepMetadata> {
        logger.debug { "Extracting step metadata from: $jarPath" }

        if (!isWithinArchiveLimits(jarPath)) {
            return emptyList()
        }

        val stepsByName = LinkedHashMap<String, JenkinsStepMetadata>()

        try {
            JarFile(jarPath.toFile()).use { jar ->
                if (jar.size() > maxArchiveEntries) {
                    logger.warn {
                        "Skipping JAR exceeding entry limit (${jar.size()} > $maxArchiveEntries): $jarPath"
                    }
                } else {
                    ClassGraph()
                        .overrideClasspath(jarPath.toString())
                        .enableAnnotationInfo()
                        .enableMethodInfo()
                        .ignoreParentClassLoaders()
                        .scan()
                        .use { scanResult ->
                            // Find classes with @Symbol annotation (primary approach)
                            val symbolClasses = scanResult.getClassesWithAnnotation(SYMBOL_ANNOTATION)

                            symbolClasses.forEach { classInfo ->
                                extractStepFromSymbolClass(classInfo, scanResult, jar, pluginId)?.let {
                                    mergeStep(stepsByName, it)
                                }
                            }

                            // Find StepDescriptor implementations (fallback for older plugins)
                            val descriptors = scanResult.getSubclasses(STEP_DESCRIPTOR)
                            descriptors.forEach { classInfo ->
                                if (!classInfo.isAbstract) {
                                    extractStepFromDescriptor(classInfo, scanResult, jar, pluginId)?.let {
                                        mergeStep(stepsByName, it)
                                    }
                                }
                            }
                        }
                }
            }

            logger.info { "Extracted ${stepsByName.size} steps from ${jarPath.fileName}" }
        } catch (e: Exception) {
            logger.error(e) { "Failed to extract metadata from JAR: $jarPath" }
        }

        return stepsByName.values.toList()
    }

    private fun isWithinArchiveLimits(jarPath: Path): Boolean {
        val attrs = try {
            Files.readAttributes(jarPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            null
        }
        val rejection = when {
            attrs == null -> "JAR file does not exist or cannot be inspected"
            !attrs.isRegularFile -> "Skipping non-regular JAR path"
            attrs.size() > maxArchiveBytes -> "Skipping oversized JAR (${attrs.size()} bytes > $maxArchiveBytes)"
            else -> null
        }
        if (rejection != null) {
            logger.warn { "$rejection: $jarPath" }
        }
        return rejection == null
    }

    /**
     * Extract step metadata from a class annotated with @Symbol.
     *
     * Resolution priority (fixes #834):
     * 1. **Bytecode extraction**: Extract `getFunctionName()` return value from StepDescriptor bytecode
     * 2. **@Symbol annotation**: Fall back to @Symbol annotation value
     * 3. **Class name derivation**: Last resort - derive from class name
     *
     * Handles several cases:
     * 1. Direct @Symbol on Step class: @Symbol("sh") class ShellStep
     * 2. @Symbol on DescriptorImpl: class MyStep { @Symbol("myStep") class DescriptorImpl }
     * 3. Array values: @Symbol({"step1", "step2"})
     */
    private fun extractStepFromSymbolClass(
        classInfo: ClassInfo,
        scanResult: ScanResult,
        jar: JarFile,
        pluginId: String,
    ): JenkinsStepMetadata? {
        var result: JenkinsStepMetadata? = null

        val symbolAnnotation = classInfo.getAnnotationInfo(SYMBOL_ANNOTATION)
        if (symbolAnnotation != null) {
            // Strategy 1: Try bytecode extraction first (MOST RELIABLE - fixes #834)
            var stepName = extractFunctionNameFromBytecode(classInfo, jar)

            // Strategy 2: Parse @Symbol value - can be String, String[], or wrapped types
            if (stepName == null) {
                val symbolValues = symbolAnnotation.parameterValues
                    .find { it.name == "value" }
                    ?.value
                stepName = extractSymbolName(symbolValues)
            }

            // Strategy 3: Derive from class name if @Symbol value is problematic
            if (shouldSkipSymbol(stepName)) {
                stepName = deriveStepNameFromDescriptor(classInfo)
                if (stepName == null) {
                    logger.debug { "Skipping DescriptorImpl with no derivable step name: ${classInfo.name}" }
                }
            }

            val validStepName = stepName?.takeUnless { shouldSkipSymbol(it) }
            if (validStepName != null) {
                logger.debug { "Found step: $validStepName in class ${classInfo.name}" }

                val parameterOwner = resolveParameterOwner(classInfo, scanResult)
                val parameters = extractParameters(parameterOwner).ifEmpty { extractParameters(classInfo) }

                result = JenkinsStepMetadata(
                    name = validStepName,
                    plugin = pluginId,
                    parameters = parameters,
                    documentation = extractDocumentation(parameterOwner),
                )
            }
        }

        return result
    }

    /**
     * Extract function name by analyzing the bytecode of the descriptor's getFunctionName() method.
     * This is the most reliable method as it reads the exact same value Jenkins uses at runtime.
     */
    private fun extractFunctionNameFromBytecode(classInfo: ClassInfo, jar: JarFile): String? {
        fun isDescriptor(info: ClassInfo) =
            info.simpleName.endsWith("DescriptorImpl") || info.simpleName.endsWith("Descriptor")

        if (isDescriptor(classInfo)) {
            return functionNameExtractor.extractFromJar(jar, classInfo.name)
        }

        return classInfo.innerClasses
            .firstOrNull(::isDescriptor)
            ?.let { functionNameExtractor.extractFromJar(jar, it.name) }
    }

    // Symbol name extraction is now handled by com.github.albertocavalcante.groovycommon.text.extractSymbolName

    /**
     * Derive step name from a DescriptorImpl class by looking at its enclosing class.
     *
     * For example:
     * - ShellStep$DescriptorImpl -> "sh" (would need mapping)
     * - LockStep$DescriptorImpl -> "lock"
     *
     * TODO: This is a heuristic. For accurate mapping, we would need to:
     * 1. Find the StepDescriptor.getFunctionName() method return value (requires execution)
     * 2. Or maintain a static mapping of known steps
     */
    private fun deriveStepNameFromDescriptor(classInfo: ClassInfo): String? {
        val className = classInfo.name

        // Check if it's a nested DescriptorImpl class
        if (!className.contains("\$DescriptorImpl") && !className.endsWith("Descriptor")) {
            return null
        }

        // Extract the parent class name and convert to step name
        val parentClassName = className
            .substringBefore("\$DescriptorImpl")
            .substringBefore("\$Descriptor")
            .simpleClassName()

        // Convert to lowerCamelCase step name using shared utility
        val stepName = parentClassName.toStepName()

        // Validate it's a reasonable step name
        return if (stepName.isNotBlank() && stepName.length > 1) {
            logger.debug { "Derived step name '$stepName' from DescriptorImpl: $className" }
            stepName
        } else {
            null
        }
    }

    companion object {
        const val SYMBOL_ANNOTATION = "org.jenkinsci.Symbol"
        const val DATA_BOUND_CONSTRUCTOR = "org.kohsuke.stapler.DataBoundConstructor"
        const val DATA_BOUND_SETTER = "org.kohsuke.stapler.DataBoundSetter"
        const val STEP_DESCRIPTOR = "org.jenkinsci.plugins.workflow.steps.StepDescriptor"
        const val GLOBAL_VARIABLE = "org.jenkinsci.plugins.workflow.cps.GlobalVariable"
        const val GLOBAL_VARIABLE_SERVICE = "META-INF/services/org.jenkinsci.plugins.workflow.cps.GlobalVariable"
        private const val MAX_SERVICE_FILE_BYTES = 1 * 1024 * 1024
        private const val MAX_SERVICE_ENTRIES = 10_000
        internal const val DEFAULT_MAX_ARCHIVE_BYTES = 64L * 1024 * 1024
        internal const val DEFAULT_MAX_ARCHIVE_ENTRIES = 20_000

        // Symbols to skip (not actual pipeline steps) - lowercase for case-insensitive matching
        private val SKIP_SYMBOLS = setOf(
            "descriptorimpl",
            "stepdescriptorimpl",
        )

        /** Check if a symbol name should be skipped (case-insensitive) */
        private fun shouldSkipSymbol(name: String?): Boolean = name.isNullOrBlank() || name.lowercase() in SKIP_SYMBOLS
    }

    /**
     * Extract step metadata from a StepDescriptor implementation.
     *
     * Resolution priority:
     * 1. **Bytecode extraction**: Extract `getFunctionName()` return value from bytecode
     * 2. **Class name derivation**: Derive from class name (e.g., EchoStep$DescriptorImpl → echo)
     */
    private fun extractStepFromDescriptor(
        classInfo: ClassInfo,
        scanResult: ScanResult,
        jar: JarFile,
        pluginId: String,
    ): JenkinsStepMetadata? {
        // Strategy 1: Extract function name from bytecode (MOST RELIABLE)
        var stepName = functionNameExtractor.extractFromJar(jar, classInfo.name)

        // Strategy 2: Derive from class name as fallback
        if (stepName == null) {
            stepName = deriveStepNameFromDescriptor(classInfo)
                ?: classInfo.simpleName
                    .removeSuffix("Descriptor")
                    .toStepName()
        }

        if (stepName.isNullOrBlank()) return null

        logger.debug { "Found StepDescriptor: ${classInfo.name} -> $stepName" }

        val parameterOwner = resolveParameterOwner(classInfo, scanResult)
        val parameters = extractParameters(parameterOwner)

        return JenkinsStepMetadata(
            name = stepName,
            plugin = pluginId,
            parameters = parameters,
            documentation = "Jenkins pipeline step from $pluginId",
        )
    }

    private fun mergeStep(stepsByName: MutableMap<String, JenkinsStepMetadata>, candidate: JenkinsStepMetadata) {
        val existing = stepsByName[candidate.name]
        if (existing == null || candidate.parameters.size > existing.parameters.size) {
            stepsByName[candidate.name] = candidate
        }
    }

    private fun isDescriptorClass(classInfo: ClassInfo): Boolean = classInfo.simpleName.endsWith("DescriptorImpl") ||
        classInfo.simpleName.endsWith("Descriptor") ||
        classInfo.extendsSuperclass(STEP_DESCRIPTOR)

    private fun resolveParameterOwner(classInfo: ClassInfo, scanResult: ScanResult): ClassInfo {
        if (!isDescriptorClass(classInfo)) return classInfo
        val immediateOuterName = classInfo.name.substringBeforeLast('$', "")
        val outer = immediateOuterName.takeIf { it.isNotEmpty() }?.let(scanResult::getClassInfo)
            ?: classInfo.outerClasses.firstOrNull()
        return outer ?: classInfo
    }

    /**
     * Extract parameters from @DataBoundConstructor and @DataBoundSetter methods.
     */
    private fun extractParameters(classInfo: ClassInfo): Map<String, StepParameter> {
        val parameters = mutableMapOf<String, StepParameter>()

        // Find @DataBoundConstructor for required parameters
        val constructors = classInfo.declaredConstructorInfo
        constructors.forEach { constructor ->
            if (constructor.hasAnnotation(DATA_BOUND_CONSTRUCTOR)) {
                constructor.parameterInfo.forEach { param ->
                    val paramName = param.name ?: "arg${parameters.size}"
                    parameters[paramName] = StepParameter(
                        name = paramName,
                        type = param.typeSignatureOrTypeDescriptor.toString().simpleClassName(),
                        required = true,
                        documentation = null,
                    )
                }
            }
        }

        // Find @DataBoundSetter for optional parameters
        val methods = classInfo.declaredMethodInfo
        methods.forEach { method ->
            if (method.hasAnnotation(DATA_BOUND_SETTER) && method.name.startsWith("set")) {
                val paramName = method.name.toPropertyName()
                val paramType = method.parameterInfo.firstOrNull()
                    ?.typeSignatureOrTypeDescriptor
                    ?.toString()
                    ?.simpleClassName()
                    ?: "Object"

                parameters[paramName] = StepParameter(
                    name = paramName,
                    type = paramType,
                    required = false,
                    documentation = null,
                )
            }
        }

        return parameters
    }

    /**
     * Extract documentation from Javadoc comments if available.
     * Note: This requires the sources JAR, not the main JAR.
     */
    private fun extractDocumentation(classInfo: ClassInfo): String? {
        // ClassGraph doesn't provide access to Javadoc
        // Documentation extraction from sources would be done separately
        return "Jenkins pipeline step: ${classInfo.simpleName}"
    }

    /**
     * Extract documentation from source files.
     *
     * @param sourcesJarPath Path to the sources JAR
     * @param className Fully qualified class name
     * @return Documentation string or null
     */
    fun extractDocumentationFromSources(sourcesJarPath: Path, className: String): String? {
        // TODO: Implement source parsing for Javadoc extraction
        // This would parse .java files in the sources JAR
        logger.debug { "Source documentation extraction not yet implemented for: $className" }
        return null
    }

    /**
     * Extract global variables from a plugin JAR.
     *
     * Scans:
     * 1. META-INF/services/org.jenkinsci.plugins.workflow.cps.GlobalVariable
     * 2. Classes implementing GlobalVariable with @Symbol annotation
     *
     * @param jarPath Path to the plugin JAR file
     * @param pluginId Plugin identifier for metadata attribution
     * @return List of extracted global variable metadata
     */
    fun extractGlobalVariables(jarPath: Path, pluginId: String): List<GlobalVariableMetadata> {
        logger.debug { "Extracting global variables from: $jarPath" }

        if (!isWithinArchiveLimits(jarPath)) {
            return emptyList()
        }

        val variables = mutableListOf<GlobalVariableMetadata>()
        val seenNames = HashSet<String>()

        try {
            JarFile(jarPath.toFile()).use { jar ->
                if (jar.size() > maxArchiveEntries) {
                    logger.warn {
                        "Skipping JAR exceeding entry limit (${jar.size()} > $maxArchiveEntries): $jarPath"
                    }
                } else {
                    extractGlobalVariablesFromServices(jar, jarPath, pluginId, variables, seenNames)
                    extractGlobalVariablesFromClassGraph(jarPath, pluginId, variables, seenNames)
                }
            }
            logger.info { "Extracted ${variables.size} global variables from ${jarPath.fileName}" }
        } catch (e: Exception) {
            logger.error(e) { "Failed to extract global variables from JAR: $jarPath" }
        }

        return variables
    }

    private fun extractGlobalVariablesFromServices(
        jar: JarFile,
        jarPath: Path,
        pluginId: String,
        variables: MutableList<GlobalVariableMetadata>,
        seenNames: MutableSet<String>,
    ) {
        val entry = jar.getEntry(GLOBAL_VARIABLE_SERVICE) ?: return
        if (entry.size > MAX_SERVICE_FILE_BYTES) {
            logger.warn { "Skipping oversized $GLOBAL_VARIABLE_SERVICE entry (${entry.size} bytes) in $jarPath" }
            return
        }
        val bytes = jar.getInputStream(entry).use { it.readNBytes(MAX_SERVICE_FILE_BYTES + 1) }
        if (bytes.size > MAX_SERVICE_FILE_BYTES) {
            logger.warn { "Skipping oversized $GLOBAL_VARIABLE_SERVICE stream in $jarPath" }
            return
        }
        String(bytes, Charsets.UTF_8)
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .take(MAX_SERVICE_ENTRIES)
            .forEach { className ->
                logger.debug { "Found GlobalVariable in services: $className" }
                val varName = className.simpleClassName()
                    .removeSuffix("Variable")
                    .removeSuffix("Global")
                    .toStepName()
                seenNames.add(varName)
                variables.add(
                    GlobalVariableMetadata(
                        name = varName,
                        type = className,
                        documentation = "Global variable from $pluginId",
                    ),
                )
            }
    }

    private fun extractGlobalVariablesFromClassGraph(
        jarPath: Path,
        pluginId: String,
        variables: MutableList<GlobalVariableMetadata>,
        seenNames: MutableSet<String>,
    ) {
        ClassGraph()
            .overrideClasspath(jarPath.toString())
            .enableAnnotationInfo()
            .ignoreParentClassLoaders()
            .scan()
            .use { scanResult ->
                scanResult.getClassesImplementing(GLOBAL_VARIABLE).forEach { classInfo ->
                    val symbolAnnotation = classInfo.getAnnotationInfo(SYMBOL_ANNOTATION) ?: return@forEach
                    val symbolValue = symbolAnnotation.parameterValues.find { it.name == "value" }?.value
                    val varName = extractSymbolName(symbolValue)
                    if (varName != null && seenNames.add(varName)) {
                        logger.debug { "Found @Symbol GlobalVariable: $varName -> ${classInfo.name}" }
                        variables.add(
                            GlobalVariableMetadata(
                                name = varName,
                                type = classInfo.name,
                                documentation = "Global variable from $pluginId",
                            ),
                        )
                    }
                }
            }
    }
}
