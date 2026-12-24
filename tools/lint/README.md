# Lint Configs

This directory contains shared lint configuration files.

- `actionlint.yml`: Actionlint config for GitHub Actions workflows.
- `ghalint.yaml`: Ghalint config for GitHub Actions security policies.
- `detekt.yml`: Detekt rules for Kotlin sources.
- `shellcheckrc`: ShellCheck settings for shell scripts.

## How to run

- actionlint:
  - `actionlint -color -config-file tools/lint/actionlint.yml`
- ghalint:
  - `ghalint -c tools/lint/ghalint.yaml run`
- Kotlin quality checks (Spotless formatting and Detekt analysis):
  - `./gradlew lint`
  - `./gradlew lintFix` to apply formatting fixes and check typed analysis.
- Detekt analysis alone:
  - `./gradlew detektTyped` checks every JVM Kotlin compilation with its own analysis classpath.
  - `./gradlew detekt` runs syntax-only analysis. Some rules require typed analysis.
  - These commands omit Spotless's comma formatting check; use `lint` for the complete policy.
- shellcheck:
  - `shellcheck --rcfile tools/lint/shellcheckrc path/to/script.sh`

## Analyzer and formatter controls

CI runs the lint tool tests with `node --test tools/lint/*.test.mjs`. To exercise the real Gradle producers locally:

```bash
node tools/lint/detekt-analysis-health.mjs --report-root build/analysis-health
node tools/lint/kotlin-formatting-health.mjs --report-root build/formatting-health
```

The analysis control requires a clean typed run and an exact deliberately unsafe finding. The formatting control checks
clean input, rejection, correction, rechecking, and idempotence. Each retains the original Gradle exit and evidence;
expected negative runs succeed only when the intended finding or formatting rejection is proved. Append
`-- GRADLE_ARGS...` to pass toolchain or resource options. Ordinary Gradle lint also checks that Spotless covers every
Detekt Kotlin source while excluding generated build output.
