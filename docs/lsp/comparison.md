# Choosing Groovy editor support

Start with the project your editor needs to understand. A Jenkins step supplied by a plugin, a GORM finder generated
from a property name and a method declared in Java all look like calls in Groovy. Each needs different information
before completion or navigation can work.

| If your work depends on…                           | Try first                          | What to check                                            |
| -------------------------------------------------- | ---------------------------------- | -------------------------------------------------------- |
| Jenkins pipelines and Spock tests in an LSP editor | gvy                                | Can it see your step metadata and test dependencies?     |
| Matching a specific Apache Groovy compiler         | Apache Groovy’s own server         | Can your editor supply the classpath and source roots?   |
| Joint Java and Groovy analysis                     | Groovy Language Server EDT         | Can its Eclipse workspace resolve your Java sources?     |
| A standalone JAR with an explicit classpath        | Moonshine’s Groovy Language Server | Do your library JARs resolve with `groovy.classpath`?    |
| Grails conventions, GORM or GSP                    | Grails Language Server             | Can you trust the build and run its required JDK?        |
| Refactoring inside IntelliJ IDEA                   | The native Groovy plugin           | Does the IDE project model include all affected modules? |

**Snapshot, 12 December 2026.** This is a source and documentation comparison. No common runtime or speed test was run.
The
[gvy capabilities](https://github.com/albertocavalcante/gvy/blob/9acdbcab904965690523bb3b763837c175481182/gls/src/main/kotlin/com/github/albertocavalcante/gvy/gls/config/ServerCapabilitiesFactory.kt)
describe development source. The [stable v0.5.4 extension](../installation.md#stable-release-limitation) bundles server
0.4.8. Check the actual server version before comparing results.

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
- **Apache Groovy** ships the
  [groovy-lsp module](https://github.com/apache/groovy/tree/1d3e79c68705eab960e55d0c19265e9cbd90bdbd/subprojects/groovy-lsp)
  in its source tree. It uses the compiler from the same Groovy distribution. The client supplies the classpath. The
  server can follow Groovy references into Java source, leaves Java editing to a Java server and does not run Gradle or
  Maven or load GDSL.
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

To refresh a row, pin its initialization code or upstream guide, check the relevant handler and record any client or
project requirements. Keep a tested result separate from a capability declaration.
