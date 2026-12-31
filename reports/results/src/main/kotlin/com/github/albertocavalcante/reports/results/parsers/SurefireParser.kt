// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.reports.results.parsers

import com.github.albertocavalcante.reports.discovery.ProjectDiscovery
import com.github.albertocavalcante.reports.results.model.TestResultItem
import com.github.albertocavalcante.reports.results.model.TestResultStatus
import com.github.albertocavalcante.reports.results.model.TestResultSummary
import com.github.albertocavalcante.reports.results.model.TestResultsResponse
import com.github.albertocavalcante.reports.xml.XmlUtils
import io.github.oshai.kotlinlogging.KotlinLogging
import org.w3c.dom.DOMException
import org.w3c.dom.Element
import org.xml.sax.SAXException
import java.io.File
import java.io.IOException
import javax.xml.parsers.ParserConfigurationException
import kotlin.math.roundToLong

/**
 * Parses Surefire/Failsafe XML test reports.
 *
 * Handles multi-module Maven projects by discovering all surefire-reports directories.
 *
 * Surefire XML format:
 * ```xml
 * <testsuite name="com.example.MySpec" time="4.662" tests="1" errors="0" skipped="0" failures="0">
 *   <testcase name="testName" classname="com.example.MySpec" time="0.123">
 *     <system-out><![CDATA[output here]]></system-out>
 *   </testcase>
 * </testsuite>
 * ```
 */
object SurefireParser : TestResultParser {
    private val logger = KotlinLogging.logger {}
    private const val MILLIS_PER_SECOND = 1000L
    private val STATUS_TAGS = listOf(
        "failure" to TestResultStatus.FAILURE,
        "error" to TestResultStatus.ERROR,
        "skipped" to TestResultStatus.SKIPPED,
    )

    /**
     * Parse all Surefire reports in a workspace.
     *
     * @param workspaceRoot Root directory of the workspace
     * @return Aggregated test results from all modules
     */
    override fun parseWorkspace(workspaceRoot: File): TestResultsResponse = parseWorkspace(workspaceRoot, null)

    /**
     * Like [parseWorkspace], but reads only reports last modified at or after [modifiedSinceMillis] (epoch
     * milliseconds; a time that is a whole second is treated as coarse and compared at second precision, because
     * some file systems store whole seconds). A report
     * from an earlier run is ignored instead of being reported as the current outcome. Null reads every report.
     */
    fun parseWorkspace(workspaceRoot: File, modifiedSinceMillis: Long?): TestResultsResponse {
        val coarseThreshold = modifiedSinceMillis?.let { it / MILLIS_PER_SECOND * MILLIS_PER_SECOND }
        val reportDirs = discoverSurefireReportDirs(workspaceRoot)
        logger.info { "Found ${reportDirs.size} surefire-reports directories" }

        val allResults = mutableListOf<TestResultItem>()

        for (reportDir in reportDirs) {
            val xmlFiles = reportDir.listFiles { file ->
                file.name.startsWith("TEST-") && file.extension == "xml" &&
                    isFreshEnough(file.lastModified(), modifiedSinceMillis, coarseThreshold)
            } ?: continue

            for (xmlFile in xmlFiles) {
                allResults.addAll(parseReportSafely(xmlFile))
            }
        }

        return TestResultsResponse(
            results = allResults,
            summary = computeSummary(allResults),
        )
    }

    private fun parseReportSafely(xmlFile: File): List<TestResultItem> = try {
        parseReportFile(xmlFile)
    } catch (e: IOException) {
        logger.warn(e) { "Failed to parse Surefire report: ${xmlFile.absolutePath}" }
        emptyList()
    } catch (e: SAXException) {
        logger.warn(e) { "Failed to parse Surefire report: ${xmlFile.absolutePath}" }
        emptyList()
    } catch (e: ParserConfigurationException) {
        logger.warn(e) { "Failed to parse Surefire report: ${xmlFile.absolutePath}" }
        emptyList()
    } catch (e: DOMException) {
        logger.warn(e) { "Failed to parse Surefire report: ${xmlFile.absolutePath}" }
        emptyList()
    }

    private fun isFreshEnough(modified: Long, since: Long?, coarseSince: Long?): Boolean = when {
        since == null || coarseSince == null -> true
        modified >= since -> true
        // A whole-second time may be a truncated sub-second one, so compare it at second precision.
        else -> modified % MILLIS_PER_SECOND == 0L && modified >= coarseSince
    }

