// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.reports.coverage.parsers

import com.github.albertocavalcante.reports.coverage.model.BranchInfo
import com.github.albertocavalcante.reports.coverage.model.CoverageResponse
import com.github.albertocavalcante.reports.coverage.model.CoverageSummary
import com.github.albertocavalcante.reports.coverage.model.FileCoverageData
import com.github.albertocavalcante.reports.coverage.model.FileCoverageSummary
import com.github.albertocavalcante.reports.coverage.model.LineCoverage
import com.github.albertocavalcante.reports.discovery.ProjectDiscovery
import com.github.albertocavalcante.reports.xml.XmlUtils
import io.github.oshai.kotlinlogging.KotlinLogging
import org.w3c.dom.DOMException
import org.w3c.dom.Element
import org.xml.sax.SAXException
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import javax.xml.parsers.ParserConfigurationException

/**
 * Parses JaCoCo XML coverage reports.
 *
 * Handles both Gradle and Maven projects, including multi-module Maven aggregated reports.
 *
 * JaCoCo XML format:
 * ```xml
 * <report name="project">
 *   <package name="com/example">
 *     <sourcefile name="MyClass.groovy">
 *       <line nr="10" mi="0" ci="3" mb="0" cb="0"/>
 *       <!-- mi=missed instructions, ci=covered instructions, mb=missed branches, cb=covered branches -->
 *     </sourcefile>
 *   </package>
 * </report>
 * ```
 */
@Suppress("TooManyFunctions") // Cohesive coverage parsing
object JacocoParser : CoverageParser {
    private val logger = KotlinLogging.logger {}
    private const val PERCENT_FACTOR = 100.0

    /**
     * Known JaCoCo report locations.
     */
    private val JACOCO_REPORT_PATHS = listOf(
        // Gradle
        "build/reports/jacoco/test/jacocoTestReport.xml",
        // Maven single module
        "target/site/jacoco/jacoco.xml",
        // Maven multi-module aggregated
        "target/site/jacoco-aggregate/jacoco.xml",
    )

    private val SOURCE_DIRS = listOf(
        "src/main/groovy",
        "src/main/java",
        "src/test/groovy",
        "src/test/java",
        "vars",
        "src",
    )

    /**
     * Parse all JaCoCo reports in a workspace.
     *
     * @param workspaceRoot Root directory of the workspace
     * @return Aggregated coverage data from all found reports
     */
    override fun parseWorkspace(workspaceRoot: File): CoverageResponse {
        val mavenSubmodules = ProjectDiscovery.discoverMavenModules(workspaceRoot)
        val reportFiles = discoverJacocoReports(workspaceRoot, mavenSubmodules)
        logger.info { "Found ${reportFiles.size} JaCoCo report files" }

        if (reportFiles.isEmpty()) {
            return emptyCoverageResponse()
        }

        val allFileData = mutableMapOf<String, FileCoverageData>()

        for (reportFile in reportFiles) {
            val fileCoverageList = parseReportSafely(reportFile, workspaceRoot, mavenSubmodules)
            for (fileData in fileCoverageList) {
                // Merge existing data for the same URI from another module.
                allFileData.merge(fileData.uri, fileData, ::mergeFileCoverage)
            }
        }

        val fileList = allFileData.values.toList()
        return CoverageResponse(
            files = fileList,
            summary = computeSummary(fileList),
        )
    }

    private fun parseReportSafely(
        reportFile: File,
        workspaceRoot: File,
        mavenSubmodules: List<String>,
    ): List<FileCoverageData> = try {
        parseReportFile(reportFile, workspaceRoot, mavenSubmodules)
    } catch (e: IOException) {
        logger.warn(e) { "Failed to parse JaCoCo report: ${reportFile.absolutePath}" }
        emptyList()
    } catch (e: SAXException) {
        logger.warn(e) { "Failed to parse JaCoCo report: ${reportFile.absolutePath}" }
        emptyList()
    } catch (e: ParserConfigurationException) {
        logger.warn(e) { "Failed to parse JaCoCo report: ${reportFile.absolutePath}" }
        emptyList()
    } catch (e: URISyntaxException) {
        logger.warn(e) { "Failed to parse JaCoCo report: ${reportFile.absolutePath}" }
        emptyList()
    } catch (e: DOMException) {
        logger.warn(e) { "Failed to parse JaCoCo report: ${reportFile.absolutePath}" }
        emptyList()
    }

