// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class JenkinsDefaultImportsTest {
    @Test
    fun `lists the packages workflow-cps adds to every pipeline script, in its order`() {
        // CpsGroovyShellFactory.java:104-105 at 05c0cb8: NonCPS' package, then "hudson.model", "jenkins.model"
        assertEquals(
            listOf("com.cloudbees.groovy.cps", "hudson.model", "jenkins.model"),
            JenkinsDefaultImports.STAR_IMPORTS,
        )
    }

    @Test
    fun `lists the class the shared-library plugin imports into every pipeline script`() {
        // LibraryDecorator.java:62-64 at pipeline-groovy-lib-plugin c95f70d: ic.addImports(Library.class.getName())
        assertEquals(listOf("org.jenkinsci.plugins.workflow.libs.Library"), JenkinsDefaultImports.CLASS_IMPORTS)
    }
}
