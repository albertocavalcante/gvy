// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

plugins {
    id("gvy.kotlin-library")
}

group = "com.github.albertocavalcante"
version = rootProject.version

dependencies {
    implementation(project(":semantics:core"))
    implementation(project(":parser:api")) // For the varargs mark the native parser leaves
    implementation(project(":parser:core")) // For TypeSolver
    implementation(project(":common")) // For FQN and type utilities

    // Native Groovy AST
    implementation(libs.groovy.core)
    // Reads a classpath class's SourceFile attribute to tell Groovy-compiled classes apart (#1418)
    implementation(libs.asm)
    implementation(libs.kotlin.logging)

    testImplementation(kotlin("test"))
    testImplementation(project(":parser:native"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    // kotlin-logging in transitive deps needs SLF4J impl at test runtime
    testRuntimeOnly(libs.logback.classic)
}
