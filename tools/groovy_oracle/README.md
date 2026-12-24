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

`probe.groovy` runs on each pinned core jar in its own JVM (`-Xmx512m`, sequential) and records two verdicts per case
file:

- **parse**: `SourceUnit` `parse`, `completePhase`, `nextPhase`, `convert` with no `CompilationUnit`, so no AST
  transform runs. A grammar-level answer.
- **compile**: a fresh `CompilerConfiguration` and `CompilationUnit` taken to `CLASS_GENERATION`, in memory (nothing is
  written, no extra class path, transforms run). A rejection also records the phase that failed.

A rejected verdict carries the first error's line, column and message (first line only). Rejections the parser reports
while building the AST (a duplicated `_` parameter in Groovy 3 and 4, say) count as parse rejections.

The two disagree where the parser accepts something that means another thing or fails later (`===` on 2.x, `val` on 3.0
to 5.0, `var (_, y, _)` on 3.0 and 4.0, `record` on 2.x). A syntax-only checker needs `compile` for those, so cases are
written to compile for reasons that depend only on the feature (for example the sealed cases declare their permitted
classes).

The core jar is self-sufficient: every release line shades ANTLR (and ASM) into the jar, so no other dependency is on
the class path.

## Commands

Run from the repository root with the pinned project-local toolchain (`.reuse`); the tool itself is stdlib-only.

```sh
R="uv run --offline --locked --project .reuse"
$R python -m tools.groovy_oracle validate     # offline: schema of case.toml / suite.toml / lock.json
$R python -m tools.groovy_oracle table        # offline: feature x version matrix (parse/compile) from the committed results
$R python -m tools.groovy_oracle derive       # offline: check each `compiles_since` in case.toml against oracle.json (--write updates it)
$R python -m tools.groovy_oracle fetch        # connected: download + SHA-256 verify into the cache
$R python -m tools.groovy_oracle run          # run all cases, print oracle.json content, flag expectation mismatches
$R python -m tools.groovy_oracle run --write  # rewrite every oracle.json, oracle-runs.json and the derived `compiles_since` fields
$R python -m tools.groovy_oracle check        # re-run; diff both verdicts and `compiles_since` against the committed files; exit 1 on drift
$R python -m tools.groovy_oracle lock --bump 5.0=5.0.9   # connected: re-derive lock.json entries
```

Offline checks (what CI can run without network or a JVM), also the lint gate this tool is held to:

```sh
F=$(ls tools/groovy_oracle/*.py)
$R ruff format --check $F && $R ruff check $F && $R basedpyright $F && $R ty check $F
$R python -m unittest -v tools.groovy_oracle.test_lock tools.groovy_oracle.test_corpus tools.groovy_oracle.test_runner
$R python -m tools.groovy_oracle validate && $R python -m tools.groovy_oracle derive
```

No workflow runs these yet: the existing tool-test steps live in a job that builds the language server JAR first, and
widening it was out of scope for this slice. Wiring them into CI is the follow-up.

### Jars and cache

`lock.json` pins one core jar per release line (coordinate, size, SHA-256, and the checksums Maven Central publishes).
`fetch` downloads only from `https://repo1.maven.org/maven2/`, verifies size and SHA-256 before the file enters the
cache, and refuses on mismatch. It ignores proxy environment variables and refuses any redirect hop that leaves
`https://repo1.maven.org/maven2/`. `lock` moves a jar into the cache only after Central's published checksums agree. The
cache is `${XDG_CACHE_HOME:-~/.cache}/gvy/groovy-oracle/`, outside the repository (about 42 MiB). Groovy 2.4.21
publishes only a `.sha1` on Central, so its lock entry records the SHA-256 we computed and the SHA-1 cross-check; every
other line was cross-checked against Central's `.sha256` as well.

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
which Groovy and JDK produced the committed results; `check` does not compare the JDK, it compares both verdicts.

