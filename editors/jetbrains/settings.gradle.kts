// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

pluginManagement {
    repositories {
        // Mirror first: the Plugin Portal answers 404 for Central-proxied jars when Central throttles. See #1908.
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
        if (providers.environmentVariable("GVY_MAVEN_CENTRAL_FALLBACK").orNull != "false") {
            mavenCentral()
        }
    }
}

rootProject.name = "gvy-jetbrains"
