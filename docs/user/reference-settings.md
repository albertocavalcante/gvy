<!-- SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# VS Code settings

These entries come from extension manifests. Manifest declarations alone cannot establish runtime support. The
[v0.5.4 manifest](../website/stable-v0.5.4-package.json) is a verified historical VSIX snapshot. The
[current manifest](../../editors/code/package.json) describes the checkout.

## Current checkout

Contributes SHA-256 `8d4d28ddc3708ddb4817a4827fc0b0b91b928da08096c9d42a900e651775b750`.

For each setting, the first observed tag is the earliest inspected source manifest at `editors/code/package.json`. It
can predate working runtime support. The example shows JSON for settings.json. Replace sample paths with actual paths. A
missing manifest default means the manifest does not declare a default. Consult the setting description for fallback
behavior. Download the [current JSON schema](https://albertocavalcante.github.io/gvy/settings.schema.json) for
machine-readable constraints.

### groovy.ai.tools.allowed

**Type** array of string. **Default** `["all"]`. **Scope** machine. **First observed tag** v0.4.6.

List of allowed tools. Use ['all'] to enable all tools, or specify individual tool names (e.g., ['groovy_find_symbol']).

**Example** `{"groovy.ai.tools.allowed":["all"]}`

### groovy.ai.tools.enabled

**Type** boolean. **Default** `false`. **Scope** machine. **First observed tag** v0.4.6.

Master switch to enable AI tools (e.g., symbol search, definition lookup) for LLMs.

**Example** `{"groovy.ai.tools.enabled":false}`

### groovy.bsp.enabled

**Type** boolean. **Default** `false`. **Scope** machine. **First observed tag** No tagged declaration verified.

Use Build Server Protocol connection files (`.bsp/*.json`) found in the workspace, for example for Bazel, sbt or Mill.
Off by default: connecting to a build server runs the command line its connection file names, and that file can come
with the workspace. Starts the language server with `--enable-bsp`. Can only be set in user (or remote machine)
settings. Requires a server restart.

**Example** `{"groovy.bsp.enabled":false}`

### groovy.codelens.test.enabled

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** v0.5.0.

Enable CodeLens for test Run/Debug buttons

**Example** `{"groovy.codelens.test.enabled":true}`

### groovy.codelens.test.source

**Type** string (`"lsp"`, `"extension"`, `"both"`). **Default** `"lsp"`. **Scope** No manifest scope. **First observed
tag** v0.5.0.

Source for test Run/Debug/Coverage CodeLens

- `"lsp"`: Use Language Server CodeLens (AST-based, more accurate)
- `"extension"`: Use traditional Extension CodeLens (fallback mode)
- `"both"`: Show CodeLens from both sources

**Example** `{"groovy.codelens.test.source":"lsp"}`

### groovy.codenarc.autoDetect

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** v0.4.6.

Automatically detect project type (Jenkins, Gradle, Spock) and apply appropriate CodeNarc ruleset

**Example** `{"groovy.codenarc.autoDetect":true}`

### groovy.codenarc.enabled

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** v0.4.6.

Enable CodeNarc static analysis for Groovy files

**Example** `{"groovy.codenarc.enabled":true}`

### groovy.codenarc.propertiesFile

**Type** string. **Default** No manifest default. **Scope** machine. **First observed tag** v0.4.6.

Path to a custom CodeNarc .properties file. If not set, auto-detection is used. Rulesets (.groovy) from the workspace
are never evaluated.

**Example** `{"groovy.codenarc.propertiesFile":"/path/to/codenarc.properties"}`

### groovy.compilation.cacheMaxEntries

**Type** integer (minimum 1). **Default** `300`. **Scope** No manifest scope. **First observed tag** v0.5.5.

Maximum number of compiled files kept in memory. Open documents are always kept; the least recently used closed files
beyond this are evicted and recompiled on next use.

**Example** `{"groovy.compilation.cacheMaxEntries":300}`

### groovy.compilation.incrementalThreshold

**Type** number (minimum 1). **Default** `50`. **Scope** No manifest scope. **First observed tag** v0.4.6.

Number of files changed to trigger full workspace recompilation

**Example** `{"groovy.compilation.incrementalThreshold":50}`

### groovy.compilation.maxWorkspaceFiles

**Type** number (minimum 1). **Default** `500`. **Scope** No manifest scope. **First observed tag** v0.4.6.

Maximum number of files to compile in workspace mode. Larger projects automatically use single-file mode.

**Example** `{"groovy.compilation.maxWorkspaceFiles":500}`

### groovy.compilation.mode

**Type** string (`"workspace"`, `"single-file"`). **Default** `"workspace"`. **Scope** No manifest scope. **First
observed tag** v0.4.6.

Compilation mode for Groovy files

- `"workspace"`: Compile all files together for full project context (slower, more accurate)
- `"single-file"`: Compile each file independently for faster feedback (may miss cross-file errors)

**Example** `{"groovy.compilation.mode":"workspace"}`

### groovy.configuration.runtimes

**Type** array of object (name (required): string (`"JDK-8"`, `"JDK-11"`, `"JDK-17"`, `"JDK-21"`, `"JDK-22"`,
`"JDK-23"`, `"JDK-24"`, `"JDK-25"`); path (required): string; default (optional): boolean). **Default** `[]`. **Scope**
machine. **First observed tag** v0.5.0.

Map Java versions to local JDK installations. Used to select the appropriate JDK for projects with specific version
requirements.

- `"name"`: Identifier for this JDK (e.g., 'JDK-8', 'JDK-17')
- `"path"`: Absolute path to the JDK installation directory
- `"default"`: Reserved for future use. Currently not interpreted by the extension.

**Example** `{"groovy.configuration.runtimes":[{"name":"JDK-17","path":"/path/to/jdk-17"}]}`

### groovy.fileExecution.arguments

**Type** array of string. **Default** `[]`. **Scope** No manifest scope. **First observed tag** v0.5.5.

Arguments passed to the Groovy program.

**Example** `{"groovy.fileExecution.arguments":["hello"]}`

### groovy.fileExecution.classpath

**Type** array of string. **Default** `[]`. **Scope** No manifest scope. **First observed tag** v0.5.5.

Additional file execution classpath entries.

**Example** `{"groovy.fileExecution.classpath":["/path/to/dependency.jar"]}`

### groovy.fileExecution.environment

**Type** object with string values. **Default** `{}`. **Scope** No manifest scope. **First observed tag** v0.5.5.

Environment variables for file execution.

**Example** `{"groovy.fileExecution.environment":{"GREETING":"hello"}}`

### groovy.fileExecution.javaExecutable

**Type** string. **Default** No manifest default. **Scope** machine. **First observed tag** v0.5.5.

Java executable used for file execution.

**Example** `{"groovy.fileExecution.javaExecutable":"/path/to/jdk-17/bin/java"}`

### groovy.fileExecution.jvmArguments

**Type** array of string. **Default** `[]`. **Scope** No manifest scope. **First observed tag** v0.5.5.

JVM arguments for file execution.

**Example** `{"groovy.fileExecution.jvmArguments":["-Xmx512m"]}`

### groovy.fileExecution.localRuntime

**Type** array of string. **Default** No manifest default. **Scope** machine. **First observed tag** v0.5.5.

Ordered local Groovy runtime JAR paths used when no explicit or project runtime is available.

**Example** `{"groovy.fileExecution.localRuntime":["/path/to/groovy.jar"]}`

### groovy.fileExecution.runtime

**Type** array of string. **Default** No manifest default. **Scope** machine. **First observed tag** v0.5.5.

Ordered Groovy runtime JAR paths used for file execution.

**Example** `{"groovy.fileExecution.runtime":["/path/to/groovy.jar"]}`

### groovy.fileExecution.workingDirectory

**Type** string. **Default** No manifest default. **Scope** No manifest scope. **First observed tag** v0.5.5.

Working directory for file execution.

**Example** `{"groovy.fileExecution.workingDirectory":"/path/to/project"}`

### groovy.format.enable

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** v0.4.6.

Enable/disable code formatting for Groovy files

**Example** `{"groovy.format.enable":true}`

### groovy.gradle.buildStrategy

**Type** string (`"auto"`, `"gradle"`, `"maven"`). **Default** `"auto"`. **Scope** No manifest scope. **First observed
tag** v0.5.0.

Build tool strategy for dependency resolution.

**Example** `{"groovy.gradle.buildStrategy":"auto"}`

### groovy.gradle.daemon.idleTimeoutMinutes

**Type** integer (minimum 1, maximum 180). **Default** `10`. **Scope** machine. **First observed tag** v0.5.5.

Minutes the Gradle daemon started for dependency resolution stays alive while idle before it exits (Gradle's own default
is 3 hours). Applies to daemons started after the server starts. Values below 1 use the default; values above 180 are
capped at 180. Machine-scoped so a repository cannot keep a JVM alive.

**Example** `{"groovy.gradle.daemon.idleTimeoutMinutes":10}`

### groovy.gradle.targetClasspaths.enabled

**Type** boolean. **Default** `false`. **Scope** machine. **First observed tag** v0.5.5.

Compile each Gradle source set's files against that source set's own compile classpath (for example, test-only
dependencies stay out of `main`). Runs one more Gradle Tooling API operation per dependency resolution, so the classpath
appears later. Can only be set in user (or remote machine) settings, because it runs the build's configuration.

**Example** `{"groovy.gradle.targetClasspaths.enabled":false}`

### groovy.hover.actions.enable

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Show quick action links in the hover footer.

**Example** `{"groovy.hover.actions.enable":true}`

### groovy.hover.actions.gotoTypeDef.enable

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Include Go to Type Definition action links in hover tooltips.

**Example** `{"groovy.hover.actions.gotoTypeDef.enable":true}`

### groovy.hover.actions.implementations.enable

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Include Implementations action links in hover tooltips.

**Example** `{"groovy.hover.actions.implementations.enable":true}`

### groovy.hover.actions.references.enable

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Include References action links in hover tooltips.

**Example** `{"groovy.hover.actions.references.enable":true}`

### groovy.hover.actions.run.enable

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Include Run and Debug action links in hover tooltips for runnable scripts and tests.

**Example** `{"groovy.hover.actions.run.enable":true}`

### groovy.hover.actions.showAst.enable

**Type** boolean. **Default** `false`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Include a Show AST action link in hover tooltips.

**Example** `{"groovy.hover.actions.showAst.enable":false}`

### groovy.hover.actions.superMethod.enable

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Include Go to Super Method action links in hover tooltips for overriding methods.

**Example** `{"groovy.hover.actions.superMethod.enable":true}`

### groovy.hover.enabled

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Enable rich Groovy hover tooltips.

**Example** `{"groovy.hover.enabled":true}`

### groovy.hover.evaluateConstants

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Display compile-time constant values in hover tooltips when available.

**Example** `{"groovy.hover.evaluateConstants":true}`

### groovy.hover.literals

**Type** string (`"contextual"`, `"all"`, `"off"`). **Default** `"contextual"`. **Scope** No manifest scope. **First
observed tag** No tagged declaration verified.

Controls when hover tooltips are shown for literals.

- `"contextual"`: Show hover details only for literals with extra context (such as hex values, GStrings, or map keys)
- `"all"`: Show hover tooltips for all literals
- `"off"`: Disable hover tooltips on literals

**Example** `{"groovy.hover.literals":"contextual"}`

### groovy.hover.maxDocumentationLines

**Type** integer (minimum 1, maximum 50). **Default** `6`. **Scope** No manifest scope. **First observed tag** No tagged
declaration verified.

Maximum number of documentation lines shown in a hover tooltip before truncation.

**Example** `{"groovy.hover.maxDocumentationLines":6}`

### groovy.hover.maxSubstitutionLength

**Type** integer (minimum 8, maximum 120). **Default** `28`. **Scope** No manifest scope. **First observed tag** No
tagged declaration verified.

Maximum character length for inline generic type substitution display before collapsing.

**Example** `{"groovy.hover.maxSubstitutionLength":28}`

### groovy.hover.selectionRange.enable

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Show expression type hover for short selected expressions (up to 3 lines and 200 characters).

**Example** `{"groovy.hover.selectionRange.enable":true}`

### groovy.hover.showAnnotations

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Display annotations on declarations in hover tooltips.

**Example** `{"groovy.hover.showAnnotations":true}`

### groovy.hover.showAstTransformDetails

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Show AST transformation details (such as @CompileStatic, @Immutable, or @Delegate) in hover tooltips.

**Example** `{"groovy.hover.showAstTransformDetails":true}`

### groovy.hover.showFullyQualifiedNames

**Type** string (`"breadcrumb"`, `"always"`, `"never"`). **Default** `"breadcrumb"`. **Scope** No manifest scope.
**First observed tag** No tagged declaration verified.

Controls how fully qualified type names are displayed in hover tooltips.

- `"breadcrumb"`: Show package or enclosing type as a header breadcrumb and keep signatures concise
- `"always"`: Always display fully qualified type names in hover signatures
- `"never"`: Omit package breadcrumbs and display simple type names

**Example** `{"groovy.hover.showFullyQualifiedNames":"breadcrumb"}`

### groovy.hover.showInferredTypes

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Display inferred types for def declarations, closures, and dynamic expressions in hover tooltips.

**Example** `{"groovy.hover.showInferredTypes":true}`

### groovy.hover.showModifiers

**Type** string (`"minimal"`, `"all"`, `"none"`). **Default** `"minimal"`. **Scope** No manifest scope. **First observed
tag** No tagged declaration verified.

Controls which modifiers are shown in hover signatures.

- `"minimal"`: Show only notable modifiers such as static, final, abstract, or private
- `"all"`: Show all explicit and inferred modifiers
- `"none"`: Omit modifiers from hover signatures

**Example** `{"groovy.hover.showModifiers":"minimal"}`

### groovy.hover.showOverloadCount

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Show the number of additional overloaded methods in method hover tooltips.

**Example** `{"groovy.hover.showOverloadCount":true}`

### groovy.hover.themeColors.enable

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** No tagged declaration
verified.

Use VS Code theme color accents in hover headers while keeping documentation trust-isolated.

**Example** `{"groovy.hover.themeColors.enable":true}`

### groovy.java.home

**Type** string. **Default** No manifest default. **Scope** machine. **First observed tag** v0.4.6.

DEPRECATED: Use groovy.languageServer.javaHome

Use 'groovy.languageServer.javaHome' instead. This setting will be removed in a future version.

**Example** `{"groovy.java.home":"/path/to/jdk-17"}`

### groovy.jdk.suppressMismatchWarning

**Type** boolean. **Default** `false`. **Scope** resource. **First observed tag** v0.5.0.

Suppress warnings when LSP JDK version is newer than project target. Set this if you intentionally use a newer JDK and
accept potential 'Unsupported class file major version' errors.

**Example** `{"groovy.jdk.suppressMismatchWarning":false}`

### groovy.jenkins.filePatterns

**Type** array of string. **Default**
`["Jenkinsfile","Jenkinsfile.*","Jenkinsfile-*","Jenkinsfile_*","*.jenkinsfile","*.Jenkinsfile","vars/*.groovy"]`.
**Scope** No manifest scope. **First observed tag** v0.4.6.

File patterns to recognize as Jenkins Pipeline files. A pattern without / matches the file name in any folder; a pattern
with / matches the path relative to the workspace folder (use **/vars/*.groovy for any depth).

```json
{
  "groovy.jenkins.filePatterns": [
    "Jenkinsfile",
    "Jenkinsfile.*",
    "Jenkinsfile-*",
    "Jenkinsfile_*",
    "*.jenkinsfile",
    "*.Jenkinsfile",
    "vars/*.groovy"
  ]
}
```

### groovy.jenkins.gdslExecution.enabled

**Type** boolean. **Default** `false`. **Scope** machine. **First observed tag** v0.4.8.

Enable execution of GDSL scripts. Disabled by default for security because GDSL runs arbitrary Groovy code. Can only be
set in user (or remote machine) settings, never by a workspace.

**Example** `{"groovy.jenkins.gdslExecution.enabled":false}`

### groovy.jenkins.gdslPaths

**Type** array of string. **Default** `[]`. **Scope** machine. **First observed tag** v0.4.6.

Paths to IntelliJ GDSL files for DSL enhancements. GDSL files provide dynamic method and property contributions for
pipeline DSLs. Can only be set in user (or remote machine) settings, because the scripts run in the server.

**Example** `{"groovy.jenkins.gdslPaths":["/path/to/jenkins.gdsl"]}`

### groovy.jenkins.includeDefaultPlugins

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** v0.4.6.

Include Groovy LSP built-in default Jenkins plugins (recommended)

**Example** `{"groovy.jenkins.includeDefaultPlugins":true}`

### groovy.jenkins.plugins

**Type** array of string. **Default** `[]`. **Scope** No manifest scope. **First observed tag** v0.4.6.

Additional Jenkins plugins to include (plugin IDs, e.g. 'workflow-basic-steps')

**Example** `{"groovy.jenkins.plugins":["workflow-basic-steps"]}`

### groovy.jenkins.pluginsTxtPath

**Type** string. **Default** No manifest default. **Scope** No manifest scope. **First observed tag** v0.4.6.

Explicit path to Jenkins plugins.txt (overrides auto-discovery)

**Example** `{"groovy.jenkins.pluginsTxtPath":"/path/to/plugins.txt"}`

### groovy.jenkins.sharedLibraries

**Type** array of object (name (required): string; jar (required): string; sourcesJar (optional): string). **Default**
`[]`. **Scope** No manifest scope. **First observed tag** v0.4.6.

Jenkins shared libraries configuration. Each library provides custom pipeline steps and DSL extensions.

- `"name"`: Library name (e.g., 'my-pipeline-lib')
- `"jar"`: Absolute path to library JAR file
- `"sourcesJar"`: Absolute path to library sources JAR (optional, for navigation)

**Example** `{"groovy.jenkins.sharedLibraries":[{"name":"my-pipeline-lib","jar":"/path/to/library.jar"}]}`

### groovy.languageServer.javaHome

**Type** string. **Default** No manifest default. **Scope** machine. **First observed tag** v0.5.0.

Path to Java home for running the Groovy Language Server (requires Java 17+). If not set, auto-detected.

**Example** `{"groovy.languageServer.javaHome":"/path/to/jdk-17"}`

### groovy.project.javaHome

**Type** string. **Default** No manifest default. **Scope** machine. **First observed tag** v0.5.0.

Path to Java home for project build/test execution (Maven, Gradle). If not set, uses system JAVA_HOME.

**Example** `{"groovy.project.javaHome":"/path/to/project-jdk"}`

### groovy.server.logLevel

**Type** string (`"error"`, `"warn"`, `"info"`, `"debug"`, `"trace"`). **Default** `"info"`. **Scope** No manifest
scope. **First observed tag** v0.5.0.

Logging level for the language server.

**Example** `{"groovy.server.logLevel":"info"}`

### groovy.server.maxNumberOfProblems

**Type** number. **Default** `100`. **Scope** resource. **First observed tag** v0.4.6.

Controls the maximum number of problems produced by the server.

**Example** `{"groovy.server.maxNumberOfProblems":100}`

### groovy.server.path

**Type** string. **Default** No manifest default. **Scope** machine. **First observed tag** v0.4.6.

Absolute path to a custom Groovy Language Server JAR. If not set, the embedded server is used.

**Example** `{"groovy.server.path":"/path/to/gls.jar"}`

### groovy.server.startTimeoutSeconds

**Type** number (minimum 0, maximum 2147483). **Default** `120`. **Scope** No manifest scope. **First observed tag**
v0.5.0.

Seconds to wait for the language server to start before giving up and stopping it, so Stop and Restart stay usable. Set
to 0 to wait indefinitely.

**Example** `{"groovy.server.startTimeoutSeconds":120}`

### groovy.server.vmargs

**Type** array of string. **Default** `[]`. **Scope** machine. **First observed tag** v0.5.3.

Extra JVM options for the language server, for example ["-Xmx4g"]. They are appended after the built-in defaults (see
groovy.server.vmargsDefaults), so for -X/-XX options yours win. A default is dropped only when it would conflict with
yours: -Xmx2g when you set a maximum heap (-Xmx, -XX:MaxRAMPercentage, ...) or an initial heap above 2g, -Xms64m when
your maximum is below 64m, a HeapFreeRatio default when your other bound would contradict it. Selecting another
collector such as -XX:+UseParallelGC drops the defaults that only apply to G1. JAVA_TOOL_OPTIONS, JDK_JAVA_OPTIONS and
_JAVA_OPTIONS are not passed to the language server, nor to the build tools it starts (Gradle, Maven); use
groovy.server.vmargs for the server, and the build tool's own configuration (for example org.gradle.jvmargs or
MAVEN_OPTS) for options such as trust stores or proxies. @argfiles, -XX:VMOptionsFile and -XX:Flags are not inspected.
Upgrade note: a custom list here no longer replaces the defaults; set groovy.server.vmargsDefaults to false to restore
that. Non-string entries are ignored. Requires a server restart.

**Example** `{"groovy.server.vmargs":[]}`

### groovy.server.vmargsDefaults

**Type** boolean. **Default** `true`. **Scope** machine. **First observed tag** v0.5.5.

Prepend the built-in memory-friendly JVM defaults (-XX:+ExitOnOutOfMemoryError -Xms64m -Xmx2g -XX:+UseG1GC
-XX:G1PeriodicGCInterval=60000 -XX:MinHeapFreeRatio=20 -XX:MaxHeapFreeRatio=40 -XX:+UseStringDeduplication) to
groovy.server.vmargs. Set to false to pass only groovy.server.vmargs (the stdout-safe -Xlog and
-XX:+DisplayVMOutputToStderr flags are always added first; a -Xlog option of yours must name :stderr). Requires a server
restart.

**Example** `{"groovy.server.vmargsDefaults":true}`

### groovy.statusBar.clickAction

**Type** string (`"menu"`, `"logs"`, `"restart"`). **Default** `"menu"`. **Scope** No manifest scope. **First observed
tag** v0.5.0.

Action to perform when clicking the status bar item

- `"menu"`: Open the server action menu
- `"logs"`: Open the server output logs
- `"restart"`: Restart the language server

**Example** `{"groovy.statusBar.clickAction":"menu"}`

### groovy.statusBar.show

**Type** string (`"always"`, `"onGroovyFile"`, `"never"`). **Default** `"onGroovyFile"`. **Scope** No manifest scope.
**First observed tag** v0.5.0.

When to show the Groovy server status bar item

- `"always"`: Always show the status bar item
- `"onGroovyFile"`: Only show when editing Groovy files
- `"never"`: Never show the status bar item

**Example** `{"groovy.statusBar.show":"onGroovyFile"}`

### groovy.trace.server

**Type** string (`"off"`, `"messages"`, `"verbose"`). **Default** `"off"`. **Scope** No manifest scope. **First observed
tag** v0.4.6.

Verbosity of the language server protocol trace. Tracing is recorded only while the **Groovy Language Server Trace**
output channel's log level is set to Trace (Output view > gear icon > Set Log Level).

**Example** `{"groovy.trace.server":"off"}`

### groovy.update.checkIntervalHours

**Type** number (minimum 1). **Default** `24`. **Scope** No manifest scope. **First observed tag** v0.4.6.

Hours between automatic update checks (minimum: 1)

**Example** `{"groovy.update.checkIntervalHours":24}`

### groovy.update.checkOnStartup

**Type** boolean. **Default** `true`. **Scope** No manifest scope. **First observed tag** v0.4.6.

Check for Language Server updates when the extension is activated

**Example** `{"groovy.update.checkOnStartup":true}`

### groovy.update.notifications

**Type** string (`"off"`, `"onlyWhenOutdated"`, `"always"`). **Default** `"onlyWhenOutdated"`. **Scope** No manifest
scope. **First observed tag** v0.4.6.

When to show update notifications

- `"off"`: Disable update notifications
- `"onlyWhenOutdated"`: Show notification only when a new version is available
- `"always"`: Always show notification after checking for updates

**Example** `{"groovy.update.notifications":"onlyWhenOutdated"}`

## Stable v0.5.4

Historical snapshot of the packaged v0.5.4 VSIX at tag commit `c441b8451ceed18a899a5d12369e1139b01ef9d7`. VSIX SHA-256
`128a9f76b8595611196890b4305702b8005335f64b75f1f83e24f6172196a93b`; manifest SHA-256
`db861176b359244c84713f0f77711e0ac4fadbf5d042a60eeb826640b3cb9f4e`.

| Setting                                   | Default                           | Description                                                                                                                                                                                                                                                               |
| ----------------------------------------- | --------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `groovy.ai.tools.allowed`                 | `["all"]`                         | List of allowed tools. Use ['all'] to enable all tools, or specify individual tool names (e.g., ['groovy_find_symbol']).                                                                                                                                                  |
| `groovy.ai.tools.enabled`                 | `false`                           | Master switch to enable AI tools (e.g., symbol search, definition lookup) for LLMs.                                                                                                                                                                                       |
| `groovy.codelens.test.enabled`            | `true`                            | Enable CodeLens for test Run/Debug buttons                                                                                                                                                                                                                                |
| `groovy.codelens.test.source`             | `"lsp"`                           | Source for test Run/Debug/Coverage CodeLens                                                                                                                                                                                                                               |
| `groovy.codenarc.autoDetect`              | `true`                            | Automatically detect project type (Jenkins, Gradle, Spock) and apply appropriate CodeNarc ruleset                                                                                                                                                                         |
| `groovy.codenarc.enabled`                 | `true`                            | Enable CodeNarc static analysis for Groovy files                                                                                                                                                                                                                          |
| `groovy.codenarc.propertiesFile`          | `not specified`                   | Path to custom CodeNarc configuration file (.properties or .groovy). If not set, auto-detection is used.                                                                                                                                                                  |
| `groovy.compilation.incrementalThreshold` | `50`                              | Number of files changed to trigger full workspace recompilation                                                                                                                                                                                                           |
| `groovy.compilation.maxWorkspaceFiles`    | `500`                             | Maximum number of files to compile in workspace mode. Larger projects automatically use single-file mode.                                                                                                                                                                 |
| `groovy.compilation.mode`                 | `"workspace"`                     | Compilation mode for Groovy files                                                                                                                                                                                                                                         |
| `groovy.configuration.runtimes`           | `[]`                              | Map Java versions to local JDK installations. Used to select the appropriate JDK for projects with specific version requirements.                                                                                                                                         |
| `groovy.format.enable`                    | `true`                            | Enable/disable code formatting for Groovy files                                                                                                                                                                                                                           |
| `groovy.gradle.buildStrategy`             | `"auto"`                          | Build tool strategy for dependency resolution.                                                                                                                                                                                                                            |
| `groovy.java.home`                        | `not specified`                   | DEPRECATED: Use groovy.languageServer.javaHome                                                                                                                                                                                                                            |
| `groovy.jdk.suppressMismatchWarning`      | `false`                           | Suppress warnings when LSP JDK version is newer than project target. Set this if you intentionally use a newer JDK and accept potential 'Unsupported class file major version' errors.                                                                                    |
| `groovy.jenkins.filePatterns`             | `["Jenkinsfile","vars/*.groovy"]` | File patterns to recognize as Jenkins Pipeline files                                                                                                                                                                                                                      |
| `groovy.jenkins.gdslExecution.enabled`    | `false`                           | Enable execution of GDSL scripts. Disabled by default for security because GDSL runs arbitrary Groovy code. Only enable for trusted workspaces.                                                                                                                           |
| `groovy.jenkins.gdslPaths`                | `[]`                              | Paths to IntelliJ GDSL files for DSL enhancements. GDSL files provide dynamic method and property contributions for pipeline DSLs. Example: `["/path/to/jenkins.gdsl"]`                                                                                                   |
| `groovy.jenkins.includeDefaultPlugins`    | `true`                            | Include Groovy LSP built-in default Jenkins plugins (recommended)                                                                                                                                                                                                         |
| `groovy.jenkins.plugins`                  | `[]`                              | Additional Jenkins plugins to include (plugin IDs, e.g. 'workflow-basic-steps')                                                                                                                                                                                           |
| `groovy.jenkins.pluginsTxtPath`           | `not specified`                   | Explicit path to Jenkins plugins.txt (overrides auto-discovery)                                                                                                                                                                                                           |
| `groovy.jenkins.sharedLibraries`          | `[]`                              | Jenkins shared libraries configuration. Each library provides custom pipeline steps and DSL extensions. Example: `json [   {     "name": "my-pipeline-lib",     "jar": "/path/to/my-pipeline-lib.jar",     "sourcesJar": "/path/to/my-pipeline-lib-sources.jar"   } ]`    |
| `groovy.languageServer.engine`            | `"core"`                          | Select the parser engine to use (Core: GroovyParser, Native: Groovy 3).                                                                                                                                                                                                   |
| `groovy.languageServer.javaHome`          | `not specified`                   | Path to Java home for running the Groovy Language Server (requires Java 17+). If not set, auto-detected.                                                                                                                                                                  |
| `groovy.project.javaHome`                 | `not specified`                   | Path to Java home for project build/test execution (Maven, Gradle). If not set, uses system JAVA_HOME.                                                                                                                                                                    |
| `groovy.repl.enabled`                     | `true`                            | Enable/disable the Groovy REPL integration                                                                                                                                                                                                                                |
| `groovy.repl.maxSessions`                 | `10`                              | Maximum number of concurrent REPL sessions                                                                                                                                                                                                                                |
| `groovy.repl.sessionTimeoutMinutes`       | `60`                              | Idle timeout for REPL sessions (minutes)                                                                                                                                                                                                                                  |
| `groovy.server.logLevel`                  | `"info"`                          | Logging level for the language server.                                                                                                                                                                                                                                    |
| `groovy.server.maxNumberOfProblems`       | `100`                             | Controls the maximum number of problems produced by the server.                                                                                                                                                                                                           |
| `groovy.server.path`                      | `not specified`                   | Absolute path to a custom Groovy Language Server JAR. If not set, the embedded server is used.                                                                                                                                                                            |
| `groovy.server.startTimeoutSeconds`       | `120`                             | Seconds to wait for the language server to start before giving up and stopping it, so Stop and Restart stay usable. Set to 0 to wait indefinitely.                                                                                                                        |
| `groovy.server.vmargs`                    | `["-XX:+ExitOnOutOfMemoryError"]` | JVM options passed to the language server before -jar, for example ["-Xmx2g"]. The default makes the server exit on OutOfMemoryError so it is restarted automatically. Setting this replaces the default list. Non-string entries are ignored. Requires a server restart. |
| `groovy.statusBar.clickAction`            | `"menu"`                          | Action to perform when clicking the status bar item                                                                                                                                                                                                                       |
| `groovy.statusBar.show`                   | `"onGroovyFile"`                  | When to show the Groovy server status bar item                                                                                                                                                                                                                            |
| `groovy.trace.server`                     | `"off"`                           | Verbosity of the language server protocol trace. Tracing is recorded only while the **Groovy Language Server Trace** output channel's log level is set to Trace (Output view > gear icon > Set Log Level).                                                                |
| `groovy.update.checkIntervalHours`        | `24`                              | Hours between automatic update checks (minimum: 1)                                                                                                                                                                                                                        |
| `groovy.update.checkOnStartup`            | `true`                            | Check for Language Server updates when the extension is activated                                                                                                                                                                                                         |
| `groovy.update.notifications`             | `"onlyWhenOutdated"`              | When to show update notifications                                                                                                                                                                                                                                         |
