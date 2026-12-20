<!-- SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Edit Jenkins pipelines

gvy provides Groovy editing features for Jenkins pipeline files. It does not connect to a Jenkins controller, run a
Pipeline, or prove that a particular Jenkins installation accepts it. Step metadata depends on the bundled catalogue and
any metadata you prepare locally.

Jenkins Scripted Pipeline uses Groovy flow control, while Declarative Pipeline has its own structure and allows
executable Groovy inside `script {}`. See the
[Jenkins Pipeline syntax reference](https://www.jenkins.io/doc/book/pipeline/syntax/) and
[Jenkinsfile guide](https://www.jenkins.io/doc/book/pipeline/jenkinsfile/) for the controller-side language rules.

Open a `Jenkinsfile` or a name matching the default Jenkins file patterns. The defaults include `Jenkinsfile`,
`Jenkinsfile-*`, `Jenkinsfile_*`, `Jenkinsfile.*`, `*.jenkinsfile`, `*.Jenkinsfile`, and `vars/*.groovy`. Setting
`groovy.jenkins.filePatterns` replaces the whole list, so include every pattern you need.

How a pattern matches depends on whether it contains `/`:

| Pattern                                 | Compared with                             | Matches                                 | Does not match                      |
| --------------------------------------- | ----------------------------------------- | --------------------------------------- | ----------------------------------- |
| `Jenkinsfile`, `*.jenkinsfile` (no `/`) | The file name, in any directory           | `Jenkinsfile`, `ci/Jenkinsfile`         | `ci/JenkinsfileParser.groovy`       |
| `vars/*.groovy`, `ci/build.groovy`      | The path relative to the workspace folder | `vars/deploy.groovy`, `ci/build.groovy` | `test/vars/deploy.groovy`           |
| `**/vars/*.groovy`                      | A `**` segment spans zero or more folders | `vars/a.groovy`, `test/vars/a.groovy`   | `vars/nested/a.groovy`              |
| `/opt/pipelines/*.groovy`               | The absolute path                         | `/opt/pipelines/release.groovy`         | `/opt/pipelines/old/release.groovy` |

Write patterns with `/`, also on Windows. In a workspace with several folders, a pattern containing `/` matches relative
to the innermost folder that contains the file, so `vars/*.groovy` covers `jenkins-lib/vars/deploy.groovy` when
`jenkins-lib` is one of the open folders. Such a pattern never matches a file outside every open folder, or any file
when no folder is open; name patterns such as `Jenkinsfile` still do. `gvy check` without `--workspace` has no folder,
so only name and absolute patterns apply there.

`*` and `?` stay within one folder name. A leading `./` is ignored, while a leading `/` makes the pattern an absolute
file-system path. A `**/` segment also matches no folders only when it starts the pattern or follows `/`; inside braces,
as in `{ci,**/ci}/*.groovy`, it needs at least one folder. To treat a `vars/` directory deeper in a folder as Jenkins
code, add a pattern for it, such as `examples/vars/*.groovy` or `**/vars/*.groovy`.

The [offline example project](../../examples/jenkins-offline/) contains scripted and declarative pipelines, a saved GDSL
sample, a plugin manifest, and a shared-library source layout. It opens without Jenkins credentials or network access.
The library directory documents Jenkins's layout; current gvy configuration accepts a library JAR and an optional
sources JAR, not a directory mapping. Library `vars/` globals and their companion documentation from an arbitrary mapped
directory are not yet a supported workflow.

## Prepare controller metadata

Jenkins's Pipeline Syntax page is generated from the plugins installed on that controller. From an authorized network,
save the GDSL endpoint output into a local file:

```sh
curl --fail --silent --show-error --location \
  --user 'jenkins-user' \
  'https://jenkins.example.invalid/pipeline-syntax/gdsl' \
  --output pipeline.gdsl
```

With `--user` and no password argument, curl prompts for the password; use a Jenkins API token where your Jenkins
administrator permits it. Do not put a password or token in the URL, command line, settings, or repository. Use HTTPS
and your organization's certificate configuration.

Jenkins may return a login or proxy error page instead of GDSL. Check the response before saving it as metadata:

```sh
file pipeline.gdsl
head -n 5 pipeline.gdsl
```

The file should be readable text containing GDSL calls such as `contributor` and `method`; HTML markup, a login form, or
an error message means authentication or access failed. Do not point gvy at that response. The example's `pipeline.gdsl`
is a small illustrative declaration, not a dump from a real controller.

In VS Code user settings, configure the saved file's absolute path and enable the legacy GDSL metadata switch:

```json
{
  "groovy.jenkins.gdslPaths": ["/absolute/path/to/pipeline.gdsl"],
  "groovy.jenkins.gdslExecution.enabled": true
}
```

These settings are machine-scoped, so a workspace cannot turn them on. The setting name is retained for compatibility:
gvy reads the file with a restricted AST interpreter and does not execute the Groovy script. Unsupported constructs are
skipped. Some versions still describe script execution in the settings UI; the reader uses the restricted interpreter.
After replacing the saved file or changing its configured path, run **Groovy: Restart Language Server** to reload its
metadata.

## Plugin manifest and local libraries

Jenkins plugin IDs and optional versions help gvy select matching metadata. A `plugins.txt` line is `plugin-id` or
`plugin-id:version`; blank lines and `#` comments are ignored. Prefer the IDs and versions from the Jenkins controller
that the team targets. This manifest describes plugin metadata; it is not a shared-library list. With versions, gvy may
resolve plugin artifacts for metadata when they are not already cached, so a versioned manifest alone does not promise
an offline session. The offline example uses names without versions and a saved local GDSL file.

For an explicit manifest path, use `groovy.jenkins.pluginsTxtPath`, for example:

```json
{
  "groovy.jenkins.pluginsTxtPath": "plugins.txt"
}
```

Relative paths are resolved from the workspace root. The server also checks conventional `plugins.txt` locations when
this setting is omitted. A library alias is a separate setting: current support maps it to a compiled JAR and optionally
a sources JAR. Replace the paths below with absolute paths to artifacts you have already prepared:

```json
{
  "groovy.jenkins.sharedLibraries": [
    {
      "name": "team-library",
      "jar": "/absolute/path/to/team-library.jar",
      "sourcesJar": "/absolute/path/to/team-library-sources.jar"
    }
  ]
}
```

Use the same alias in `@Library('team-library')`. A JAR supplies compiled classes to the Jenkins-file classpath;
`sourcesJar` supplies source for navigation. This configuration does not point at the example's unpacked
`shared-library/` directory, acquire its version, or implement Jenkins's full `vars/`, `src/`, and `resources/` library
loading behavior. For the intended library layout, Jenkins places package-shaped Groovy classes under `src/`, global
scripts under `vars/` (the filename becomes the global name), optional matching help files under `vars/*.txt`, and
resources under `resources/` for external libraries. On Jenkins, administrators associate a library name with its source
and optional default version; a pipeline requests that name with `@Library('team-library') _`. Where Jenkins policy
allows, the annotation may select a version such as `@Library('team-library@release-2') _`. See Jenkins's
[shared-library configuration and directory structure](https://www.jenkins.io/doc/book/pipeline/shared-libraries/#directory-structure).
The current gvy JAR setting maps a configured alias to local artifacts; it does not reproduce Jenkins SCM source,
default-version, or version-override policy.

The Jenkins compilation classpath includes resolved project dependencies, configured libraries and registered plugin
JARs. A standalone `jenkins-core` found in your local Maven repository contributes only to metadata scanning. To use
Jenkins core classes in source, declare the core and its dependencies in the project's build.

## CodeNarc for Jenkins files

The default Jenkins CodeNarc profile is intended to include CPS safety and additional correctness checks. gvy chooses it
per file. Pipeline files (files matching `groovy.jenkins.filePatterns`, by default names such as `Jenkinsfile`,
`Jenkinsfile.prod` and `deploy.jenkinsfile`) get the built-in profile anywhere; a pattern containing `/`, such as the
default `vars/*.groovy`, matches relative to the workspace folder, so a nested `test/vars/deployTest.groovy` keeps the
workspace's own profile and gets no CPS rule. `vars/` scripts and package code under `src/` get it only when the root
`vars/` directory contains `.groovy` scripts; Gradle and Maven source sets such as `src/main` never do. A shared library
without `vars/` scripts therefore needs an opt-in. The opt-in below brings the profile's general rules, but its CPS
rules check only files named exactly `Jenkinsfile` until a workspace ruleset can clear CodeNarc's file name filter
([#1324](https://github.com/albertocavalcante/gvy/issues/1324)).

In the built-in profile, five of the six CPS rules check every file that gets it, whatever its name.
`ParameterOrReturnTypeNotSerializable` still checks only files named exactly `Jenkinsfile`: on shared library code it
reported `Script`-typed parameters, whose value at run time is the serializable pipeline script. A `vars/` or `src/`
file that uses another class of its library or a plugin class does not compile for the type-aware rules yet, so they
skip it and a `CodeNarcRulesSkipped` hint says so ([#2768](https://github.com/albertocavalcante/gvy/issues/2768),
[#2751](https://github.com/albertocavalcante/gvy/issues/2751)).

Workspace Groovy rulesets are parsed with a restricted AST and never executed. A shared library without `vars/` scripts
can opt in with this `.codenarc` in the workspace root:

```groovy
ruleset {
    ruleset('rulesets/jenkins.xml') {
        exclude 'ClassNotSerializable'
        ClosureInGString { priority = 2 }
        CpsCallFromNonCpsMethod { priority = 2 }
        ExpressionInCpsMethodNotSerializable { priority = 2 }
        ForbiddenCallInCpsMethod { priority = 2 }
        ObjectOverrideOnlyNonCpsMethods { priority = 2 }
        ParameterOrReturnTypeNotSerializable { priority = 2 }
    }
    CatchException { priority = 2 }
    CatchThrowable { priority = 1 }
    ThrowException { priority = 2 }
    UnusedVariable { priority = 2 }
}
```

This gives the built-in profile's rules and priorities. The CPS rules report as warnings, not errors: several are
heuristic, and none yet has the evidence gvy requires for an error, including how it behaves in sandboxed pipelines
([#2257](https://github.com/albertocavalcante/gvy/issues/2257)). Treat each as a prompt to check that code: the finding
is plausible, not proven. To make one fail your own checks, set `priority = 1` for it in your `.codenarc`. A workspace
`.codenarc` applies to every Groovy file in the workspace, so tests, specs, build scripts and other Groovy files lose
the normal Groovy rules, and pipeline files get this version instead of the built-in profile.

Five of the CPS rules need the file compiled with types resolved. Files that get the built-in Jenkins profile, files
with a Jenkins role under a workspace ruleset, and files whose selected workspace ruleset explicitly references
`rulesets/jenkins.xml` are compiled with Jenkins' default imports and gvy's declarations of `@NonCPS` and `@Library`.
This allows the opt-in above to resolve the Pipeline annotations even in libraries without `vars/` scripts. Ordinary
files with a workspace ruleset that does not reference `rulesets/jenkins.xml` keep the plain Groovy compile. The opt-in
still uses CodeNarc's upstream CPS rule filename filters, so resolving the annotations does not widen those rules to
other file names.

Do not copy the built-in profile file itself. Workspace rulesets accept only int, long, decimal and boolean property
values, and that file also sets string patterns. gvy rejects a copy with "CodeNarc configuration .codenarc is invalid"
and falls back to the profile it would choose without the file. Three of the built-in profile's settings therefore
cannot be expressed here:

| Built-in profile setting                             | Effect of the `.codenarc` above                                                                                         |
| ---------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------- |
| `CatchException` skips classes named `*Spec`/`*Test` | `CatchException` also reports classes named `*Spec`/`*Test`                                                             |
| `UnusedVariable` ignores a variable named `_`        | `UnusedVariable` also reports `@Library('lib') _`                                                                       |
| Five CPS rules apply to every file with this profile | The CPS rules apply only to files named exactly `Jenkinsfile`: no CPS findings on `vars/`, `src/` or `Jenkinsfile.prod` |

`ruleset('rulesets/jenkins.xml')` on its own enables only CodeNarc's bundled Jenkins CPS rules, including
`ClassNotSerializable`. See [diagnostics and formatting](diagnostics-formatting.md) for the general CodeNarc settings
and safety behavior.

## Limits and troubleshooting

- No controller connection, authentication, Pipeline execution, or Jenkins-side validation is performed by gvy.
- Missing or incomplete metadata can leave valid Jenkins names unresolved. Saved GDSL and plugin manifests represent the
  environment from which they were prepared; keep their controller, plugin versions, and preparation date with your
  team's metadata record.
- If a file receives ordinary Groovy behavior, check its name or add a matching `groovy.jenkins.filePatterns` entry. A
  pattern containing `/` is relative to the workspace folder, so `vars/*.groovy` does not match `test/vars/x.groovy`.
- If a GDSL contribution is missing, check the absolute path, the machine-scoped settings, and whether the file contains
  supported GDSL declarations. Restart the language server after refreshing it.
- If a custom library symbol is missing, check that its alias matches `@Library`, the configured JAR exists, and the
  source JAR contains source paths corresponding to the compiled classes. A directory path is not supported here.

See the [settings reference](reference-settings.md),
[editor guide](../../editors/code/README.md#jenkins-pipeline-support), and [troubleshooting guide](troubleshooting.md)
for related configuration details.
