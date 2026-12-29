// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.reports.xml

import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Utilities for secure XML parsing.
 *
 * Extracted from duplicated code in JaCoCo and Surefire parsers.
 */
object XmlUtils {

    /**
     * Create a secure DocumentBuilder with XXE (XML External Entity) protection.
     *
     * Disables DTD processing to prevent XXE attacks.
     *
     * @return A configured DocumentBuilder instance
     */
    fun createSecureDocumentBuilder(): DocumentBuilder = createDocumentBuilder(allowDoctype = false)

    /**
     * Create a secure DocumentBuilder that tolerates benign `<!DOCTYPE ...>` headers (such as JaCoCo's
     * `<!DOCTYPE report PUBLIC "-//JACOCO//DTD Report 1.1//EN" "report.dtd">`) while still preventing XXE
     * and external DTD loading.
     */
    fun createDtdTolerantSecureDocumentBuilder(): DocumentBuilder = createDocumentBuilder(allowDoctype = true)

    private fun createDocumentBuilder(allowDoctype: Boolean): DocumentBuilder {
        val dbFactory = DocumentBuilderFactory.newInstance().apply {
            // Apply recommended security settings for XXE protection, following OWASP guidelines.
            setFeature("http://javax.xml.XMLConstants/feature/secure-processing", true)
            if (!allowDoctype) {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        return dbFactory.newDocumentBuilder().apply {
            if (allowDoctype) {
                setEntityResolver { _, _ -> InputSource(StringReader("")) }
            }
        }
    }
}
