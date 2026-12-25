// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

plugins {
    id("gvy.kotlin-library")
    `maven-publish`
    `java-library`
}

tasks.jar {
    archiveBaseName.set("groovy-parser-core")
}

group = "com.github.albertocavalcante"
version = rootProject.version

dependencies {
    // Groovy compiler (for native AST conversion)
    api(project(":parser:api"))
    api(libs.groovy.core)

    // Logging
    implementation(libs.kotlin.logging)

    // Testing
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj.core)
    testRuntimeOnly(libs.junit.platform.launcher)
    // The language level check is found through ServiceLoader. Core never depends on it in production (#2884).
    testRuntimeOnly(project(":parser:native"))
    // kotlin-logging needs SLF4J impl at test runtime
    testRuntimeOnly(libs.logback.classic)
}

// Code coverage - start with 50%, increase as coverage improves
kover {
    reports {
        verify {
            rule {
                minBound(50)
            }
        }
    }
}

// Source and Javadoc JARs for publishing
java {
    withSourcesJar()
    withJavadocJar()
}

// Include the project license in the binary and source artifacts published independently.
tasks.named<Jar>("jar") {
    from(rootProject.file("LICENSE")) { into("META-INF") }
}
tasks.named<Jar>("sourcesJar") {
    from(rootProject.file("LICENSE")) { into("META-INF") }
}

// Publishing configuration for GitHub Packages
publishing {
    val repoPath = "albertocavalcante/gvy"
    val repoUrl = "https://github.com/$repoPath"

    publications {
        create<MavenPublication>("maven") {
            artifactId = "groovyparser-core"
            from(components["java"])

            pom {
                name.set("GroovyParser Core")
                description.set(
                    "A standalone Groovy parsing library with JavaParser-inspired API. " +
                        "Provides a type-safe AST representation of Groovy code with visitor pattern, " +
                        "position tracking, and Jenkins CPS analysis support.",
                )
                url.set(repoUrl)

                licenses {
                    license {
                        name.set("Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0")
                    }
                }

                developers {
                    developer {
                        id.set("albertocavalcante")
                        name.set("Alberto Cavalcante")
                    }
                }

                scm {
                    connection.set("scm:git:git://github.com/$repoPath.git")
                    developerConnection.set("scm:git:ssh://github.com/$repoPath.git")
                    url.set(repoUrl)
                }
            }
        }
    }

    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/$repoPath")
            // Read lazily from the GitHubPackagesUsername / GitHubPackagesPassword Gradle properties (CI:
            // ORG_GRADLE_PROJECT_GitHubPackages*), so no environment variable becomes a configuration
            // cache input: GITHUB_ACTOR used to change between CI runs and void the cache every time.
            credentials(PasswordCredentials::class)
        }
    }
}
