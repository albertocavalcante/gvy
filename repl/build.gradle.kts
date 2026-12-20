// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

plugins {
    id("gvy.kotlin-library")
}

dependencies {
    // Groovy runtime for execution
    implementation(libs.groovy.core)

    // Apache Ivy - required for Groovy's @Grab annotation (Grape dependency management)
    // Without this, code using @Grab will fail with NoClassDefFoundError: org/apache/ivy/util/MessageLogger
    runtimeOnly(libs.ivy)

    // Logging
    implementation(libs.kotlin.logging)
    runtimeOnly(libs.logback.classic)

    // Testing
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj.core)
    testRuntimeOnly(libs.junit.platform.launcher)
}