The same corpus was re-run on each Homebrew OpenJDK on the Mac that generated the results (`check` per line; parse and
compile verdicts alike):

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
    case.toml                 reviewed: summary, release-note URL, notes, expected parse verdict per line; derived `compiles_since`; the meaning contract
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
3. Add `meaning_since` (the case's `introduced`, or `none` when it is the first line) and leave `compiles_since` out.
   `run --write` tolerates that, writes `oracle.json` and derives `compiles_since`; read its "expectation differs" lines
   and fix any `expect` the oracle contradicts (explain it in `notes`), then `run --write` again and `check`. Commit the
   `oracle.json` files. Another suite (#2335, #2349) can add directories without changing the runner.

## Results

Each cell is `parse/compile`: `A` accepted, `R` rejected (so `A/R` parses but does not compile). A dagger (†) marks a
file that is not discriminating: it is accepted on every line, so it documents how old lines read the construct and does
not count as coverage of it.

### Contract for the version checker

Every file carries three fields beside its reviewed `expect` table:

| Field             | Source                  | Meaning                                                                                                                                                                                                                                  |
| ----------------- | ----------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `compiles_since`  | derived by the tool     | The first line whose **compile** verdict is accepted and stays accepted on every later line. `none`: every line compiles. `never`: the last line does not. `derive` and `check` fail if it disagrees with `oracle.json`.                 |
| `meaning_since`   | hand-written, validated | The release-note version where the construct gets its modern meaning: the case's `introduced`, or `none` when that is the first line.                                                                                                    |
| `meaning_differs` | hand-written            | A one-line reason. Required exactly when `compiles_since` differs from `meaning_since` (including `none`), and forbidden otherwise. `validate`, `derive` and `check` fail on a mismatch without a reason or a reason without a mismatch. |

A checker reading them treats a finding for a target release below `compiles_since` as an error, and a target in
`[compiles_since, meaning_since)` as a "means something else" warning (the source compiles, but not as the construct it
looks like). `discriminating = false` is written exactly where `compiles_since` is `none`, and only there.

Cases where `meaning_differs` applies:

| Case/file                                      | compiles_since | meaning_since | Why                                                                        |
| ---------------------------------------------- | -------------- | ------------- | -------------------------------------------------------------------------- |
| var-declaration/local                          | none           | 3.0           | 2.x compiles `var x = 1` with `var` as an ordinary type name               |
| inner-class-new/outer-new                      | none           | 3.0           | 2.x already compiles `Outer.new Inner()` with a plain class name           |
| async-await/await-async                        | none           | 6.0           | `async` and `await` are ordinary method calls before Groovy 6              |
| defer/block                                    | none           | 6.0           | `defer` is a method call taking a closure before Groovy 6                  |
| record/point                                   | 3.0            | 4.0           | 3.0 compiles it as a method named `Point` returning a type called `record` |
| val-declaration/typed                          | 3.0            | 6.0           | `val` before a typed name compiles from 3.0 (cause not investigated)       |
| decimal-no-leading-zero/half                   | 3.0            | 4.0           | 3.0 already compiles `.5`; the notes list it as new in 4.0                 |
| intersection-cast-lambda/runnable-serializable | 3.0            | 6.0           | 3.0 to 5.0 already compile the cast                                        |
| var-multi-assignment/pair                      | 3.0            | 5.0           | 3.0 and 4.0 compile it with `var` as an ordinary type name                 |

`async-await` and `defer` have no Groovy 6 construct that is rejected before 6.0 at parser level: the 6.0 release notes
define no async method modifier and use `defer` only as a block inside async closures. The parser-level Groovy 6 syntax
around them is `for await` and `yield return`, which have their own cases.

### Matrix

Generated with `table` from the committed files.

| Case                                                                     | File                         | compiles_since | meaning_since | 2.4 | 2.5 | 3.0 | 4.0 | 5.0 | 6.0 |
| ------------------------------------------------------------------------ | ---------------------------- | -------------- | ------------- | --- | --- | --- | --- | --- | --- |
| array-initializer                                                        | new-array.groovy             | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| array-multi-dimensional                                                  | java-style.groovy            | 5.0            | 5.0           | R/R | R/R | R/R | R/R | A/A | A/A |
| async-await                                                              | await-async.groovy †         | none           | 6.0           | A/A | A/A | A/A | A/A | A/A | A/A |
| closure                                                                  | basic.groovy †               | none           | none          | A/A | A/A | A/A | A/A | A/A | A/A |
| command-chain                                                            | chain.groovy †               | none           | none          | A/A | A/A | A/A | A/A | A/A | A/A |
| command-expression                                                       | two-arguments.groovy †       | none           | none          | A/A | A/A | A/A | A/A | A/A | A/A |
| decimal-no-leading-zero                                                  | half.groovy                  | 3.0            | 4.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| defer                                                                    | block.groovy †               | none           | 6.0           | A/A | A/A | A/A | A/A | A/A | A/A |
| destructuring-map                                                        | keys.groovy                  | 6.0            | 6.0           | R/R | R/R | R/R | R/R | R/R | A/A |
| destructuring-rest-head                                                  | head.groovy                  | 6.0            | 6.0           | R/R | R/R | R/R | R/R | R/R | A/A |
| destructuring-rest-tail                                                  | tail.groovy                  | 6.0            | 6.0           | R/R | R/R | R/R | R/R | R/R | A/A |
| do-while                                                                 | loop.groovy                  | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| elvis-assignment                                                         | assign.groovy                | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| for-await                                                                | loop.groovy                  | 6.0            | 6.0           | R/R | R/R | R/R | R/R | R/R | A/A |
| for-classic-comma                                                        | two-variables.groovy         | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| for-loop-index                                                           | index-variable.groovy        | 5.0            | 5.0           | R/R | R/R | R/R | R/R | A/A | A/A |
| for-multi-assignment                                                     | init.groovy                  | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| gstring                                                                  | interpolation.groovy †       | none           | none          | A/A | A/A | A/A | A/A | A/A | A/A |
| identity-comparison                                                      | identical.groovy             | 3.0            | 3.0           | A/R | A/R | A/A | A/A | A/A | A/A |
| identity-comparison                                                      | not-identical.groovy         | 3.0            | 3.0           | A/R | A/R | A/A | A/A | A/A | A/A |
| implication-operator                                                     | operator.groovy              | 5.0            | 5.0           | R/R | R/R | R/R | R/R | A/A | A/A |
| import-module                                                            | sql.groovy                   | 6.0            | 6.0           | R/R | R/R | R/R | R/R | R/R | A/A |
| inner-class-new                                                          | outer-new.groovy †           | none           | 3.0           | A/A | A/A | A/A | A/A | A/A | A/A |
| instanceof-pattern                                                       | variable.groovy              | 5.0            | 5.0           | R/R | R/R | R/R | R/R | A/A | A/A |
| interface-default-method                                                 | default.groovy               | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| interface-private-method                                                 | private-static.groovy        | 5.0            | 5.0           | R/R | R/R | R/R | R/R | A/A | A/A |
| intersection-cast-lambda                                                 | runnable-serializable.groovy | 3.0            | 6.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| lambda                                                                   | block-body.groovy            | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| lambda                                                                   | expression-body.groovy       | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| method-reference                                                         | constructor.groovy           | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| method-reference                                                         | unbound.groovy               | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| nested-code-block                                                        | in-method.groovy             | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| newline-before-brace                                                     | if-brace.groovy †            | none           | none          | A/A | A/A | A/A | A/A | A/A | A/A |
| newline-leading-dot                                                      | method-chain.groovy †        | none           | none          | A/A | A/A | A/A | A/A | A/A | A/A |
| newline-leading-operator                                                 | unary-plus.groovy †          | none           | none          | A/A | A/A | A/A | A/A | A/A | A/A |
| newline-trailing-operator                                                | binary-plus.groovy †         | none           | none          | A/A | A/A | A/A | A/A | A/A | A/A |
| non-sealed                                                               | keyword.groovy               | 4.0            | 4.0           | R/R | R/R | R/R | A/A | A/A | A/A |
| not-in                                                                   | negated-in.groovy            | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| not-instanceof                                                           | negated-instanceof.groovy    | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| permits                                                                  | clause.groovy                | 4.0            | 4.0           | R/R | R/R | R/R | A/A | A/A | A/A |
| range-exclusive-left                                                     | left-open.groovy             | 4.0            | 4.0           | R/R | R/R | R/R | A/A | A/A | A/A |
| record                                                                   | point.groovy                 | 3.0            | 4.0           | A/R | A/R | A/A | A/A | A/A | A/A |
| safe-index                                                               | list.groovy                  | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| sealed                                                                   | keyword.groovy               | 4.0            | 4.0           | R/R | R/R | R/R | A/A | A/A | A/A |
| switch-arrow                                                             | statement.groovy             | 4.0            | 4.0           | R/R | R/R | R/R | A/A | A/A | A/A |
| switch-expression                                                        | assigned.groovy              | 4.0            | 4.0           | R/R | R/R | R/R | A/A | A/A | A/A |
| try-with-resources                                                       | declared.groovy              | 3.0            | 3.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| underscore-placeholder                                                   | lambda.groovy                | 5.0            | 5.0           | R/R | R/R | R/R | R/R | A/A | A/A |
| underscore-placeholder                                                   | multi-assignment.groovy      | 5.0            | 5.0           | R/R | R/R | A/R | A/R | A/A | A/A |
| val-declaration                                                          | local.groovy                 | 6.0            | 6.0           | A/A | A/A | A/R | A/R | A/R | A/A |
| val-declaration                                                          | typed.groovy                 | 3.0            | 6.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| var-declaration                                                          | local.groovy †               | none           | 3.0           | A/A | A/A | A/A | A/A | A/A | A/A |
| var-multi-assignment                                                     | pair.groovy                  | 3.0            | 5.0           | R/R | R/R | A/A | A/A | A/A | A/A |
| yield-return                                                             | generator.groovy             | 6.0            | 6.0           | R/R | R/R | R/R | R/R | R/R | A/A |
| Where parse and compile disagree (each recorded in that case's `notes`): |                              |                |               |     |     |     |     |     |     |

- `identity-comparison`: 2.4 and 2.5 parse `===` and `!==` and fail in class generation.
- `record`: 2.4 and 2.5 parse it as a method declaration and fail compiling it; 3.0 compiles it as a method.
- `val-declaration/local`: 3.0 to 5.0 parse `val name = ...` and fail with `unable to resolve class val`.
- `underscore-placeholder/multi-assignment`: 3.0 and 4.0 parse `var (_, y, _)` and fail on the duplicate `_` variable.
