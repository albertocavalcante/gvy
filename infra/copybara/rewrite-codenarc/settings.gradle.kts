// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

pluginManagement {
    repositories {
        providers.environmentVariable("GVY_MAVEN_MIRROR_URL").orNull
            ?.takeIf { it.isNotBlank() && it.trimEnd('/') != "https://maven-central.storage-download.googleapis.com/maven2" }
            ?.let { mirror ->
                maven {
                    name = "OwnedMavenCentralMirror"
                    url = uri(mirror)
                    allowInsecureContinueWhenDisabled = true
                }
            }
        maven {
            name = "MavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            allowInsecureContinueWhenDisabled = true
        }
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        providers.environmentVariable("GVY_MAVEN_MIRROR_URL").orNull
            ?.takeIf { it.isNotBlank() && it.trimEnd('/') != "https://maven-central.storage-download.googleapis.com/maven2" }
            ?.let { mirror ->
                maven {
                    name = "OwnedMavenCentralMirror"
                    url = uri(mirror)
                    allowInsecureContinueWhenDisabled = true
                }
            }
        maven {
            name = "MavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            allowInsecureContinueWhenDisabled = true
        }
        if (providers.environmentVariable("GVY_MAVEN_CENTRAL_FALLBACK").orNull != "false") {
            mavenCentral()
        }
    }
}

rootProject.name = "rewrite-codenarc"
