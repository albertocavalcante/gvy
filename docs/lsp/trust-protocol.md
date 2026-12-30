# Workspace trust protocol

Importing a build runs code that the workspace controls: Gradle build scripts, the Maven wrapper or Maven plugins, and
the command that a `.bsp` connection file names. The trust protocol lets the client that starts the server decide
whether that may happen.

## Opt in when starting the server

The client opts in by starting the server with the boolean flag `--trust-from-client`, which takes no value:

```sh
gls --trust-from-client
java -jar gls.jar --trust-from-client
```

The flag is accepted only when `gls` runs as a language server: with no subcommand, or with `lsp`. With `check`, `index`
or any other command, or when the flag is given twice, the server reports a usage error and exits with a non-zero
status. The flag cannot be set through an environment variable, a system property, a workspace file or an initialization
option. Only the process that launches the server can add it.

Add the flag only to a server that knows it. An older server rejects unknown flags and exits.

## Send the initial decision

With the flag present, the server reads `initializationOptions.authority.execution` from the `initialize` request:

```json
{ "initializationOptions": { "authority": { "execution": "granted" } } }
```

| Value of `execution`                                           | Decision                                 |
| -------------------------------------------------------------- | ---------------------------------------- |
| `"granted"`                                                    | Granted: builds are imported on startup. |
| `"denied"`                                                     | Denied.                                  |
| Missing `authority` or `execution`, or a value of another type | Denied.                                  |
| Any other string                                               | Denied.                                  |

Matching is exact and case-sensitive. `"Granted"` and `"GRANTED"` are denied.

## Change the decision at runtime

The client sends the notification `gvy/authorityChanged` with params `{ "execution": "granted" }` or
`{ "execution": "denied" }`. The same exact matching applies; any other value means denied.

- `granted` after `denied` starts the build import without a server restart.
- `denied` after `granted` stops further imports. It cancels an import that is in flight, as far as the build tool
  supports cancellation. It cannot undo an import that already ran: the build's code has already executed, and its
  effects remain. The server drops the imported build model and continues with syntax-level features.

## What denied means

When the decision is denied, nothing runs on behalf of the workspace: no Gradle model fetch or Gradle Tooling API
connection, no Maven launch or Maven wrapper, no Build Server Protocol connection, and no other process start.

Syntax-level features keep working: parsing, syntax diagnostics, outline, formatting and in-file navigation.
Dependency-aware features have no build classpath.

## How the client sees the state

Dependency resolution ends with the status code `WORKSPACE_NOT_TRUSTED`. The client sees it in two places:

- The progress ends with the message "Build import is off: this workspace is not trusted", and a `window/showMessage` of
  type info carries the same text.
- The quiescent `groovy/status` notification carries that message with `errorCode: "WORKSPACE_NOT_TRUSTED"` and no
  `errorDetails`. Its health is not an error.

This is a distinct, deliberate state, not a failed import. Clients should not offer "retry" for it. A client may offer
its own "trust this workspace" action and then send `gvy/authorityChanged`.

```mermaid
sequenceDiagram
  participant C as Client
  participant S as gls server
  C->>S: start with --trust-from-client
  C->>S: initialize (authority.execution "denied")
  S-->>C: status WORKSPACE_NOT_TRUSTED
  Note over C: User trusts the workspace
  C->>S: gvy/authorityChanged { execution: "granted" }
  Note over S: Build import runs
```

Text equivalent: the client starts the server with `--trust-from-client` and initializes with `denied`. The server
reports `WORKSPACE_NOT_TRUSTED`. After the user trusts the workspace, the client sends `gvy/authorityChanged` with
`granted`, and the build import runs.

## Limits

- The flag must come before any subcommand: `gls --trust-from-client lsp` works, while `gls lsp --trust-from-client` is
  rejected as an unknown option.
- In socket mode every connecting client is treated as the launching client and can send `granted`. Do not combine the
  flag with a socket that other clients can reach.
- Cancellation on `denied` is cooperative. A Gradle operation is cancelled. A Maven command or BSP server that is
  already running finishes, or ends at its own timeout, and the server discards its result.
- `granted` has no effect when start-up skipped dependency resolution (no workspace folder, or the JDK pre-flight check
  stopped it) until the server restarts.
- Denied covers build execution and file execution preparation. The server may still download artifacts that it resolves
  itself, for example Jenkins plugin metadata. `groovy/runTest` still returns command lines that name the workspace's
  `./gradlew` or `./mvnw` for the client to run, so a trust-aware client must gate running those itself.
  `groovy/prepareFileExecution` refuses to prepare run plans whenever the session's execution authority is denied or
  unconfigured, even if the request sets `trusted: true`.

## Enabling BSP does not grant trust

`--enable-bsp` only enables detection of `.bsp` connection files. With `--trust-from-client` present, BSP still needs
`granted`. Enabling a capability never grants trust.

## Without the flag

Without the flag, workspace execution is **denied by default**: no Gradle, Maven or BSP build is imported,
`groovy/prepareFileExecution` refuses to prepare run plans, `authority` in the initialization options and
`gvy/authorityChanged` are ignored, and the server logs once at start-up that build import is disabled because no trust
source is configured. Syntax-level features continue to work and `groovy/status` reports `WORKSPACE_NOT_TRUSTED`.

## Guidance for clients

- Add `--trust-from-client` from client code only, never from a workspace-controlled setting.
- Send `granted` only when the user trusts the workspace and a workspace folder is open.
- Forward the editor's "trust granted" event as `gvy/authorityChanged`.
- The VS Code extension launches the server with `--trust-from-client`, sends the initial trust state in
  `initializationOptions.authority.execution`, and forwards `onDidGrantWorkspaceTrust` as `gvy/authorityChanged`. The
  Zed extension does not send the flag yet.
