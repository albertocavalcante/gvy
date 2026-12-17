# gvy

![gvy wordmark in cream on a violet background](editors/code/resources/branding/groove-banner.svg)

**Groovy language tools for your editor.**

Follow a method call across files, see errors as you type and get completions in a Jenkinsfile. gvy includes a language
server and an extension for VS Code, Cursor and VSCodium.

[Install gvy](#get-started) · [Try the example](examples/go-to-definition/README.md) · [Documentation](docs/README.md) ·
[Report a problem](#help-and-feedback)

## Where does the `v` in `v1.2.0` come from?

In `Release.groovy`, the call only passes `'1.2.0'`. Use **Go to Definition** on `forVersion` and VS Code opens
`Tags.groovy`, right where the method adds the prefix.

https://github.com/user-attachments/assets/c5db2a58-b575-45f4-a92a-fa85ee8599de

[Try it with two Groovy files](examples/go-to-definition/README.md) · 8 seconds, silent · gvy v0.5.5 in VS Code

## Get started

The extension requires **VS Code API 1.144 or newer**. Cursor and VSCodium builds must provide a compatible VS Code API;
their own product version numbers differ.

### Install the version in the demo

[**Download the VS Code extension — v0.5.5**](https://github.com/albertocavalcante/gvy/releases/download/v0.5.5/gvy-0.5.5.vsix)

Install **Java 17 or newer**, then run **Extensions: Install from VSIX…** in your editor's Command Palette and select
the downloaded file. The extension includes the server. You can try the example without installing Groovy.

The extension is distributed through GitHub Releases. Marketplace and Open VSX publishing are not enabled yet. See the
[installation guide](docs/installation.md) for editor commands, Java setup, updates, and troubleshooting.

### macOS and Linux with Homebrew

```bash
brew install albertocavalcante/tap/gvy
gvy-install-extension
```

Homebrew installs Java 17, the server, and the released extension, and verifies the downloads. No clone or source build
is required. The helper selects the first available editor: VS Code, Cursor, then VSCodium.

To choose an editor, run `gvy-install-extension cursor` or `gvy-install-extension codium` instead. Then open a `.groovy`
file, `.gradle` file, or `Jenkinsfile`. Reload an existing editor window after installation. Use
`gvy-install-extension --dry-run` to preview the selection without installing.

Check the version from your tap. If you get v0.5.4, its extension
[bundles an older server](docs/installation.md#stable-release-limitation). Use the v0.5.5 download above to follow the
demo.

### Other LSP editors

With Homebrew, set your editor's server command to `gvy` (stdio). You can also use the standalone JAR;
[server setup](docs/lsp/usage.md) covers downloads and socket connections. The server targets LSP 3.17.

## In your editor

- **Write and understand code:** completion, hover documentation, signature help, and compiler and CodeNarc diagnostics.
- **Navigate projects:** definitions, references, and document and workspace symbols.
- **Make changes:** formatting, rename, and code actions.
- **Work with Jenkins:** pipeline step completion and diagnostics, shared libraries, and GDSL support.
- **Work with Spock:** spec detection, block awareness, and test run/debug code lenses.

**Early development:** coverage and correctness vary by project, and Jenkins and Spock support is still evolving. Check
the [feature matrix](docs/lsp/feature-support.md) for current limits and the [Quality Bar](docs/quality-bar.md) for
priorities.

## Choosing Groovy tooling

gvy combines Groovy editing with Jenkins step metadata and Spock test actions in LSP editors. For Grails dynamic
finders, look at Grails Language Server. For IDE refactorings such as Extract Variable, compare IntelliJ IDEA’s native
Groovy plugin.

Apache Groovy develops its language engine alongside the compiler. gvy brings build dependencies and framework metadata
into the editor.
[See how their designs differ and follow the work](docs/lsp/comparison.md#apache-groovy-and-gvy-design-and-direction).

[Feature comparison](docs/lsp/comparison.md#feature-matrix) ·
[Licenses and release activity](docs/lsp/comparison.md#maintenance-and-licenses) ·
[Apache Groovy’s LSP release status](docs/lsp/comparison.md#apache-groovy-governance-and-release-status)

## Find your next step

- [Install or update gvy](docs/installation.md)
- [Configure editor settings and commands](editors/code/README.md#configuration)
- [Connect another editor](docs/lsp/usage.md)
- [Build or contribute](CONTRIBUTING.md)

## Help and feedback

Did gvy take you to the wrong method, miss a completion or flag valid code?
[Open an issue](https://github.com/albertocavalcante/gvy/issues/new) with the smallest example you can share. Include
the cursor position, what you expected, what happened and your gvy, editor and Java versions. Replace private code,
paths and credentials with made-up values.

[Browse existing issues](https://github.com/albertocavalcante/gvy/issues) · [Contribute](CONTRIBUTING.md) ·
[Releases](https://github.com/albertocavalcante/gvy/releases)

## License

[Apache License 2.0](LICENSE).
