<!-- SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Follow a method call across Groovy files

[Install gvy](../../README.md#get-started) and open an empty folder in VS Code. Save both files below in `src/demo/`
under that folder. No build script or project dependencies are needed.

**`src/demo/Release.groovy`**

```groovy
package demo

class Release {

    String tag() {
        Tags tags = new Tags()
        tags.forVersion('1.2.0')
    }

}
```

**`src/demo/Tags.groovy`**

```groovy
package demo

class Tags {

    String forVersion(String version) {
        "v${version}"
    }

}
```

## Find the prefix

1. Open `Tags.groovy`, then `Release.groovy`. Wait for the Groovy language server to start.
2. Put the cursor inside `forVersion` on line 7. Choose **Go to Definition** from the context menu.
3. VS Code opens `Tags.groovy` at the method on line 5. The return value on the next line explains how `1.2.0` becomes
   `v1.2.0`.

The [earlier recording](https://github.com/user-attachments/assets/c5db2a58-b575-45f4-a92a-fa85ee8599de) shows the same
navigation in a trusted, two-file workspace with gvy v0.5.5, VS Code 1.148.0 and Java 21 on macOS. A script selects the
call, invokes VS Code's **Go to Definition** command and highlights the returned string. The code stays unchanged. The
example covers this typed receiver. Dynamic calls and projects with missing dependencies can give different results.

The recording uses an earlier version of these files with explicit return statements and fewer blank lines. When we
repeated the example, CodeNarc underlined `String` for a missing blank line above the method and `return` because Groovy
can return the last expression implicitly.
[Misleading underline positions are a known issue](https://github.com/albertocavalcante/gvy/issues/1206). The files
above use implicit returns and include the blank lines. The line numbers refer to these files.

If the jump doesn't work, check that both files are saved in the same folder and the editor shows Groovy as the
language. [Tell us what happened](../../README.md#help-and-feedback).

<details>
<summary>Maintainers · Refresh the recording</summary>

At each stable release or after a change to definition lookup, the extension maintainer should repeat the steps with the
released VSIX in a fresh profile. Verify the target file and method, check that neither file changed and confirm that
the version string itself has no definition. Keep the tested package version and checksum with the capture notes.

If the steps or result change, update the example and record the new behavior before updating the claim. If the jump
fails, remove the clip and flag the limitation until it works again. Capture only the example window, check the entire
silent export for private information and upload the MP4 as a new GitHub attachment on the update PR. Keep video files
out of Git. Update this page’s recording link, version and line numbers. Check the rendered link and playback. The
[project README](../../README.md) has a separate Jenkinsfile demo. Keep the previous recording available to older
revisions.

</details>
