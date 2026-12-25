// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import groovy.json.JsonSlurper
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import java.net.URI

plugins {
    kotlin("jvm") version "2.3.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
    id("com.diffplug.spotless") version "8.12.0"
}

group = "org.gvy"
version = "0.1.0-SNAPSHOT"

// TODO(#2276): standalone build; its IntelliJ platform repositories come from the plugin; move to settings when possible.
// See: https://github.com/albertocavalcante/gvy/issues/2276
repositories {
    providers
        .environmentVariable("GVY_MAVEN_MIRROR_URL")
        .orNull
        ?.takeIf {
            it.isNotEmpty() && it.trimEnd(
                '/',
            ) != "https://maven-central.storage-download.googleapis.com/maven2"
        }?.let { mirror ->
            // Validate before repository resolution, including standalone builds and CI jobs.
            val endpoint = runCatching { URI(mirror) }.getOrNull()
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
        allowInsecureContinueWhenDisabled = true
    }
    if (providers.environmentVariable("GVY_MAVEN_CENTRAL_FALLBACK").orNull != "false") {
        mavenCentral()
    }
    intellijPlatform { defaultRepositories() }
}

dependencies {
    intellijPlatform {
        val localIde = providers.gradleProperty("gvyLocalIde").orNull
        if (localIde == null) {
            intellijIdea("2025.3.1")
        } else {
            val supplied = file(localIde)
            val app =
                if (supplied.name == "Contents" && supplied.parentFile.name.endsWith(".app")) {
                    supplied.parentFile
                } else {
                    supplied
                }
            val infoFile =
                if (app.name.endsWith(".app")) {
                    app.resolve("Contents/Resources/product-info.json")
                } else {
                    app.resolve("product-info.json")
                }
            val info = JsonSlurper().parse(infoFile) as? Map<*, *>
            val productCode = info?.get("productCode")
            val buildNumber = info?.get("buildNumber")
            require(productCode == "IU" && buildNumber == "253.29346.138") {
                "gvyLocalIde must identify IntelliJ IDEA 2025.3.1 build 253.29346.138"
            }
            local(app)
        }
        testFramework(TestFrameworkType.Platform)
        pluginVerifier()
    }
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        languageVersion = KotlinVersion.KOTLIN_2_2
        apiVersion = KotlinVersion.KOTLIN_2_2
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "253.29346.138"
            untilBuild = "262.*"
        }
    }
    pluginVerification {
        ides {
            create(IntelliJPlatformType.IntellijIdea, "2025.3.1")
            create(IntelliJPlatformType.IntellijIdea, "2026.1.4")
            create(IntelliJPlatformType.IntellijIdea, "2026.2.5")
        }
    }
}

// This build is not a root subproject, so it owns its own formatter targets.
spotless {
    kotlin {
        target("src/**/*.kt")
        ktlint("1.7.1")
    }
    kotlinGradle {
        target("*.gradle.kts")
        ktlint("1.7.1")
    }
}

intellijPlatformTesting.testIde.register("testIde20262") {
    type = IntelliJPlatformType.IntellijIdea
    version = "2026.2.5"
    testFramework(TestFrameworkType.Platform)
}
