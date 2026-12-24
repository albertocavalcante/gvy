<!--
SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
SPDX-License-Identifier: Apache-2.0
-->

# Groovy syntax oracle

A developer-only oracle for plan milestone M4.1 ([#3147](https://github.com/albertocavalcante/gvy/issues/3147)). It runs
real Groovy releases over one shared case set and commits what each release accepts or rejects. It is not part of
`./gradlew test`, and nothing in gvy's parser generates its own answers.

Design source: [`kb/JENKINS_ORACLE_TOOLING.md`](../../kb/JENKINS_ORACLE_TOOLING.md) and
[M4.1 in the reparse plan](../../kb/INCREMENTAL_REPARSE_DELIVERY_PLAN.md#m41--establish-the-independent-syntax-comparison-corpus-and-runner).

```mermaid
flowchart LR
  L["lock.json<br/>6 jars, SHA-256"] --> F[fetch] --> C[("cache outside the repo")]
  K["case.toml<br/>reviewed expectations"] --> R
  C --> R["run / check<br/>one JVM per release line<br/>parse-only probe"]
  R --> O["oracle.json<br/>generated observations"]
  O --> G{"check: drift or<br/>expectation mismatch?"}
  K --> G
```

## What it measures

`probe.groovy` runs on each pinned core jar in its own JVM (`-Xmx512m`, sequential) and, for every case file, does
exactly this, with no `CompilationUnit`, so no AST transform runs:

```groovy
def unit = new SourceUnit(name, text, config, null, new ErrorCollector(config))
unit.parse(); unit.completePhase(); unit.nextPhase(); unit.convert()
```

The verdict is _accepted_, or _rejected_ with the first error's line, column and message (first line only). Rejections
that the parser reports during AST building (for example Groovy 3 and 4 reporting a duplicated `_` parameter) count as
rejections. Anything the compiler finds after conversion (semantic analysis, class generation) is out of scope: a
construct such as `===` is accepted by the 2.x parser and only fails later.

The core jar is self-sufficient for this: every release line shades ANTLR (and ASM) into the jar, so no other dependency
is on the class path.

## Commands

Run from the repository root with the pinned project-local toolchain (`.reuse`); the tool itself is stdlib-only.

```sh
R="uv run --offline --locked --project .reuse"
$R python -m tools.groovy_oracle validate     # offline: schema of case.toml / suite.toml / lock.json
$R python -m tools.groovy_oracle table        # offline: feature x version matrix from the committed results
$R python -m tools.groovy_oracle fetch        # connected: download + SHA-256 verify into the cache
$R python -m tools.groovy_oracle run          # run all cases, print oracle.json content, flag expectation mismatches
$R python -m tools.groovy_oracle run --write  # rewrite every oracle.json and oracle-runs.json
$R python -m tools.groovy_oracle check        # re-run and diff against the committed files; exit 1 on drift
$R python -m tools.groovy_oracle lock --bump 5.0=5.0.9   # connected: re-derive lock.json entries
```

Offline checks (what CI can run without network or a JVM), also the lint gate this tool is held to:

```sh
F=$(ls tools/groovy_oracle/*.py)
$R ruff format --check $F && $R ruff check $F && $R basedpyright $F && $R ty check $F
$R python -m unittest -v tools.groovy_oracle.test_lock tools.groovy_oracle.test_corpus tools.groovy_oracle.test_runner
$R python -m tools.groovy_oracle validate
```

No workflow runs these yet: the existing tool-test steps live in a job that builds the language server JAR first, and
widening it was out of scope for this slice. Wiring them into CI is the follow-up.

### Jars and cache

`lock.json` pins one core jar per release line (coordinate, size, SHA-256, and the checksums Maven Central publishes).
`fetch` downloads only from `https://repo1.maven.org/maven2/`, verifies size and SHA-256 before the file enters the
cache, and refuses on mismatch. The cache is `${XDG_CACHE_HOME:-~/.cache}/gvy/groovy-oracle/`, outside the repository
(about 42 MiB). Groovy 2.4.21 publishes only a `.sha1` on Central, so its lock entry records the SHA-256 we computed and
the SHA-1 cross-check; every other line was cross-checked against Central's `.sha256` as well.

| Line | Coordinate                          | SHA-256                                                            |
| ---- | ----------------------------------- | ------------------------------------------------------------------ |
| 2.4  | `org.codehaus.groovy:groovy:2.4.21` | `cc637a03e8ffddd487177bed948f162200a08f4847089091e06d70c2a1480fee` |
| 2.5  | `org.codehaus.groovy:groovy:2.5.23` | `fe3238310d2334b37ed8e6ed219f8a33429eae6548085e822e4d1aad3a471579` |
| 3.0  | `org.codehaus.groovy:groovy:3.0.25` | `ad009e985dd84e4f524f4ed1751866da5bef816b691851bfbcefa48a01180a07` |
| 4.0  | `org.apache.groovy:groovy:4.0.33`   | `5240a9151289115e4d447d6b6d4cb9ac8a9fc6374e079714dfeeffda42323be8` |
| 5.0  | `org.apache.groovy:groovy:5.0.8`    | `942993eee2a6a8f5fcbc1bc76c1ab18d179d598c9b29c8fc96a0138b162e0fa8` |
| 6.0  | `org.apache.groovy:groovy:6.0.2`    | `b5459c0955f0fcb9c393e394eef63de03f82f6aafb83d93699a5aac380af8654` |

## JDK notes

Choose the JVM per line with `--java LINE=PATH`, `GROOVY_ORACLE_JAVA_<MAJOR>_<MINOR>` (for example
`GROOVY_ORACLE_JAVA_2_4`), `GROOVY_ORACLE_JAVA`, then `JAVA_HOME/bin/java`, then `java`. `oracle-runs.json` records
which Groovy and JDK produced the committed results; `check` does not compare the JDK, it compares verdicts.

The same corpus was re-run on each Homebrew OpenJDK on the Mac that generated the results (full `check`, per line):

| JDK                      | 2.4.21    | 2.5.23       | 3.0.25       | 4.0.33    | 5.0.8     | 6.0.2                        |
| ------------------------ | --------- | ------------ | ------------ | --------- | --------- | ---------------------------- |
| 11                       | identical | identical    | identical    | identical | identical | cannot start (class file 61) |
| 17                       | identical | identical    | identical    | identical | identical | identical                    |
| 21 (used for the commit) | identical | identical    | identical    | identical | identical | identical                    |
| 25                       | identical | cannot start | identical    | identical | identical | identical                    |
| 27                       | identical | cannot start | cannot start | identical | identical | identical                    |

"Cannot start" is the probe failing to compile on that JVM (ASM in the old jar rejects the JDK's class file version:
`Unsupported class file major version 69` on 25, `71` on 27), so it is a harness limit on old releases and says nothing
about their parsers. For Groovy 2.4 and 2.5 use JDK 17 or 21. 2.4.21 starts on every JDK tried. Groovy 6 needs JDK 17 or
newer.

## Corpus

```text
tests/corpus/groovy-syntax/
  suite.toml                  release lines and the required case ids (the contract with checker work)
  oracle-runs.json            generated: Groovy and JDK versions behind the committed results
  <feature-id>/
    case.toml                 reviewed: summary, release-note URL, notes and an expected verdict per line
    <name>.groovy             one small original source per file
    oracle.json               generated by `run --write`; never hand-edited
```

Each `.groovy` file exercises one feature and starts with a three-line SPDX header, so reported lines are offset by
three. The oracle wins over a written expectation: when `run` reports "expectation differs", fix `case.toml` and explain
the surprise in `notes`.

### Adding a case

1. Create `tests/corpus/groovy-syntax/<feature-id>/` (kebab-case, equal to `id`) with the source file and a `case.toml`
   copied from a neighbour. List every `.groovy` file; give each `expect` for all six lines.
2. Add the id to `required` in `suite.toml` if the case is part of the contract.
3. `validate`, then `run`. Fix any expectation the oracle contradicts. Then `run --write` and commit the `oracle.json`.
   Another suite (#2335, #2349) can add directories without changing the runner.

## Results

A = accepted by the parser, R = rejected. Generated with `table` from the committed `oracle.json` files.

| Case                      | File                         | 2.4 | 2.5 | 3.0 | 4.0 | 5.0 | 6.0 |
| ------------------------- | ---------------------------- | --- | --- | --- | --- | --- | --- |
| array-initializer         | new-array.groovy             | R   | R   | A   | A   | A   | A   |
| array-multi-dimensional   | java-style.groovy            | R   | R   | R   | R   | A   | A   |
| async-await               | await-async.groovy           | A   | A   | A   | A   | A   | A   |
| closure                   | basic.groovy                 | A   | A   | A   | A   | A   | A   |
| command-chain             | chain.groovy                 | A   | A   | A   | A   | A   | A   |
| command-expression        | two-arguments.groovy         | A   | A   | A   | A   | A   | A   |
| decimal-no-leading-zero   | half.groovy                  | R   | R   | A   | A   | A   | A   |
| defer                     | block.groovy                 | A   | A   | A   | A   | A   | A   |
| destructuring-map         | keys.groovy                  | R   | R   | R   | R   | R   | A   |
| destructuring-rest-head   | head.groovy                  | R   | R   | R   | R   | R   | A   |
| destructuring-rest-tail   | tail.groovy                  | R   | R   | R   | R   | R   | A   |
| do-while                  | loop.groovy                  | R   | R   | A   | A   | A   | A   |
| elvis-assignment          | assign.groovy                | R   | R   | A   | A   | A   | A   |
| for-await                 | loop.groovy                  | R   | R   | R   | R   | R   | A   |
| for-classic-comma         | two-variables.groovy         | R   | R   | A   | A   | A   | A   |
| for-loop-index            | index-variable.groovy        | R   | R   | R   | R   | A   | A   |
| for-multi-assignment      | init.groovy                  | R   | R   | A   | A   | A   | A   |
| gstring                   | interpolation.groovy         | A   | A   | A   | A   | A   | A   |
| identity-comparison       | identical.groovy             | A   | A   | A   | A   | A   | A   |
| identity-comparison       | not-identical.groovy         | A   | A   | A   | A   | A   | A   |
| implication-operator      | operator.groovy              | R   | R   | R   | R   | A   | A   |
| import-module             | sql.groovy                   | R   | R   | R   | R   | R   | A   |
| inner-class-new           | outer-new.groovy             | A   | A   | A   | A   | A   | A   |
| instanceof-pattern        | variable.groovy              | R   | R   | R   | R   | A   | A   |
| interface-default-method  | default.groovy               | R   | R   | A   | A   | A   | A   |
| interface-private-method  | private-static.groovy        | R   | R   | R   | R   | A   | A   |
| intersection-cast-lambda  | runnable-serializable.groovy | R   | R   | A   | A   | A   | A   |
| lambda                    | block-body.groovy            | R   | R   | A   | A   | A   | A   |
| lambda                    | expression-body.groovy       | R   | R   | A   | A   | A   | A   |
| method-reference          | constructor.groovy           | R   | R   | A   | A   | A   | A   |
| method-reference          | unbound.groovy               | R   | R   | A   | A   | A   | A   |
| nested-code-block         | in-method.groovy             | R   | R   | A   | A   | A   | A   |
| newline-before-brace      | if-brace.groovy              | A   | A   | A   | A   | A   | A   |
| newline-leading-dot       | method-chain.groovy          | A   | A   | A   | A   | A   | A   |
| newline-leading-operator  | unary-plus.groovy            | A   | A   | A   | A   | A   | A   |
| newline-trailing-operator | binary-plus.groovy           | A   | A   | A   | A   | A   | A   |
| non-sealed                | keyword.groovy               | R   | R   | R   | A   | A   | A   |
| not-in                    | negated-in.groovy            | R   | R   | A   | A   | A   | A   |
| not-instanceof            | negated-instanceof.groovy    | R   | R   | A   | A   | A   | A   |
| permits                   | clause.groovy                | R   | R   | R   | A   | A   | A   |
| range-exclusive-left      | left-open.groovy             | R   | R   | R   | A   | A   | A   |
| record                    | point.groovy                 | A   | A   | A   | A   | A   | A   |
| safe-index                | list.groovy                  | R   | R   | A   | A   | A   | A   |
| sealed                    | keyword.groovy               | R   | R   | R   | A   | A   | A   |
| switch-arrow              | statement.groovy             | R   | R   | R   | A   | A   | A   |
| switch-expression         | assigned.groovy              | R   | R   | R   | A   | A   | A   |
| try-with-resources        | declared.groovy              | R   | R   | A   | A   | A   | A   |
| underscore-placeholder    | lambda.groovy                | R   | R   | R   | R   | A   | A   |
| underscore-placeholder    | multi-assignment.groovy      | R   | R   | A   | A   | A   | A   |
| val-declaration           | local.groovy                 | A   | A   | A   | A   | A   | A   |
| val-declaration           | typed.groovy                 | R   | R   | A   | A   | A   | A   |
| var-declaration           | local.groovy                 | A   | A   | A   | A   | A   | A   |
| var-multi-assignment      | pair.groovy                  | R   | R   | A   | A   | A   | A   |
| yield-return              | generator.groovy             | R   | R   | R   | R   | R   | A   |

Surprises against the release notes (each recorded in that case's `notes`): `val`, `defer`, `await async` and
`record Point(int x, int y) {}` parse on every line because they are plain identifiers, command expressions or method
declarations before they become keywords, so a syntax-only checker must not call them errors; the 2.x parser accepts
`===`, `!==` and `Outer.new Inner()`; 3.0 already accepts `.5`, `var (x, y) = ...` and the intersection-type cast.
