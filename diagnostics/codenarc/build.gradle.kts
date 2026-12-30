// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

plugins {
    id("gvy.kotlin-library")
    groovy
}

dependencies {
    implementation(project(":common"))
    implementation(project(":diagnostics:api"))
    implementation(project(":parser:api"))
    implementation(project(":parser:native"))
    implementation(project(":source"))

    // LSP4J - Language Server Protocol implementation
    implementation(libs.lsp4j)

    // CodeNarc
    implementation(libs.codenarc)
    implementation(libs.gmetrics)
    implementation(libs.groovy.core)
    implementation(libs.groovy.json)

    implementation(libs.kotlin.coroutines.core)
    implementation(libs.kotlin.logging)

    // Tests compile Jenkins files with the server's real Jenkins default imports (#2257). The main code does not
    // depend on the Jenkins module: the server passes those imports in.
    testImplementation(project(":jenkins"))
    testImplementation(libs.logback.classic)
    testImplementation("ch.qos.logback:logback-core:${libs.versions.logback.get()}")
    testImplementation(libs.slf4j.api)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlin.coroutines.test)
}

// JenkinsProfileOptInTest reads the documented `.codenarc` opt-in from the user guide (#1477), so a doc edit reruns it.
tasks.processTestResources {
    from(rootProject.file("docs/user/jenkins.md")) {
        into("docs/user")
    }
}

tasks.test {
    systemProperty(
        "junit.jupiter.tempdir.base",
        layout.buildDirectory
            .dir("tmp/junit")
            .get()
            .asFile,
    )
    testLogging {
        showStandardStreams = true
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
