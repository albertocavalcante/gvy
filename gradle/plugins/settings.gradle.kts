// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

pluginManagement {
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

dependencyResolutionManagement {
    // The only place Gradle repositories are declared (see CONTRIBUTING.md): a project-level block fails the build.
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        // Mirror first, Gradle Plugin Portal / Maven Central as fallback: Central rate-limits CI bursts (HTTP 429). See #1908.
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
        if (providers.environmentVariable("GVY_MAVEN_CENTRAL_FALLBACK").orNull != "false") {
            mavenCentral()
        }
        mavenLocal()
    }
    versionCatalogs {
        create("libs") {
            from(files("../libs.versions.toml"))
        }
    }
}

rootProject.name = "plugins"
