# Choosing Groovy editor support

Start with the project your editor needs to understand. A Jenkins step supplied by a plugin, a GORM finder generated
from a property name and a method declared in Java all look like calls in Groovy. Each needs different information
before completion or navigation can work.

| If your work depends on…                           | Try first                          | What to check                                            |
| -------------------------------------------------- | ---------------------------------- | -------------------------------------------------------- |
| Jenkins pipelines and Spock tests in an LSP editor | gvy                                | Can it see your step metadata and test dependencies?     |
| Following the latest compiler changes              | Apache groovy-lsp (unreleased)     | Can your editor resolve build dependencies?              |
| Joint Java and Groovy analysis                     | Groovy Language Server EDT         | Can its Eclipse workspace resolve your Java sources?     |
| A standalone JAR with an explicit classpath        | Moonshine’s Groovy Language Server | Do your library JARs resolve with `groovy.classpath`?    |
| Grails conventions, GORM or GSP                    | Grails Language Server             | Can you trust the build and run its required JDK?        |
| Refactoring inside IntelliJ IDEA                   | The native Groovy plugin           | Does the IDE project model include all affected modules? |

**Snapshot, 12 December 2026.** This is a source and documentation comparison. No common runtime or speed test was run.
The
[gvy capabilities](https://github.com/albertocavalcante/gvy/blob/9acdbcab904965690523bb3b763837c175481182/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/ServerCapabilitiesFactory.kt)
describe development source. The [historical v0.5.4 extension](../installation.md#stable-release-limitation) bundles
server 0.4.8. Check the actual server version before comparing results.

[Design and direction](#apache-groovy-and-gvy-design-and-direction) · [Feature matrix](#feature-matrix) ·
[Maintenance and licenses](#maintenance-and-licenses) ·
[Apache governance and release status](#apache-groovy-governance-and-release-status)

## Apache Groovy and gvy design and direction

Both projects want the Groovy compiler to answer language questions and both aim to avoid unsafe edits. The biggest
difference is **who supplies the context around the compiler**. Apache develops a reusable language engine alongside
Groovy itself. gvy develops an editor workflow that brings project dependencies, framework metadata and unsaved changes
together.

Consider `deployApp('staging')` in a Jenkinsfile. The method might come from a library JAR, a plugin step or a
project-specific script. A classpath can explain the first case. For the second, gvy can use
[Jenkins step metadata](../user/jenkins.md). If neither source explains the call, a suggestion is weak evidence for a
rename. This is a design example, not a measured result.

| Decision                                      | Apache groovy-lsp                                                                                                                              | gvy                                                                                                                                                                                                                                 |
| --------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| When does a compiler change reach the editor? | The server builds in the Groovy source tree. Compiler and engine changes can land together.                                                    | gvy [pins its Groovy dependency](https://github.com/albertocavalcante/gvy/blob/b6f48c82c1a0c74db4b5f3a98668db0d9447d9ff/gradle/libs.versions.toml#L20) and ships on its own schedule. Check the server bundled with your extension. |
| Who understands the build?                    | The engine can discover conventional source roots and local JARs and resolve Java and Groovy together. The client resolves build dependencies. | In a [trusted Gradle workspace](../user/gradle.md), gvy can resolve dependencies. Build configuration can execute project code, so trust and JDK compatibility matter.                                                              |
| Where do extra language rules come from?      | Compiler support includes static checks on annotated code. The initial design excludes GDSL and a public extension API.                        | gvy adds restricted GDSL interpretation and [Spock context](../user/spock.md). Its roadmap calls for explicit uncertainty when project evidence is missing.                                                                         |
| What should different tools share?            | Editors, the Groovy Console, groovysh and MCP can query one in-process engine. LSP is one interface to it.                                     | gvy aims for hover, definition and edits to agree on a declaration even while a file is incomplete. Its [Quality Bar](../quality-bar.md) calls for measuring correctness, safety and latency on fixtures.                           |

See Apache’s
[design rationale](https://github.com/apache/groovy/blob/1d3e79c68705eab960e55d0c19265e9cbd90bdbd/subprojects/groovy-lsp/ARCHITECTURE.md)
and
[client contract](https://github.com/apache/groovy/blob/1d3e79c68705eab960e55d0c19265e9cbd90bdbd/subprojects/groovy-lsp/src/spec/doc/lsp-userguide.adoc).
For comparison, [IntelliJ IDEA](#intellij-idea-and-psi) owns the IDE project model and PSI inside the same application.
An LSP client connecting to Apache or gvy does not inherit that model automatically.

### Work to follow

These links track decisions and implementation work as of 12 December 2026. **Merged** describes source code. See
[Apache release status](#apache-groovy-governance-and-release-status) for what users can download.

| Question                               | Apache work                                                                                                                                                                                                                                             | Related gvy work                                                                                                                                                                                                                                    |
| -------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Can multiple tools reuse one analysis? | [GROOVY-12411](https://issues.apache.org/jira/browse/GROOVY-12411) introduced the engine. [Console and groovysh](https://issues.apache.org/jira/browse/GROOVY-12448) and [MCP](https://issues.apache.org/jira/browse/GROOVY-12487) integrations merged. | [#1547](https://github.com/albertocavalcante/gvy/issues/1547) tracks compiler-backed inference and a shared resolver across editor features.                                                                                                        |
| Which members should completion show?  | [Implicit receivers](https://github.com/apache/groovy/pull/3310) and [generated members](https://github.com/apache/groovy/pull/3401) merged.                                                                                                            | [#122](https://github.com/albertocavalcante/gvy/issues/122) tracks Jenkins library and step metadata. [#1211](https://github.com/albertocavalcante/gvy/issues/1211) tracks version-aware Spock analysis. These require additional project evidence. |
| When should a tool refuse an edit?     | [GROOVY-12869](https://issues.apache.org/jira/browse/GROOVY-12869) concerns missing class usages during rename. [PR #3405](https://github.com/apache/groovy/pull/3405) proposes broader coverage across open buffers and remains open.                  | [#2588](https://github.com/albertocavalcante/gvy/issues/2588) proposes comparing exact edits and refusals on the same files, including ambiguous references.                                                                                        |

**Proposed gvy evaluation.** Under [#1548](https://github.com/albertocavalcante/gvy/issues/1548), give both engines the
same inputs first. Then repeat with project discovery and framework metadata enabled where supported. This separates a
resolution error from a missing input. Record which behaviors gvy should adopt, adapt or reject, and repeat against
Apache’s first published distribution containing the module. Switching gvy’s backend would require a separate decision.
See the [gvy product proposal](../../kb/PRODUCT_DIRECTION.md) for example workflows and criteria for an Apache engine
trial.

## Feature matrix

Each name links to the evidence for its row. **Yes** means advertised by the server or described in its upstream guide.
**—** means the reviewed source did not establish support. It leaves room for other versions, clients and plugins. A
request can succeed on a typed receiver and fail on a dynamic one.

| Server                                                                                                                                                                                                               | Completion      | Hover     | Signature help | Definition | References |
| -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------- | --------- | -------------- | ---------- | ---------- |
| [gvy](feature-support.md)                                                                                                                                                                                            | Yes             | Yes       | Yes            | Yes        | Yes        |
| [Apache Groovy](https://github.com/apache/groovy/blob/1d3e79c68705eab960e55d0c19265e9cbd90bdbd/subprojects/groovy-lsp/src/spec/doc/lsp-userguide.adoc)                                                               | Yes             | Yes       | Yes            | Yes        | Yes        |
| [EDT](https://github.com/tomaszrup/groovy-language-server-edt/blob/0cb14033dd7e1be12bfef635c762d3f2e9298b42/org.eclipse.groovy.ls.core/src/main/java/org/eclipse/groovy/ls/core/GroovyLanguageServer.java#L258-L359) | Yes             | Yes       | Yes            | Yes        | Yes        |
| [Moonshine](https://github.com/GroovyLanguageServer/groovy-language-server/blob/347d098a928707223ce44b52cc45174a6327a5f3/src/main/java/net/prominic/groovyls/GroovyLanguageServer.java)                              | Yes             | Yes       | Yes            | Yes        | Yes        |
| [trustytrojan/groovyls](https://github.com/trustytrojan/groovyls/blob/c31000bd59403ae3f14e0f5b89a273807effabcf/src/main/java/net/prominic/groovyls/GroovyLanguageServer.java)                                        | Yes             | Yes       | Yes            | Yes        | Yes        |
| [Grails](https://github.com/vdassios/grails-language-server/blob/159047484581e5aae0d89628639ebc1c4eea297f/server/src/main/java/io/github/vdassios/grailsls/GrailsLanguageServer.java)                                | Yes             | Yes       | Yes            | Yes        | —          |
| [JulienTAHON](https://github.com/djukxe/groovy-vscode/blob/c9e09b477fe0c54a5e002d2b1a136ceed948af0a/server/src/server.ts)                                                                                            | Yes             | Yes       | —              | Yes        | —          |
| [jenkins-lsp](https://github.com/mrvnmyr/jenkins-lsp/blob/ed29d1179dd6b7d3e487a99e33dc55a4ecbe3c64/src/main/groovy/jenkinslsp/LspServer.groovy)                                                                      | Yes             | —         | —              | Yes        | —          |
| [Hyperion](https://github.com/hyperion-lsp/hyperion-lsp/tree/6e9dd1f259a058bddc83f8a14e29d95e7cd03f94/hyperion-lsp/tests/langs)                                                                                      | Gradle examples | Yes       | —              | Yes        | —          |
| [CamPen21](https://github.com/CamPen21/groovy_lsp/blob/cdf4210e0808d9816d9d453248cc18262f12c338/app/src/main/kotlin/org/groovy_lsp/app/GroovyLanguageServer.kt)                                                      | —               | Prototype | —              | —          | —          |

The first five servers overlap on every request above. For larger changes, compare the **scope of the edit** and what
the server can tell you before applying it. Prepare rename lets the client check a target before asking for the new
name.

| Server                | Rename                | Code actions | Formatting                            | Hierarchy     | Semantic tokens |
| --------------------- | --------------------- | ------------ | ------------------------------------- | ------------- | --------------- |
| gvy                   | Prepare if negotiated | Yes          | Document                              | Call          | Partial         |
| Apache Groovy         | Prepare               | Yes          | Document and range, brace indentation | Call and type | Full and range  |
| EDT                   | Prepare               | Yes          | Document, range and on type           | Call and type | Yes             |
| Moonshine             | Rename                | —            | —                                     | —             | —               |
| trustytrojan/groovyls | Rename                | —            | —                                     | —             | Yes             |

## Where project knowledge comes from

- **gvy** uses the [Groovy compiler AST](../overview.md). Open a [trusted Gradle project](../user/gradle.md) for
  dependency resolution. For [Jenkins](../user/jenkins.md), supply plugin metadata, restricted GDSL or library JARs. An
  unpacked library directory cannot replace the JAR mapping. [Spock](../user/spock.md) test lenses depend on the server
  version and project setup. Check the build’s test results separately.
- **Apache Groovy** develops the
  [groovy-lsp module](https://github.com/apache/groovy/tree/1d3e79c68705eab960e55d0c19265e9cbd90bdbd/subprojects/groovy-lsp)
  in its source tree. It uses the compiler from the same Groovy distribution. When the corresponding lists are empty, it
  looks for conventional source directories and JARs directly in `lib/` or `libs/`. The server can follow Groovy
  references into Java source, leaves Java editing to a Java server and does not run Gradle or Maven or load GDSL.
- **[EDT](https://github.com/tomaszrup/groovy-language-server-edt/tree/0cb14033dd7e1be12bfef635c762d3f2e9298b42)** runs
  Eclipse JDT and Groovy-Eclipse in headless Equinox. This brings Eclipse’s inference engine to an LSP client. Try
  navigating into a dependency’s source JAR and finding implementations across languages.
- **[Moonshine / Prominic](https://github.com/GroovyLanguageServer/groovy-language-server/tree/347d098a928707223ce44b52cc45174a6327a5f3)**
  accepts a JDK path and classpath and publishes compiler diagnostics. Two forks make different tradeoffs.
  [groovyls](https://github.com/trustytrojan/groovyls/tree/c31000bd59403ae3f14e0f5b89a273807effabcf) adds Jenkins GDSL
  and semantic tokens.
  [Grails Language Server](https://github.com/vdassios/grails-language-server/tree/159047484581e5aae0d89628639ebc1c4eea297f)
  uses each source set’s Groovy dependencies and understands dynamic finders such as `Book.findByTitle` and expressions
  inside GSP pages. Its upstream labels it pre-alpha. Trust enables Gradle and AST transformations.

**Which diagnostics are you comparing?** gvy can report both
[compiler errors and CodeNarc findings](../user/diagnostics-formatting.md). Apache Groovy documents push and pull
diagnostics from the same compilation. EDT uses Groovy-Eclipse, while
[Moonshine](https://github.com/GroovyLanguageServer/groovy-language-server/blob/347d098a928707223ce44b52cc45174a6327a5f3/src/main/java/net/prominic/groovyls/GroovyServices.java)
publishes errors from its compiler. When comparing error counts, separate unresolved dependencies, compiler errors and
style rules. A quieter editor may simply have fewer rules enabled.

## IntelliJ IDEA and PSI

IntelliJ’s native plugin builds a
[Program Structure Interface (PSI)](https://plugins.jetbrains.com/docs/intellij/psi.html) model inside the IDE. The
[Groovy language implementation](https://github.com/JetBrains/intellij-community/tree/60a22fe7ebb1f8ed3e67e87a7d85991a74927c6b/plugins/groovy/groovy-psi/src/org/jetbrains/plugins/groovy/lang)
contains parsing, PSI, resolution and completion. The
[IDE plugin](https://github.com/JetBrains/intellij-community/tree/60a22fe7ebb1f8ed3e67e87a7d85991a74927c6b/plugins/groovy/src/org/jetbrains/plugins/groovy)
adds integrations such as Find Usages and refactoring. There is no LSP capability handshake to compare for this native
path.

| Task                    | gvy in an LSP client                                                     | IntelliJ IDEA with Groovy enabled                                |
| ----------------------- | ------------------------------------------------------------------------ | ---------------------------------------------------------------- |
| Understand a call       | Request completion, hover or signature help                              | Use code completion and parameter info in the IDE                |
| Change a symbol         | Request references and preview rename edits where the client supports it | Use Find Usages and Rename, or Move to relocate code             |
| Change an expression    | Inspect the code actions returned for the selection                      | Extract a variable or constant from part of a string             |
| Investigate type errors | Inspect compiler and CodeNarc diagnostics                                | Review inspections and the Convert to `@CompileStatic` intention |

See [JetBrains’ Groovy editing guide](https://www.jetbrains.com/help/idea/coding-assistance-in-groovy.html) for the IDE
actions. A shared feature name says little about which usages either engine can resolve.

## Specialized servers and prototypes

Editor extension names can obscure which server runs.
[Groovy-Guru](https://github.com/DontShaveTheYak/groovy-guru/tree/da6846d5449fd7c762760d72a84f8951257b50b9) uses the
Prominic server. [Easy Groovy](https://github.com/cosven/easy-groovy/tree/5f3d4bd226561d26585cbdec7c87424b25899166)
forked the extension and documents a server patch. Check the bundled version before assuming identical behavior.

- **Jenkins.** JulienTAHON’s TypeScript server provides basic delimiter checks. The Groovy-based `mrvnmyr/jenkins-lsp`
  publishes diagnostics and handles completion and definition. A different tool,
  [JenkinsLanguageServer](https://github.com/hasselmm/JenkinsLanguageServer), submits pipelines to the Jenkins
  validation API. Consider where the script will go before using it.
- **Gradle.** Hyperion’s Groovy tests include hover and cross-file definition. Its Gradle completion examples do not
  establish general Groovy completion.
  [Gradle for Java](https://github.com/microsoft/vscode-gradle/tree/d2ef61c0d3cca9fa9481e95d82d734ae8a0e481c) focuses on
  build scripts, including completion, diagnostics and an outline.
- **Early experiments.**
  [CamPen21’s hover handler](https://github.com/CamPen21/groovy_lsp/blob/cdf4210e0808d9816d9d453248cc18262f12c338/app/src/main/kotlin/org/groovy_lsp/app/textdocument/GroovyTextDocumentService.kt)
  looks at imports.
  [connorskees/groovy-lsp](https://github.com/connorskees/groovy-lsp/blob/2ebe79f3e9b707d44fdc4644202515c704920b52/src/main.rs)
  runs a parser on a file at this revision, so it has no server row.

## Maintenance and licenses

**As of 12 December 2026**, IntelliJ’s Groovy plugin saw changes on 72 of the last 90 days. gvy had a burst of
development and frequent nightlies, with all five regular releases on a single day. Apache’s module has follow-up work
from several contributors and still awaits its first release. These are different signals for a team deciding what to
install today.

**Commits** compares 15 June–12 September → 13 September–11 December 2026, two 90-day UTC windows. **Active days**
counts distinct dates with a commit in the second window. **GitHub releases** covers that window unless an older date is
shown. “None” means no published GitHub releases found at the cutoff. Marketplace builds, tags and downloadable
artifacts can exist separately. Follow the project name for history and the last column for distribution records.

| Project history                                                                                   | Source license                                                                                                                                                                | Commits   | Active days | Last commit | GitHub releases                                                                                 |
| ------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------- | ----------- | ----------- | ----------------------------------------------------------------------------------------------- |
| [gvy](https://github.com/albertocavalcante/gvy/commits/cac9b94ce/)                                | [Apache-2.0](https://github.com/albertocavalcante/gvy/blob/cac9b94ce/LICENSE)                                                                                                 | 0 → 789   | 29          | 2026-12-11  | [5 on Nov 2 (through v0.5.4), 26 nightlies](https://github.com/albertocavalcante/gvy/releases)  |
| [Apache groovy-lsp](https://github.com/apache/groovy/commits/e6bb844ff/subprojects/groovy-lsp/)   | [Apache-2.0](https://github.com/apache/groovy/blob/e6bb844ff/LICENSE)                                                                                                         | 0 → 17    | 9           | 2026-12-09  | [Unreleased module](https://groovy.apache.org/download.html)                                    |
| [IntelliJ PSI](https://github.com/JetBrains/intellij-community/commits/7dcdae2c1/plugins/groovy/) | [Apache-2.0¹](https://github.com/JetBrains/intellij-community/blob/7dcdae2c1/plugins/groovy/groovy-psi/src/org/jetbrains/plugins/groovy/lang/CoreGroovyCodeStyleManager.java) | 126 → 212 | 72          | 2026-12-11  | [12 IDEA builds on 6 days](https://github.com/JetBrains/intellij-community/releases)            |
| [EDT](https://github.com/tomaszrup/groovy-language-server-edt/commits/0cb14033d/)                 | [EPL-2.0](https://github.com/tomaszrup/groovy-language-server-edt/blob/0cb14033d/LICENSE)                                                                                     | 0 → 0     | 0           | 2026-04-07  | [None](https://github.com/tomaszrup/groovy-language-server-edt/releases)                        |
| [Moonshine](https://github.com/GroovyLanguageServer/groovy-language-server/commits/347d098a9/)    | [Apache-2.0](https://github.com/GroovyLanguageServer/groovy-language-server/blob/347d098a9/LICENSE)                                                                           | 0 → 0     | 0           | 2026-05-19  | [None](https://github.com/GroovyLanguageServer/groovy-language-server/releases)                 |
| [groovyls](https://github.com/trustytrojan/groovyls/commits/c31000bd5/)                           | [Apache-2.0](https://github.com/trustytrojan/groovyls/blob/c31000bd5/LICENSE)                                                                                                 | 22 → 7    | 3           | 2026-09-19  | [None](https://github.com/trustytrojan/groovyls/releases)                                       |
| [Grails](https://github.com/vdassios/grails-language-server/commits/159047484/)                   | [Apache-2.0](https://github.com/vdassios/grails-language-server/blob/159047484/LICENSE)                                                                                       | 0 → 330   | 13          | 2026-12-01  | [4 previews on 2 days (v0.1.3-m6)](https://github.com/vdassios/grails-language-server/releases) |
| [JulienTAHON](https://github.com/djukxe/groovy-vscode/commits/c9e09b477/)                         | [GPL-3.0](https://github.com/djukxe/groovy-vscode/blob/c9e09b477/LICENSE)                                                                                                     | 0 → 7     | 1           | 2026-11-28  | [0 (v1.2.3, Feb 24)](https://github.com/djukxe/groovy-vscode/releases)                          |
| [jenkins-lsp](https://github.com/mrvnmyr/jenkins-lsp/commits/ed29d1179/)                          | [Unclear](https://github.com/mrvnmyr/jenkins-lsp/tree/ed29d1179)                                                                                                              | 0 → 0     | 0           | 2026-04-01  | [None](https://github.com/mrvnmyr/jenkins-lsp/releases)                                         |
| [Hyperion](https://github.com/hyperion-lsp/hyperion-lsp/commits/6e9dd1f25/)                       | [AGPL-3.0-only²](https://github.com/hyperion-lsp/hyperion-lsp/blob/6e9dd1f25/LICENSE)                                                                                         | 0 → 109   | 13          | 2026-12-09  | [21 on 8 days (v0.8.5)](https://github.com/hyperion-lsp/hyperion-lsp/releases)                  |
| [CamPen21](https://github.com/CamPen21/groovy_lsp/commits/cdf4210e0/)                             | [Unclear](https://github.com/CamPen21/groovy_lsp/tree/cdf4210e0)                                                                                                              | 0 → 0     | 0           | 2024-05-01  | [None](https://github.com/CamPen21/groovy_lsp/releases)                                         |

¹ The IntelliJ row covers Groovy plugin source. The
[JetBrains build terms](https://github.com/JetBrains/intellij-community/blob/7dcdae2c1/LICENSE.txt) apply separately to
open-source builds. The release count includes IDEA maintenance branches, not independent PSI releases.

² [Hyperion](https://github.com/hyperion-lsp/hyperion-lsp/tree/6e9dd1f25) also offers commercial licensing and separate
editor-client terms. Its author describes Groovy support as primarily serving Gradle. A fast release cycle across the
whole server tells us little about Groovy-specific fixes.

**Unclear** means no root license file or GitHub license identification was found. Confirm permission before reusing
code. For every project, check the files, bundled dependencies and distribution you intend to use. EDT’s
[extension manifest](https://github.com/tomaszrup/groovy-language-server-edt/blob/0cb14033d/vscode-extension/package.json)
lists 1.2.38 even though its GitHub release feed is empty.

### Related tools

These extensions, specialized servers and parser experiments have their own publication histories. A client release can
update packaging without changing the underlying language engine.

| Project history                                                                           | Source license                                                                      | Commits | Active days | Last commit | GitHub releases                                                                |
| ----------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------- | ------- | ----------- | ----------- | ------------------------------------------------------------------------------ |
| [Gradle for Java](https://github.com/microsoft/vscode-gradle/commits/d2ef61c0d/)          | [MIT](https://github.com/microsoft/vscode-gradle/blob/d2ef61c0d/LICENSE.md)         | 35 → 48 | 28          | 2026-12-10  | [2 on 2 days (3.19.0)](https://github.com/microsoft/vscode-gradle/releases)    |
| [Jenkins validator](https://github.com/hasselmm/JenkinsLanguageServer/commits/a634bc94c/) | [MIT](https://github.com/hasselmm/JenkinsLanguageServer/blob/a634bc94c/LICENSE)     | 0 → 0   | 0           | 2025-10-09  | [None](https://github.com/hasselmm/JenkinsLanguageServer/releases)             |
| [Groovy-Guru](https://github.com/DontShaveTheYak/groovy-guru/commits/da6846d54/)          | [Apache-2.0](https://github.com/DontShaveTheYak/groovy-guru/blob/da6846d54/LICENSE) | 0 → 0   | 0           | 2022-08-28  | [0 (0.6.0, Aug 2022)](https://github.com/DontShaveTheYak/groovy-guru/releases) |
| [Easy Groovy](https://github.com/cosven/easy-groovy/commits/5f3d4bd22/)                   | [Apache-2.0](https://github.com/cosven/easy-groovy/blob/5f3d4bd22/LICENSE)          | 0 → 0   | 0           | 2025-07-21  | [None (v0.1.3 tag)](https://github.com/cosven/easy-groovy/tags)                |
| [connorskees parser](https://github.com/connorskees/groovy-lsp/commits/2ebe79f3e/)        | [Unclear](https://github.com/connorskees/groovy-lsp/tree/2ebe79f3e)                 | 0 → 0   | 0           | 2020-07-18  | [None](https://github.com/connorskees/groovy-lsp/releases)                     |

### Who is doing the work?

The figures below use commit author names. They describe visible contributions, not exclusive ownership, staffing levels
or a promise to answer issues.

- **gvy.** Alberto Cavalcante authored 676 of 789 commits in the recent window. Renovate and octo-sts account for the
  remaining 113. The nightlies show how often users can try changes. Check the bundled server before choosing a regular
  release.
- **IntelliJ.** Bas Leijdekkers (66), Ilia Kirianovskii (22) and Mikhail Pyltsin (19) are among the contributors
  touching the plugin. The
  [ownership file](https://github.com/JetBrains/intellij-community/blob/7dcdae2c1/plugins/groovy/OWNERSHIP) assigns it
  to the Groovy team. Platform migrations and tests also touch this directory.
- **Grails and Hyperion.** All 330 recent Grails commits carry the name vdassios. Adrian Helvik identifies himself as
  Hyperion’s maintainer. For teams depending on either, check who can review fixes and publish a release if the primary
  contributor is unavailable.
- **Moonshine and EDT.** Neither had a commit in either window. Looking further back, Josh Tynjala authored 27 of
  Moonshine’s last 30 commits. EDT’s last 30 show 27 under tomaszrup and one under Tomasz Rup. A quiet branch alone
  cannot establish abandonment.
- **Smaller servers.** All seven recent groovyls changes came from trustytrojan in September. The seven changes to
  Julien Tahon’s extension landed on one November day, six credited to Claude. The latest commit histories for
  jenkins-lsp and CamPen21 show the handles mrvnmyr and CamPen21 respectively.
- **Related tools.** Changyong Gong authored 14 of the 48 recent Gradle for Java commits and Dependabot authored 19.
  Groovy-Guru’s last 30 commits include 28 by shadycuz. Easy Groovy’s include 16 by cosven and 12 by shadycuz,
  reflecting the shared history. The validator and parser histories list hasselmm and connorskees respectively.

## Apache Groovy governance and release status

**First-party, merged and unreleased.** The Apache Groovy project accepted an optional compiler-backed language server.
[GROOVY-12411](https://issues.apache.org/jira/browse/GROOVY-12411) is marked fixed for **7.0.0-alpha-1**. The
[download page](https://groovy.apache.org/download.html) lists 6.0.1 as the newest release at the cutoff. The
[6.0.1 sources](https://github.com/apache/groovy/tree/GROOVY_6_0_1/subprojects) lack the module. An alpha target is a
planning signal. The reviewed sources give no support period, release date or formal “experimental” designation for the
module.

| Question                          | Evidence                                                                                                                                                                                                                                                                                                                                              |
| --------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Who accepted the code?            | Daniel Sun opened and merged [PR #2936](https://github.com/apache/groovy/pull/2936) on the Groovy project, with [approval from Jochen Theodorou](https://github.com/apache/groovy/pull/2936#pullrequestreview-5483011264). The merge landed on 11 October.                                                                                            |
| Is work continuing?               | Daniel Sun (9), Paul King (6) and Scott Murphy Heiberg (2) authored the 17 module commits. The project also wired the engine into [Console and groovysh](https://github.com/apache/groovy/commit/da626f43025aa79b54979400871b82084d4ed95d) and added [MCP support](https://github.com/apache/groovy/commit/19c877467a9882bbc72ba7a32c0a0e172dbc464d). |
| Who decides what ships?           | The [Groovy Project Management Committee](https://whimsy.apache.org/public/committee-info.json) includes Sun and Theodorou. Paul King chairs it. The [chair has one vote](https://www.apache.org/foundation/governance/pmcs), like other members.                                                                                                     |
| What turns source into a release? | Under [ASF release policy](https://www.apache.org/legal/release-policy.html#release-approval), a release candidate needs at least three binding positive PMC votes and more binding positives than negatives. A code review approves a change. A release vote approves a distribution.                                                                |

**What that means for gvy.** Apache’s
[architecture notes](https://github.com/apache/groovy/blob/1d3e79c68/subprojects/groovy-lsp/ARCHITECTURE.md#why-a-first-party-server)
name gvy among the influences on its independent implementation. Sun
[described adoption by other servers as hypothetical](https://github.com/apache/groovy/pull/2936#issuecomment-5731710074).
The clearest commitment so far is to a reusable compiler-based engine. For a migration decision, wait for a published
distribution, then test your build integration, Jenkins metadata and Spock actions against that exact version.

## Try the same edit

Open this file in a disposable project. Enable one provider at a time. Keep the JDK, source roots and dependencies
constant and record the editor and server versions.

```groovy
class Book {
    String title() { 'Groovy' }
}
class Film {
    String title() { 'Metropolis' }
}

String label(def item) { item.title() }
println new Book().title()
println new Film().title()
```

1. Jump from each constructor call’s `title()` to its declaration. Check that the two destinations differ.
2. Preview renaming `Book.title` to `displayTitle`. Look for the declaration and the Book call. Any change to
   `Film.title` is a wrong edit. Record whether the tool skips, flags or rewrites the ambiguous `item.title()`.
3. Change `def item` to `Book item` and repeat. The parameter now gives the engine evidence for including the call.
   Compare the proposed edits before accepting any of them.

## Coverage and updates

This survey covers identifiable public Groovy servers and selected DSL tools. Searches included Groovy LSP, groovyls,
Groovy language server, Jenkins, Grails and Gradle on GitHub and the VS Code Marketplace, plus upstream forks and
related projects. Clients, binary repackagings and forks with no verified feature difference are grouped with their
engine. It is possible to miss private, newly published or differently named implementations.

For activity, page through the [GitHub commits API](https://docs.github.com/en/rest/commits/commits#list-commits) on the
default branch through 11 December 2026, 23:59:59 UTC. Use committer dates for windows and distinct days, including
merges, bots and inherited fork history. Filter Apache to `subprojects/groovy-lsp` and IntelliJ to `plugins/groovy`.
Other counts cover whole repositories. Count
[published releases](https://docs.github.com/en/rest/releases/releases#list-releases) by `published_at`, separating
prereleases and filtering IntelliJ tags to `idea/`. Release lists can change as nightlies expire. These figures measure
visible work and publication, not user adoption or response time.

To refresh a row, pin its initialization code or upstream guide, check the relevant handler and record any client or
project requirements. Keep a tested result separate from a capability declaration.
