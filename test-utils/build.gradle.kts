// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

plugins {
    id("gvy.kotlin-library")
}

dependencies {
    // Core dependencies for parsing and common utilities
    api(project(":parser:native"))
    api(project(":common"))

    // Testing frameworks
    api(libs.junit.jupiter)
    api(libs.kotlin.test)
    api(libs.mockk)
    api(libs.assertj.core)
    api(libs.kotlin.coroutines.test)

    // Logging
    implementation(libs.kotlin.logging)
}

// Skip coverage verification for test utilities module
tasks.named("koverVerify") {
    enabled = false
}
