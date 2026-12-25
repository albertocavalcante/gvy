<!-- SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Command-line reference

The internal command root is `gls`, available through the installed launcher or JVM JAR distribution. Examples use
`gls`; substitute the installed executable where applicable. Root flags precede the subcommand. First shipped versions
are unverified. The command tree was audited at
[6bf288e2b](https://github.com/albertocavalcante/gvy/commit/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1). Source:
[root registration](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/GlsCommand.kt).

| Command/flag                                              | Inputs, defaults                                                                                                                                                                                                  | Behavior                                                                                                                                              |
| --------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------- |
| `gls`, `gls lsp [stdio]`                                  | mode default stdio                                                                                                                                                                                                | Framed LSP over standard input/output.                                                                                                                |
| `gls lsp socket -p 8080 --host 127.0.0.1`                 | `-p/--port` integer 8080; `--host` address, JVM loopback default                                                                                                                                                  | Socket transport. No authentication; non-loopback exposes file/build functionality.                                                                   |
| `gls stdio`, `gls socket [port]`                          | port integer 8080                                                                                                                                                                                                 | Compatibility aliases; socket alias has no host option.                                                                                               |
| `--enable-bsp`                                            | root flag, false                                                                                                                                                                                                  | Permits .bsp connection file commands, subject to authority.                                                                                          |
| `--trust-from-client`                                     | root flag, false; once only; only server modes                                                                                                                                                                    | Opt in to explicit authority from launching client. With flag, absent grant denies build execution. Without flag, legacy import runs without asking.  |
| `--no-color`                                              | root flag, false                                                                                                                                                                                                  | Force CLI terminal color off.                                                                                                                         |
| `gls check FILE...`                                       | one or more existing files; `-w/--workspace DIR` existing directory optional; `-f/--format text\|sarif` default text; `-o/--output FILE` default stdout; `--dependency-timeout SECONDS` default 60, range 1–86400 | Run diagnostics; workspace enables dependency resolution; timeout marks check incomplete.                                                             |
| `gls format FILE...`                                      | one or more existing files                                                                                                                                                                                        | Print formatted text to stdout, adding trailing newline if absent. Refusal preserves source text and warns stderr; exit status remains 0 for refusal. |
| `gls version --json`                                      | optional flag; plain text default                                                                                                                                                                                 | Print build version or JSON provenance.                                                                                                               |
| `gls execute groovy.version`                              | string command, optional repeated string args                                                                                                                                                                     | Invokes server workspace command; only groovy.version is supported; unknown command fails.                                                            |
| `gls index [PROJECT_ROOT]`                                | existing directory default `.`; `--format SCIP\|LSIF` default SCIP; `--output PATH` default `index.scip` or `index.lsif`                                                                                          | Export semantic index to file. Treat output path as caller-controlled I/O.                                                                            |
| `gls jenkins validate plugins.txt`                        | required plugins.txt path                                                                                                                                                                                         | Validate plugin list.                                                                                                                                 |
| `gls jenkins extract -p plugins.txt -o metadata -c cache` | `--plugins-txt/-p` required readable file; `--output-dir/-o` default metadata; `--cache-dir/-c` default cache                                                                                                     | Download/cache plugin archives, scan bytecode and output JSON metadata.                                                                               |

Sources:
[LSP launch](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/LspCommand.kt),
[aliases](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/CompatCommands.kt),
[check](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/CheckCommand.kt),
[format](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/FormatCommand.kt),
[version](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/VersionCommand.kt),
[execute](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/ExecuteCommand.kt),
[index](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/IndexCommand.kt),
[validate](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/jenkins/ValidateCommand.kt),
[extract](https://github.com/albertocavalcante/gvy/blob/6bf288e2b4104d1281ddd2f79c763bb726c2b2d1/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/cli/jenkins/ExtractCommand.kt).

For example, use the following commands in a trusted project folder.

```sh
gls --trust-from-client lsp stdio
gls --no-color check --workspace . --format sarif --output report.sarif src/main/groovy/Example.groovy
gls format src/main/groovy/Example.groovy
gls index --format SCIP --output project.scip .
```

See [server settings](server-configuration.md) for initialization options, environment variables, and build import.
