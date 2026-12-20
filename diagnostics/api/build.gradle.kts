// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

plugins {
    id("gvy.kotlin-library")
}

dependencies {
    implementation(libs.lsp4j)
    implementation(libs.groovy.core) // For ModuleNode type in CompilationAccessor
}
