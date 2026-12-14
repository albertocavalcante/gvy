# Work with Gradle

**Prerequisites:** install gvy, open a trusted Gradle project folder, and provide a JDK compatible with that project's
Gradle version. A Gradle wrapper may download its distribution and project configuration can execute code; see
[private environments](private-environments.md).

For example, open a project containing `settings.gradle` and this `build.gradle`:

```groovy
plugins { id 'groovy' }
repositories { mavenCentral() }
dependencies { implementation localGroovy() }
```

Open `build.gradle`, wait for dependency resolution, and try completion in the file. The extension can also run
**Gradle: Build**, **Gradle: Test**, or **Gradle: Clean** from the Command Palette, using the project wrapper when
present. These commands execute the project's build, not just editor analysis.

Project configuration, network access, dependencies and JDK compatibility affect the result. An unresolved dependency
can leave language results incomplete; a successful task does not prove every language feature is correct. See
[Java](java.md) for JDK selection and [troubleshooting](troubleshooting.md) for failures. For task definitions and
development-source options, see the [commands](reference-commands.md) and [settings](reference-settings.md) references.

## Build servers (BSP)

A `.bsp/*.json` connection file in the workspace is **not used by default**. Connecting to a build server runs the
command line that file names, and the file can come with the repository, so the choice is yours alone:

- VS Code: set `groovy.bsp.enabled` to `true` in your **user** settings (a workspace cannot set it) and restart the
  server.
- Command line and other editors: start the server with `gls --enable-bsp` (for example `gls --enable-bsp check ...`).

`groovy.gradle.buildStrategy` only chooses among the build tools that are enabled; it cannot turn BSP on. Without the
flag a Gradle or Maven project is resolved with the native integration, and other projects have no build tool.
