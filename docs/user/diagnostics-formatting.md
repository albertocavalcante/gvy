# Diagnostics and formatting

**Prerequisites:** install gvy and open a Groovy file. For example, save:

```groovy
class Example {
    String greet() { 'hello' }
}
```

Open the editor's Problems view for diagnostics. To format, choose **Format Document** and select gvy if the editor asks
for a formatter. Review the resulting diff before saving. Formatting and diagnostics depend on the installed server,
configuration and project context; no particular clean result proves the program is correct. The extension setting
`groovy.format.enable` controls formatting, and CodeNarc settings control its static analysis; see the
[settings reference](reference-settings.md).

If formatting is unavailable or diagnostics seem stale, check the selected formatter and server output, then follow
[troubleshooting](troubleshooting.md). For a project-specific ruleset, consult the installed extension's settings:
development source accepts a machine-scoped properties file and does not evaluate workspace Groovy rulesets.

## Target Groovy version

gvy parses every file with the Groovy compiler it ships (4.0.x). It also knows which Groovy a file is meant to run on,
and checks the file against that version. The target is, in order:

1. the `groovy.language.version` setting, when set (it applies to every file except Gradle scripts, and an invalid value
   is ignored with a one-time notice);
2. Groovy 2.4.21 for Jenkins pipeline and shared-library files: the files that match `groovy.jenkins.filePatterns`
   (which include `vars/*.groovy`) and the `.groovy` files under the `src/` of a library whose `vars/` directory holds
   `.groovy` files. A Gradle or Maven `src/main` or `src/test` is never a library. `groovy.mode` decides as it does for
   the other Jenkins features: `groovy` never, `jenkins` always, `auto` by those rules;
3. the Groovy jar on the project's classpath, for files under the workspace root.

Gradle scripts (`*.gradle`, `*.gradle.kts`) have no target: Gradle runs them on its own Groovy. When none is known (no
setting, no Groovy dependency, not a Jenkins file), gvy checks nothing and shows no notice.

A workspace has one dependency version: when its projects use several Groovy versions, the newest one found is the
target of all their files. `gvy check` without `-w` initializes no workspace, so in the default `auto` mode it knows no
target and runs none of these checks, also on a `Jenkinsfile`; pass the workspace with `-w`.

| Code                     | Severity | Meaning                                                                                  |
| ------------------------ | -------- | ---------------------------------------------------------------------------------------- |
| `groovy-version`         | error    | The target rejects this syntax, such as a lambda on Groovy 2.4. Newer than the target.   |
| `groovy-version-meaning` | warning  | The target accepts the text but reads it differently, such as `var x = 1` on Groovy 2.4. |

Example: `Groovy 3.0 or later is needed for lambda expressions; Jenkins runs Groovy 2.4.21`. These diagnostics come with
the parser diagnostics, so disabling the `parser` provider in `groovy.diagnostics.providers.disabled` disables them too.

When the target's `major.minor` differs from the loaded compiler's, in either direction, gvy shows one warning notice
per target context (the workspace, and Jenkins files), naming both versions and where the target came from (the setting,
Jenkins or the dependency). The `groovy/runtimeFacts` request lists each context's target, its source and whether it
mismatches under `targetVersions`. gvy's syntax errors in those files end with
`(gvy parsed this with Groovy 4.0.33; the target is Groovy 6.0.2)`: the error is kept, with the caveat that another
compiler produced it. Syntax that only newer Groovy accepts (for example Groovy 5 or 6 only) is still reported as an
error by the loaded compiler.
