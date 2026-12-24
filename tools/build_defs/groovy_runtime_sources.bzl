"""Pinned core Groovy sources for offline, version-matched navigation (tracking: gvy#1822)."""

load("@bazel_tools//tools/build_defs/repo:http.bzl", "http_file")

def _groovy_runtime_sources_impl(module_ctx):
    text = module_ctx.read(Label("//tools/source-bundle:groovy-runtime.properties"))
    pins = dict([line.split("=", 1) for line in text.splitlines() if line and not line.startswith("#")])
    group = pins["group"]
    module = pins["module"]
    version = pins["version"]
    http_file(
        name = "groovy_runtime_sources",
        downloaded_file_path = "%s-%s-sources.jar" % (module, version),
        sha256 = pins["sourceSha256"],
        urls = ["https://repo.maven.apache.org/maven2/%s/%s/%s/%s-%s-sources.jar" % (
            group.replace(".", "/"),
            module,
            version,
            module,
            version,
        )],
    )

groovy_runtime_sources = module_extension(implementation = _groovy_runtime_sources_impl)
