// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Tests expanded Jenkins `@Library` and `library(...)` parsing forms.
 */
class LibraryParserExpandedTest {

    private val parser = LibraryParser()

    @Test
    fun `parses named identifier argument with retriever and changelog`() {
        val jenkinsfile = """
            library(
                identifier: 'my-lib@v1',
                retriever: modernSCM([${'$'}class: 'GitSCMSource', remote: 'https://example.com/lib.git']),
                changelog: false
            )
        """.trimIndent()

        assertEquals(listOf(LibraryReference("my-lib", "v1")), parser.parseLibraries(jenkinsfile))
    }

    @Test
    fun `parses named identifier regardless of argument order, command syntax, or map literal`() {
        val jenkinsfile = """
            library(retriever: legacySCM(scm), identifier: 'ordered-lib@v2')
            library identifier: 'command-lib@main', changelog: false
            library([identifier: 'map-lib@1.2.3'])
        """.trimIndent()

        assertEquals(
            listOf(
                LibraryReference("ordered-lib", "v2"),
                LibraryReference("command-lib", "main"),
                LibraryReference("map-lib", "1.2.3"),
            ),
            parser.parseLibraries(jenkinsfile),
        )
    }

    @Test
    fun `parses library calls assigned to variables and chained`() {
        val jenkinsfile = """
            def lib = library('assigned-lib@v1')
            def namedLib = library(identifier: 'named-assigned@v2', retriever: legacySCM(scm))
            def helper = library('chained-lib@v3').com.example.Helper.new()
        """.trimIndent()

        assertEquals(
            listOf(
                LibraryReference("assigned-lib", "v1"),
                LibraryReference("named-assigned", "v2"),
                LibraryReference("chained-lib", "v3"),
            ),
            parser.parseLibraries(jenkinsfile),
        )
    }

    @Test
    fun `parses library calls nested inside declarative script, node, and helper methods`() {
        val jenkinsfile = """
            pipeline {
                agent any
                stages {
                    stage('Build') {
                        steps {
                            script {
                                library 'nested-script@main'
                            }
                        }
                    }
                }
            }

            node {
                def dynamicLib = library(identifier: 'nested-node@v4')
            }

            def loadExtra() {
                library('helper-lib@v5')
            }
        """.trimIndent()

        assertEquals(
            listOf(
                LibraryReference("nested-script", "main"),
                LibraryReference("nested-node", "v4"),
                LibraryReference("helper-lib", "v5"),
            ),
            parser.parseLibraries(jenkinsfile),
        )
    }

    @Test
    fun `ignores qualified library calls, non-script class calls, nested maps, and non-string args`() {
        val jenkinsfile = """
            other.library('qualified-lib@v1')
            this?.library('safe-lib@v1')
            items*.library('spread-lib@v1')
            library(retriever: modernSCM(identifier: 'nested-not-a-lib@v1'))
            library(123)
            library(identifier: 456)
            library()

            class Helper {
                void load() {
                    library('class-lib@v1')
                }
            }
        """.trimIndent()

        assertTrue(parser.parseLibraries(jenkinsfile).isEmpty())
    }

    @Test
    fun `parses Library annotations on static imports, static star imports, and package declarations`() {
        val staticImportFile = """
            @Library('static-lib@v1')
            import static com.example.Utils.helper

            node { helper() }
        """.trimIndent()
        val staticStarImportFile = """
            @Library('static-star-lib@v2')
            import static com.example.Utils.*

            node { helper() }
        """.trimIndent()
        val packageFile = """
            @Library('pkg-lib@v3')
            package com.example

            node { echo 'hi' }
        """.trimIndent()

        assertEquals(listOf(LibraryReference("static-lib", "v1")), parser.parseLibraries(staticImportFile))
        assertEquals(listOf(LibraryReference("static-star-lib", "v2")), parser.parseLibraries(staticStarImportFile))
        assertEquals(listOf(LibraryReference("pkg-lib", "v3")), parser.parseLibraries(packageFile))
    }
}
