// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

pluginManagement {
    repositories {
        // Maven Central mirror first, Gradle Plugin Portal (which proxies Maven Central) as fallback. See #1908.
        maven {
            name = "MavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            allowInsecureContinueWhenDisabled = true // fall through to Central when the mirror is unreachable
        }
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    // The only place Gradle repositories are declared (see AGENTS.md): a project-level block fails the build.
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        // Mirror first, Gradle Plugin Portal / Maven Central as fallback: Central rate-limits CI bursts (HTTP 429). See #1908.
        maven {
            name = "MavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            allowInsecureContinueWhenDisabled = true // fall through to Central when the mirror is unreachable
        }
        gradlePluginPortal()
        mavenCentral()
        mavenLocal()
    }
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "build-logic"