    /**
     * Discover all JaCoCo report files in the workspace.
     */
    private fun discoverJacocoReports(workspaceRoot: File, submodules: List<String>): List<File> {
        val reports = mutableListOf<File>()

        // Check standard locations in root
        for (path in JACOCO_REPORT_PATHS) {
            val file = File(workspaceRoot, path)
            if (file.exists() && file.isFile) {
                reports.add(file)
            }
        }

        // Check Maven submodules
        for (module in submodules) {
            val moduleDir = File(workspaceRoot, module)
            for (path in JACOCO_REPORT_PATHS) {
                val file = File(moduleDir, path)
                if (file.exists() && file.isFile) {
                    reports.add(file)
                }
            }
        }

        // Also check Gradle subprojects (look for build directories)
        val gradleSubprojects = ProjectDiscovery.findGradleSubprojects(workspaceRoot)
        for (subproject in gradleSubprojects) {
            for (path in JACOCO_REPORT_PATHS) {
                val file = File(subproject, path)
                if (file.exists() && file.isFile) {
                    reports.add(file)
                }
            }
        }

        return reports.distinct()
    }

    /**
     * Parse a single JaCoCo XML report file.
     *
     * @param file The JaCoCo XML report file
     * @param workspaceRoot Workspace root for resolving file URIs
     */
    override fun parseReportFile(file: File, workspaceRoot: File): List<FileCoverageData> =
        parseReportFile(file, workspaceRoot, ProjectDiscovery.discoverMavenModules(workspaceRoot))

    private fun parseReportFile(
        file: File,
        workspaceRoot: File,
        mavenSubmodules: List<String>,
    ): List<FileCoverageData> {
        val dBuilder = XmlUtils.createDtdTolerantSecureDocumentBuilder()
        val doc = dBuilder.parse(file)
        doc.documentElement.normalize()

        val results = mutableListOf<FileCoverageData>()
        val packages = doc.getElementsByTagName("package")

        for (i in 0 until packages.length) {
            val pkg = packages.item(i) as? Element ?: continue
            val packageName = pkg.getAttribute("name") // e.g., "com/example"

            val sourceFiles = pkg.getElementsByTagName("sourcefile")
            for (j in 0 until sourceFiles.length) {
                val sourceFile = sourceFiles.item(j) as? Element ?: continue
                val result = parseSourceFile(sourceFile, packageName, workspaceRoot, mavenSubmodules)
                if (result != null) {
                    results.add(result)
                }
            }
        }

        return results
    }

    /**
     * Parse a single sourcefile element.
     */
    private fun parseSourceFile(
        sourceFile: Element,
        packageName: String,
        workspaceRoot: File,
        mavenSubmodules: List<String>,
    ): FileCoverageData? {
        val fileName = sourceFile.getAttribute("name") // e.g., "MyClass.groovy"
        if (fileName.isEmpty()) return null

        val lines = mutableListOf<LineCoverage>()
        val lineElements = sourceFile.getElementsByTagName("line")

        for (i in 0 until lineElements.length) {
            val lineEl = lineElements.item(i) as? Element ?: continue
            val lineCoverage = parseLineElement(lineEl)
            if (lineCoverage != null) {
                lines.add(lineCoverage)
            }
        }

        if (lines.isEmpty()) return null

        // Resolve file URI
        val uri = resolveFileUri(packageName, fileName, workspaceRoot, mavenSubmodules)

        // Compute summary
        val summary = computeFileSummary(lines)

        return FileCoverageData(
            uri = uri,
            lines = lines.sortedBy { it.line },
            summary = summary,
        )
    }

    /**
     * Parse a single line element.
     */
    private fun parseLineElement(lineEl: Element): LineCoverage? {
        val lineNum = lineEl.getAttribute("nr").toIntOrNull() ?: return null

        // ci = covered instructions (mi = missed instructions, not used for coverage status)
        val ci = lineEl.getAttribute("ci").toIntOrNull() ?: 0

        // mb = missed branches, cb = covered branches
        val mb = lineEl.getAttribute("mb").toIntOrNull() ?: 0
        val cb = lineEl.getAttribute("cb").toIntOrNull() ?: 0

        val covered = ci > 0

        val branchInfo = if (mb > 0 || cb > 0) {
            BranchInfo(covered = cb, total = mb + cb)
        } else {
            null
        }

        return LineCoverage(
            line = lineNum,
            covered = covered,
            branchInfo = branchInfo,
        )
    }

