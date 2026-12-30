// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

plugins {
    id("gvy.kotlin-library")
    `java-library`
}

group = "com.github.albertocavalcante"
version = rootProject.version

dependencies {
    api(project(":parser:api"))

    // OpenRewrite Groovy parser (same as groovy-formatter)
    implementation(libs.rewrite.groovy) {
        exclude(group = "org.openrewrite.tools", module = "jgit")
        exclude(group = "net.java.dev.jna", module = "jna")
        exclude(group = "net.java.dev.jna", module = "jna-platform")
    }
    implementation(libs.groovy.core)
    implementation(libs.kotlin.logging)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.logback.classic)
}

configurations.configureEach {
    exclude(group = "org.codehaus.groovy")
}
