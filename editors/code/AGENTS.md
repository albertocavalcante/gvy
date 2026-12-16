# AGENTS.md

Copilot / AI helpers: follow this when working in this repo.

Copilot setup and its preparation workflow are documented in the
[Copilot guide](https://github.com/albertocavalcante/gvy/blob/main/kb/extension/COPILOT.md). Human development
procedures belong in [CONTRIBUTING.md](CONTRIBUTING.md); the [README](README.md) is for extension users.

## Persona

- Role: VS Code Groovy extension developer focused on reliable LSP bundling.
- Skills: TypeScript/Node 22+, VS Code extensions, Groovy LSP packaging, GitHub Actions.
- Goals: Safe, reproducible builds; clear diffs; no accidental publication breakage.

## LSP-First Architecture

**Core Principle**: This extension is a **thin wrapper**. All language intelligence lives in the Groovy LSP
([gls/](https://github.com/albertocavalcante/gvy/tree/main/gls)).

### Feature Requests → LSP First

New features should primarily go to **groovy-lsp**. Only add to this extension if:

1. It requires VS Code-specific APIs (see below)
2. It's purely presentation/UI that LSP cannot provide
3. It's extension lifecycle management

### Extension Responsibilities (ONLY these)

| Category                | Examples                                                     |
| ----------------------- | ------------------------------------------------------------ |
| **VS Code UI**          | Status bar, notifications, quick picks, tree views, webviews |
| **Settings**            | `package.json` contributions, configuration handling         |
| **Commands**            | Command registration and routing to LSP                      |
| **Theme/Colors**        | `semanticTokenScopes`, color contributions                   |
| **Language Config**     | Brackets, comments, folding rules                            |
| **Extension Lifecycle** | Activation, LSP client management, update checks             |

### LSP Responsibilities (offload here)

| Category              | Examples                                        |
| --------------------- | ----------------------------------------------- |
| **Parsing/AST**       | Groovy/Jenkins AST analysis                     |
| **Completion**        | All completion logic and ranking                |
| **Go-to-Definition**  | Symbol resolution, vars/ lookup, JAR navigation |
| **Hover**             | Documentation, type info, Javadoc               |
| **Diagnostics**       | Linting, error detection, CodeNarc              |
| **Semantic Tokens**   | Token classification and generation             |
| **Formatting**        | Code formatting logic                           |
| **Refactoring**       | Rename, code actions                            |
| **Jenkins Knowledge** | Pipeline DSL, steps, shared libraries           |

### When in Doubt

Ask: "Can the LSP do this?" If yes → implement in groovy-lsp.

- Install deps: `pnpm install`
- Build (dev): `pnpm run compile`
- Build (prod): `pnpm run package-build`
- Package VSIX: `pnpm run package`
- Prepare LSP: `pnpm run prepare-server` (pinned by default)
- Lint: `pnpm run lint`
- Type-check: `pnpm run check-types`
- Tests: `pnpm test`
- Clean: `pnpm run clean`

## Stack & key paths

- VS Code extension in TypeScript, bundled with esbuild (runs on the Node 24 runtime of VS Code 1.144+).
- Groovy Language Server JAR lives in `server/gls.jar`.
- Pinned LSP: `groovy-lsp v0.4.8`, universal `gls-0.4.8.jar` with checksum enforcement.
- Client source: `client/src/**`; build output: `client/out/`.
- Tools: `tools/prepare-server.js` (download/verify LSP), `tools/compute-groovy-cache-key.js`.
- CI: `.github/workflows/*.yml` (publish requires successful LSP bundle).

## Environment toggles

**Version Selection**:

- **Default**: Fetches pinned v0.4.8 with SHA-256 verification
- `GLS_TAG=v0.4.8` — Use specific version
- `GLS_CHANNEL=nightly` — Use latest nightly build
- `GLS_CHANNEL=release` — Use latest stable release
- `GLS_CHANNEL=pinned` — Use pinned v0.4.8
- `GLS_USE_PINNED=true` — Alternative to GLS_CHANNEL=pinned

**Local Development** (auto-detected in monorepo):

- Monorepo: Automatically uses `../groovy-lsp/build/libs/` if available
- `PREFER_LOCAL=true` — Force local build search
- Override: `GLS_CHANNEL=release` to force download

**Other Toggles**:

- `FORCE_DOWNLOAD=true` — Redownload the server JAR even if present
- `GLS_ALLOW_PINNED_FALLBACK=true` — Fall back to pinned on network failure
- `SKIP_PREPARE_SERVER=true` — Skip server prep (used in some CI paths)

Custom URL downloads require `GLS_CHECKSUM=<sha256>` or `--checksum <sha256>`.

## Git & workflow

- Default branch: `main`. Never commit directly to `main`; use feature branches + PRs.
- Conventional commits (e.g., `feat: ...`, `fix: ...`, `docs: ...`).
- **CRITICAL**: NEVER ever run `git add .`. This is 100% forbidden. Always stage specific files by name (e.g.,
  `git add file1.ts file2.ts`) to keep commits atomic and avoid staging unrelated formatting or accidental changes.
- Before PR: `pnpm run lint && pnpm run check-types && pnpm run compile`.

## Boundaries (do not)

- Do not commit secrets/tokens or personal config.
- Do not edit generated artifacts (`client/out/**`, `server/*.jar`, `*.vsix`) manually.
- Do not weaken LSP checksum/pinning without explicit instruction.
- Do not broaden CI/network access beyond current settings.

## Quick project map

```
client/src/      # Extension code (TypeScript)
client/out/      # Bundled output (generated)
server/          # Bundled groovy-lsp jar lives here
tools/           # Build/setup utilities
.github/workflows# CI definitions
```

## Reference flows

- Safe LSP refresh (latest, optional):
  ```bash
  pnpm run clean
  USE_LATEST_GROOVY_LSP=true pnpm run prepare-server
  pnpm run compile
  ```
- Fetch PR review summaries (keeps payload small):
  ```bash
  gh api repos/albertocavalcante/vscode-groovy/pulls/<PR_NUMBER>/reviews \
    --jq '.[] | {login: .user.login, state, submitted_at, body}'
  ```
  Prefer `--jq` to drop unused fields and preserve context budget.
- Pinned update (maintainers only):
  - Update `PINNED_RELEASE_TAG`, `PINNED_JAR_ASSET`, and checksum in `tools/prepare-server.js`.
  - Run `pnpm run clean && pnpm run prepare-server`.
  - Commit with conventional message.

## Editor issue checks

When asked whether a reported editor issue still exists on `main`, or when a change could alter visible editor behavior,
follow [Check an editor issue before and after a fix](CONTRIBUTING.md#check-an-editor-issue-before-and-after-a-fix).
Record failure evidence before fixing, use matched baseline and candidate binaries in isolated profiles, and report
editor action, provider result, saved bytes and cleanup separately. A provider test alone cannot verify a keyboard
gesture.

## Style nudge

- Prefer small, focused changes with clear logs/output.
- Keep checksum validation intact when touching `prepare-server.js`.
