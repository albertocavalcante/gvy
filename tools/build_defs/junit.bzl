# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Module extension to download JUnit jars directly.

Historical GMM (Gradle Module Metadata) resolution produced JUnit cycles.
The direct downloads remain until a released resolver candidate is verified;
this source is not evidence that current upstream still has the same defect.

Historical reports described cycles like:
- launcher -> engine -> launcher (Platform modules)
- jupiter-engine -> jupiter-params -> jupiter-engine (Jupiter modules)

Compare candidate graphs with the published POM/module metadata before
attributing these cycles to a current upstream version.

Tracking: https://github.com/albertocavalcante/gvy/issues/1621
"""

load("@bazel_tools//tools/build_defs/repo:http.bzl", "http_file")

# JUnit 6.1.3 versions
_JUNIT_VERSION = "6.1.3"

# SHA256 checksums for the jars
_JARS = {
    # JUnit Jupiter modules
    "junit-jupiter": "6b0a14075c74221de53047e363860b7d19fce802bebc152df2c35c4089c6c379",
    "junit-jupiter-api": "555d6cf20fa1710884dd01b86cc5785397ba73e21ada2d4b784f5f1a14dcafc4",
    "junit-jupiter-engine": "414559e78bbfa3bdb2eab009ac3ab1e22369ac31117c270a0bd666da115c5c6c",
    "junit-jupiter-params": "05c51cedba2c06a9770707391e006cee825876937dea580b94a265ce145d4939",
    # JUnit Platform modules
    "junit-platform-launcher": "1dec64b1fc0b7c47a11302aa5b4d37d8160c041b396e27067709ce775601a7b6",
    "junit-platform-engine": "21ad7ad3a35beda16387979317be1833a72a71d812f9a66ee4b9a7bafb56334c",
    "junit-platform-commons": "a4774ae923c109544034aeae7c762cf017fbcdd1342403ba90e0921984b608c3",
    "junit-platform-console": "913554ad65b9420936822889a7268a6793a942e5f77ad8b653b8ec05068fa3be",
    "junit-platform-reporting": "d584a16cd87da5609af5e35428ed4f40b192681a2487dc59d02ecb62f6c417c2",
}

def _junit_impl(_ctx):
    for name, sha256 in _JARS.items():
        # Determine the Maven group (jupiter vs platform)
        if name.startswith("junit-jupiter"):
            group = "org/junit/jupiter"
        else:
            group = "org/junit/platform"

        http_file(
            name = name.replace("-", "_") + "_jar",
            urls = [
                "https://repo1.maven.org/maven2/{group}/{name}/{version}/{name}-{version}.jar".format(
                    group = group,
                    name = name,
                    version = _JUNIT_VERSION,
                ),
            ],
            sha256 = sha256,
            downloaded_file_path = "{}.jar".format(name),
        )

junit = module_extension(
    implementation = _junit_impl,
)
