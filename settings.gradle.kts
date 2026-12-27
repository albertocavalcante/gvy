// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

pluginManagement {
    includeBuild("gradle/plugins")
    repositories {
        // Maven Central mirror first, Gradle Plugin Portal (which proxies Maven Central) as fallback. See #1908.
        providers.environmentVariable("GVY_MAVEN_MIRROR_URL").orNull
            ?.takeIf { it.isNotEmpty() && it.trimEnd('/') != "https://maven-central.storage-download.googleapis.com/maven2" }
            ?.let { mirror ->
                // Validate before repository resolution, including standalone builds and CI jobs.
                val endpoint = runCatching { java.net.URI(mirror) }.getOrNull()
                val host = endpoint?.host?.lowercase()?.trimEnd('.')
                val centralHosts =
                    listOf("repo1.maven.org", "repo.maven.apache.org", "central.sonatype.com", "central.sonatype.org")
                val httpsMirror =
                    endpoint != null && host != null &&
                        Regex("https://[a-zA-Z0-9.-]+(?::[0-9]+)?(?:/[a-zA-Z0-9._~%/+\\-]*)?").matches(mirror) &&
                        endpoint.port in -1..65535 &&
                        centralHosts.none { host == it || host.endsWith(".$it") }
                val localMirror =
                    providers.environmentVariable("GITHUB_ACTIONS").orNull != "true" &&
                        endpoint?.scheme == "file" && endpoint.rawAuthority == null &&
                        endpoint.rawQuery == null && endpoint.rawFragment == null &&
                        endpoint.path?.startsWith("/") == true
                require(
                    httpsMirror || localMirror,
                ) { "Invalid GVY_MAVEN_MIRROR_URL; use a credential-free HTTPS mirror" }
                maven {
                    name = "OwnedMavenCentralMirror"
                    url = uri(mirror)
                    allowInsecureContinueWhenDisabled = true
                }
            }
        maven {
            name = "MavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            allowInsecureContinueWhenDisabled = true // fall through to Central when the mirror is unreachable
        }
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    // The only place Gradle repositories are declared (see CONTRIBUTING.md): a project-level block fails the build.
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        // Mirror first, Maven Central as fallback: Central rate-limits CI bursts (HTTP 429). See #1908.
        providers.environmentVariable("GVY_MAVEN_MIRROR_URL").orNull
            ?.takeIf { it.isNotEmpty() && it.trimEnd('/') != "https://maven-central.storage-download.googleapis.com/maven2" }
            ?.let { mirror ->
                // Validate before repository resolution, including standalone builds and CI jobs.
                val endpoint = runCatching { java.net.URI(mirror) }.getOrNull()
                val host = endpoint?.host?.lowercase()?.trimEnd('.')
                val centralHosts =
                    listOf("repo1.maven.org", "repo.maven.apache.org", "central.sonatype.com", "central.sonatype.org")
                val httpsMirror =
                    endpoint != null && host != null &&
                        Regex("https://[a-zA-Z0-9.-]+(?::[0-9]+)?(?:/[a-zA-Z0-9._~%/+\\-]*)?").matches(mirror) &&
                        endpoint.port in -1..65535 &&
                        centralHosts.none { host == it || host.endsWith(".$it") }
                val localMirror =
                    providers.environmentVariable("GITHUB_ACTIONS").orNull != "true" &&
                        endpoint?.scheme == "file" && endpoint.rawAuthority == null &&
                        endpoint.rawQuery == null && endpoint.rawFragment == null &&
                        endpoint.path?.startsWith("/") == true
                require(
                    httpsMirror || localMirror,
                ) { "Invalid GVY_MAVEN_MIRROR_URL; use a credential-free HTTPS mirror" }
                maven {
                    name = "OwnedMavenCentralMirror"
                    url = uri(mirror)
                    allowInsecureContinueWhenDisabled = true
                }
            }
        maven {
            name = "MavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            allowInsecureContinueWhenDisabled = true // fall through to Central when the mirror is unreachable
        }
        if (providers.environmentVariable("GVY_MAVEN_CENTRAL_FALLBACK").orNull != "false") {
            mavenCentral()
        }
        mavenLocal()
        // Google Maven repository for androidx dependencies (required by Compose)
        google()
        // Gradle repository for Tooling API
        maven { url = uri("https://repo.gradle.org/gradle/libs-releases") }
    }
}

rootProject.name = "gvy"

include("fmt")
include("markdown")
include("parser:api")
include("parser:native")
include("parser:core")
include("parser:rewrite")
include("common")
// Thread-safe state primitives; the only module that opts into the stdlib's experimental atomics (#2474).
include("common:concurrent")
include("source")
// Facts file format for JVM artifacts: model, writer and reader. Depends on the Kotlin stdlib and the JDK only.
include("jvm-metadata:facts")
// Reads class files into the facts model with ASM; the server does not depend on it yet.
include("jvm-metadata:facts-builder")
include("gls")
include("launcher")
include("indexer:core")
include("indexer:scip")
include("indexer:lsif")
include("tests")
include("diagnostics:api")
include("diagnostics:codenarc")
include("diagnostics:sarif")
include("jenkins")
include("dsl:gdsl")
include("dsl:dsld")
include("build-tool")
include("ext:spock")
include("ext:testing")
include("test-utils")
include("ext:junit")
include("jupyter:kernel-core")
include("jupyter:kernels:groovy")
include("repl")
include("tools:jenkins-extractor")
// Custom detekt rules that run in the same `lint` task as the built-in ones (no type resolution needed).
include("tools:detekt-rules")
include("viz:ast-model")
include("viz:desktop")
include("semantics:core")
// Use non-colliding name to avoid conflict with parser:native
include("semantics-native")
project(":semantics-native").projectDir = file("semantics/native")

// OpenRewrite CodeNarc auto-fix recipes
include("refactor:openrewrite:rewrite-codenarc")
project(":refactor:openrewrite:rewrite-codenarc").projectDir = file("refactor/openrewrite/rewrite-codenarc")

// BSP (Build Server Protocol) modules - reusable infrastructure
include("bsp:bsp-core")
project(":bsp:bsp-core").projectDir = file("bsp/bsp-core")

// Maven BSP Server
include("bsp:maven-bsp")
project(":bsp:maven-bsp").projectDir = file("bsp/maven-bsp")

// Schemas module - Wire protobuf definitions for type sharing
include("schemas")

// Reports modules - shared utilities for report parsing
include("reports:api")
project(":reports:api").projectDir = file("reports/api")
include("reports:coverage")
project(":reports:coverage").projectDir = file("reports/coverage")
include("reports:results")
project(":reports:results").projectDir = file("reports/results")
