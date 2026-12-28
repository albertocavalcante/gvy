# gvy

![gvy wordmark in cream on a violet background](editors/code/resources/branding/groove-banner.svg)

**Groovy language tools for your editor.**

Follow a method call across Groovy files, inspect diagnostics and get suggestions while editing a Jenkinsfile. gvy
includes a language server and an extension for VS Code, Cursor and VSCodium.
[Support varies by project](docs/lsp/feature-support.md), especially for dynamic Groovy and framework-specific code.

[Install gvy](#get-started) · [Try Groovy navigation](examples/go-to-definition/README.md) ·
[Documentation](docs/README.md) · [Report a problem](#help-and-feedback)

## Capture command output in a Jenkinsfile

You want the Git commit ID as text. In this Jenkins `sh` step, gvy suggests both `returnStatus` and `returnStdout`. The
first gives you the exit code. Choose **`returnStdout: true`** for the output, then call `trim()` to remove the trailing
newline.

https://github.com/user-attachments/assets/6f6a2b78-6145-4967-a558-4391b69e89e7

A 10-second silent recording shows gvy v0.5.5 in VS Code. A script enters the prefix, invokes suggestions and opens the
parameter help. The pipeline never runs.

<details>
<summary>Try the completion in VS Code</summary>

After [installing gvy](#get-started), open an empty folder you trust. Save this example as `Jenkinsfile` and wait for
the Groovy language server to start. You can try the editor steps without a Jenkins account.

```groovy
node {
    def revision = sh(
        script: 'git rev-parse HEAD',
        returnStdout: true
    )
    echo revision.trim()
}
```

1. Replace `returnStdout: true` with `ret`. Run **Trigger Suggest** from the Command Palette.
2. Look for both options. The first item can be `returnStatus`. Keep typing until you have `returnStd`.
3. Select `returnStdout`, accept `true` and hover over `returnStdout` to read what it does.

This example uses a built-in step description. Your own plugins and shared libraries may need
[additional configuration](docs/user/jenkins.md). Running the command in Jenkins requires a Git checkout on the agent.

</details>

## Get started

There is no supported release yet; the first will be v0.1.0. The v0.2.0 to v0.5.5 releases, including the demo build and
the current Homebrew version, are unsupported proof-of-concept (POC) builds. To test what comes next, use a
[release candidate](docs/installation.md#release-candidates).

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