    /**
     * Discover all surefire-reports directories in a multi-module project.
     */
    private fun discoverSurefireReportDirs(workspaceRoot: File): List<File> {
        val reportDirs = mutableListOf<File>()

        // Check root module
        val rootReportDir = File(workspaceRoot, "target/surefire-reports")
        if (rootReportDir.isDirectory) {
            reportDirs.add(rootReportDir)
        }

        // Also check for failsafe reports (integration tests)
        val rootFailsafeDir = File(workspaceRoot, "target/failsafe-reports")
        if (rootFailsafeDir.isDirectory) {
            reportDirs.add(rootFailsafeDir)
        }

        // Discover submodules from pom.xml
        val submodules = ProjectDiscovery.discoverMavenModules(workspaceRoot)
        for (module in submodules) {
            val moduleDir = File(workspaceRoot, module)

            val surefireDir = File(moduleDir, "target/surefire-reports")
            if (surefireDir.isDirectory) {
                reportDirs.add(surefireDir)
            }

            val failsafeDir = File(moduleDir, "target/failsafe-reports")
            if (failsafeDir.isDirectory) {
                reportDirs.add(failsafeDir)
            }
        }

        return reportDirs
    }

    /**
     * Parse a single Surefire XML report file.
     */
    override fun parseReportFile(file: File): List<TestResultItem> {
        val dBuilder = XmlUtils.createSecureDocumentBuilder()
        val doc = dBuilder.parse(file)
        doc.documentElement.normalize()

        val results = mutableListOf<TestResultItem>()
        val testCases = doc.getElementsByTagName("testcase")

        for (i in 0 until testCases.length) {
            val testCase = testCases.item(i) as? Element ?: continue
            val result = parseTestCase(testCase)
            results.add(result)
        }

        return results
    }

    /**
     * Parse a single testcase element.
     */
    private fun parseTestCase(testCase: Element): TestResultItem {
        val name = testCase.getAttribute("name")
        val className = testCase.getAttribute("classname")
        val timeStr = testCase.getAttribute("time")
        val durationMs = parseTimeToMs(timeStr)

        // Check for failure/error/skipped child elements
        val (status, failureMessage, stackTrace) = parseTestStatus(testCase)

        // Extract system-out content
        val output = extractChildText(testCase, "system-out")

        val testId = if (className.isNotEmpty()) "$className.$name" else name

        return TestResultItem(
            testId = testId,
            name = name,
            className = className.takeIf { it.isNotEmpty() },
            status = status,
            durationMs = durationMs,
            output = output,
            failureMessage = failureMessage,
            stackTrace = stackTrace,
        )
    }

    private data class ParsedStatus(val status: TestResultStatus, val failureMessage: String?, val stackTrace: String?)

    /**
     * Parse test status in order of precedence, using the first matching descendant.
     */
    private fun parseTestStatus(testCase: Element): ParsedStatus {
        for ((tag, status) in STATUS_TAGS) {
            val elements = testCase.getElementsByTagName(tag)
            if (elements.length > 0) {
                val element = elements.item(0) as Element
                val message = element.getAttribute("message").takeIf { it.isNotEmpty() }
                val stackTrace = if (status == TestResultStatus.SKIPPED) {
                    null
                } else {
                    element.textContent?.trim()?.takeIf { it.isNotEmpty() }
                }
                return ParsedStatus(status, message, stackTrace)
            }
        }
        return ParsedStatus(TestResultStatus.SUCCESS, null, null)
    }

    /**
     * Extract text content from a child element.
     */
    private fun extractChildText(parent: Element, tagName: String): String? {
        val elements = parent.getElementsByTagName(tagName)
        if (elements.length == 0) return null

        return elements.item(0).textContent?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Parse Surefire time attribute (seconds as decimal) to milliseconds.
     */
    private fun parseTimeToMs(timeStr: String): Long = try {
        (timeStr.toDouble() * MILLIS_PER_SECOND).roundToLong()
    } catch (e: NumberFormatException) {
        0L
    }

    /**
     * Compute summary from list of results.
     */
    private fun computeSummary(results: List<TestResultItem>): TestResultSummary {
        var passed = 0
        var failed = 0
        var skipped = 0
        var errors = 0
        var totalDuration = 0L

        for (result in results) {
            totalDuration += result.durationMs
            when (result.status) {
                TestResultStatus.SUCCESS -> passed++
                TestResultStatus.FAILURE -> failed++
                TestResultStatus.SKIPPED -> skipped++
                TestResultStatus.ERROR -> errors++
            }
        }

        return TestResultSummary(
            total = results.size,
            passed = passed,
            failed = failed,
            skipped = skipped,
            errors = errors,
            durationMs = totalDuration,
        )
    }
}