    /**
     * Resolve a source file to a URI.
     * Searches common source directories for the file.
     */
    private fun resolveFileUri(
        packageName: String,
        fileName: String,
        workspaceRoot: File,
        mavenSubmodules: List<String>,
    ): String {
        val packagePath = packageName.replace('/', File.separatorChar)

        for (sourceDir in SOURCE_DIRS) {
            val candidate = File(workspaceRoot, "$sourceDir/$packagePath/$fileName")
            if (candidate.exists()) {
                return candidate.toURI().toString()
            }
        }

        // Also check Maven submodules discovered once per report/workspace pass
        for (module in mavenSubmodules) {
            for (sourceDir in SOURCE_DIRS) {
                val candidate = File(workspaceRoot, "$module/$sourceDir/$packagePath/$fileName")
                if (candidate.exists()) {
                    return candidate.toURI().toString()
                }
            }
        }

        // Fallback: return a constructed path (file may not exist yet)
        return URI("file", null, "/${packagePath.replace('\\', '/')}/$fileName", null).toString()
    }

    /**
     * Compute summary for a single file.
     */
    private fun computeFileSummary(lines: List<LineCoverage>): FileCoverageSummary {
        var linesCovered = 0
        var branchesCovered = 0
        var branchesTotal = 0

        for (line in lines) {
            if (line.covered) linesCovered++
            line.branchInfo?.let {
                branchesCovered += it.covered
                branchesTotal += it.total
            }
        }

        return FileCoverageSummary(
            linesCovered = linesCovered,
            linesTotal = lines.size,
            branchesCovered = branchesCovered,
            branchesTotal = branchesTotal,
        )
    }

    /**
     * Merge two FileCoverageData objects (from different reports covering same file).
     */
    private fun mergeFileCoverage(a: FileCoverageData, b: FileCoverageData): FileCoverageData {
        val lineMap = mutableMapOf<Int, LineCoverage>()

        // Add all lines from a
        for (line in a.lines) {
            lineMap[line.line] = line
        }

        // Merge coverage status and branch counts from b
        for (line in b.lines) {
            val existing = lineMap[line.line]
            if (existing != null) {
                lineMap[line.line] = LineCoverage(
                    line = line.line,
                    covered = existing.covered || line.covered,
                    branchInfo = mergeBranchInfo(existing.branchInfo, line.branchInfo),
                )
            } else {
                lineMap[line.line] = line
            }
        }

        val mergedLines = lineMap.values.sortedBy { it.line }
        return FileCoverageData(
            uri = a.uri,
            lines = mergedLines,
            summary = computeFileSummary(mergedLines),
        )
    }

    /**
     * Merge branch info from two sources.
     */
    private fun mergeBranchInfo(a: BranchInfo?, b: BranchInfo?): BranchInfo? {
        if (a == null) return b
        if (b == null) return a
        return BranchInfo(
            covered = maxOf(a.covered, b.covered),
            total = maxOf(a.total, b.total),
        )
    }

    /**
     * Compute overall summary from all files.
     */
    private fun computeSummary(files: List<FileCoverageData>): CoverageSummary {
        var linesCovered = 0
        var linesTotal = 0
        var branchesCovered = 0
        var branchesTotal = 0

        for (file in files) {
            linesCovered += file.summary.linesCovered
            linesTotal += file.summary.linesTotal
            branchesCovered += file.summary.branchesCovered
            branchesTotal += file.summary.branchesTotal
        }

        fun coveragePercent(covered: Int, total: Int): Double =
            if (total > 0) (covered.toDouble() / total) * PERCENT_FACTOR else 0.0

        return CoverageSummary(
            lineCoveragePercent = coveragePercent(linesCovered, linesTotal),
            branchCoveragePercent = coveragePercent(branchesCovered, branchesTotal),
            linesCovered = linesCovered,
            linesTotal = linesTotal,
            branchesCovered = branchesCovered,
            branchesTotal = branchesTotal,
        )
    }

    /**
     * Return an empty coverage response.
     */
    private fun emptyCoverageResponse(): CoverageResponse = CoverageResponse(
        files = emptyList(),
        summary = CoverageSummary(
            lineCoveragePercent = 0.0,
            branchCoveragePercent = 0.0,
            linesCovered = 0,
            linesTotal = 0,
            branchesCovered = 0,
            branchesTotal = 0,
        ),
    )
}
