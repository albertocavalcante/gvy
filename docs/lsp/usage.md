# Run the standalone language server

Connect gvy to an editor with a Language Server Protocol (LSP) client. If you use VS Code or a compatible editor, the
[extension](../../editors/code/README.md#setup) bundles and starts the server for you.

## Install

You need **Java 17 or newer**. The server JAR includes its Groovy runtime; a separate Groovy installation is not
required to start it.

1. Download `gls-<version>.jar` from [GitHub Releases](https://github.com/albertocavalcante/gvy/releases). There is no
   supported release yet; existing versions are for evaluation.
2. Save it as `gls.jar` in a directory of your choice.
3. From that directory, verify that Java can start it:

   ```bash
   java -Xmx2g -jar gls.jar --help
   ```

The command prints the server's CLI help. The examples below use the renamed `gls.jar`; use its absolute path when
configuring an editor launched from another directory.

To build a JAR from source, follow the [contributor guide](../../CONTRIBUTING.md#build-and-run-the-server). Source
builds produce `gls/build/libs/gls-<version>-all.jar`, which differs from the release asset name.

## Connect over standard input/output

Configure your editor's LSP client to launch:

```bash
java -Xmx2g -jar gls.jar
```

Standard input/output (stdio) is the default transport. The process exchanges LSP messages with the editor; it does not
open an interactive prompt. No listening port is required.

## Connect over a socket

Start the server, then configure your LSP client to connect to `127.0.0.1:8080`:

```bash
java -Xmx2g -jar gls.jar lsp socket --port 8080 --host 127.0.0.1
```

The legacy `socket 8080` form also remains available. Without `--host`, socket mode binds the JVM's loopback address,
normally `127.0.0.1`. For IPv6 loopback, select `--host ::1` and configure the client to use that address.

Binding to a non-loopback address, such as `--host 0.0.0.0` in a container, exposes the unauthenticated server to the
network. Use it only on trusted networks.

## Hover

Source builds default to the native hover engine. It reuses the compiled document, including project types, Groovy
extension methods, and available Groovydoc. Hover follows the current open buffer; a request interrupted by an edit is
rejected instead of displaying stale information. Missing or ambiguous information produces a minimal card rather than a
guessed target.

The separate Core hover engine has been retired. Saved `groovy.languageServer.engine: "core"` values select Native on
startup or restart and log one migration warning per server. This compatibility alias is supported through **0.5.5** and
is removed in **0.5.6**. Change the setting to `native` and restart the language server. Other LSP clients can pass
`"groovy.languageServer.engine": "native"` in initialization options. OpenRewrite remains available as an explicit
server option for its limited feature set; changing engines requires a restart. Released versions may use an earlier
default.

## Check files from the command line

Run diagnostics without starting an editor:

```bash
java -Xmx2g -jar gls.jar check Example.groovy
java -Xmx2g -jar gls.jar check --workspace . --format sarif --output results.sarif Example.groovy
```

The command exits nonzero for source errors or incomplete analysis. TEXT identifies failed files and providers; SARIF
records each requested file’s URI, completion status and failure identifiers in `runs[].properties.gvyFileChecks`, and
reports execution failures as notifications while retaining diagnostics produced by successful analysis. With
`--workspace`, dependency resolution must succeed without warnings for the check to be complete. Without it, the command
checks the specified files without resolving a workspace's dependencies, and Jenkins file patterns containing `/` (such
as the default `vars/*.groovy`) do not apply, because they match relative to the workspace folder.

`--dependency-timeout SECONDS` bounds the wait for that resolution (default 60, at most 86400). A resolution that does
not finish in time makes the check incomplete, so raise the limit for a cold Gradle daemon or a large build. Source
errors and incomplete analysis both exit with status 1; the TEXT and SARIF reports tell them apart.

## Check support and troubleshoot

- Check [LSP feature support](feature-support.md) for protocol methods and known limits.
- Look up [server settings](server-configuration.md), [CLI flags](cli-reference.md), and
  [protocol extensions](protocol-extensions.md).
- Query [runtime facts](runtime-facts.md) when a client needs the running JVM and current hover-engine state.
- Query [server stats](server-stats.md) when a client needs the time each startup phase took.
- Read the [workspace trust protocol](trust-protocol.md) when a client needs to control whether builds are imported.
- If Java cannot open the JAR, check `java -version` and the absolute JAR path configured in your editor.
- For socket connections, check that the client's address and port match the server's, including the IP address family.
- For extension settings and logs, use the [editor guide](../../editors/code/README.md#troubleshooting).
- To report a problem, include reproduction steps, a small Groovy example, and your server, Java, and editor versions in
  a [GitHub issue](https://github.com/albertocavalcante/gvy/issues).

Contributor debugging notes live in the [knowledge base](../../kb/TROUBLESHOOTING.md).

## Requirements

Use Java 17 or newer to run the released standalone JAR. See [installation](../installation.md) for editor API
compatibility and the v0.5.4 bundled-server limitation.

## Build

For a source build, use the [contributor build instructions](../../CONTRIBUTING.md#build-and-run-the-server).

## Run

### Stdio mode (default)

Use the [standard input/output procedure](#connect-over-standard-inputoutput).

### Socket mode

Use the [socket procedure](#connect-over-a-socket).

## Editors

See the [editor guide](../../editors/code/README.md) for VS Code, Cursor, and VSCodium. Other editors need an LSP
client.
