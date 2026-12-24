# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Groovy syntax oracle: fetch pinned jars, run the corpus on each, and check results against the commit."""

from __future__ import annotations

import argparse
import json
import os
import sys
from collections.abc import Callable, Sequence
from dataclasses import dataclass
from pathlib import Path

from tools.groovy_oracle import corpus, lock, runner

REPO = Path(__file__).resolve().parents[2]
LOCK_FILE = Path(__file__).with_name("lock.json")
SUITE_ROOT = REPO / "tests" / "corpus" / "groovy-syntax"
RUNS_FILE = "oracle-runs.json"


class Options(argparse.Namespace):
    """Typed view of the parsed command line."""

    suite: Path = SUITE_ROOT
    cache: Path = lock.cache_dir()
    command: str = ""
    bump: list[str] = []  # noqa: RUF012 - argparse replaces it per parse
    java: list[str] = []  # noqa: RUF012
    lines: list[str] | None = None
    write: bool = False


@dataclass(frozen=True)
class Observed:
    results: dict[str, corpus.Results]  # case id -> file -> line -> observation
    runs: dict[str, dict[str, str]]  # release line -> run facts


def _artifacts(lines: Sequence[str] | None) -> list[lock.Artifact]:
    artifacts = lock.parse_lock(LOCK_FILE.read_text(encoding="utf-8"))
    if lines is None:
        return artifacts
    unknown = sorted(set(lines) - {a.line for a in artifacts})
    if unknown:
        raise lock.LockError(f"unknown release lines {unknown}")
    return [a for a in artifacts if a.line in lines]


def _overrides(values: Sequence[str]) -> dict[str, str]:
    result: dict[str, str] = {}
    for value in values:
        line, separator, path = value.partition("=")
        if not separator or not path:
            raise ValueError(f"--java expects LINE=PATH, got {value!r}")
        result[line] = path
    return result


def observe(
    suite: corpus.Suite,
    artifacts: Sequence[lock.Artifact],
    cache: Path,
    overrides: dict[str, str],
) -> Observed:
    sources = [
        (case, f, case.directory / f.name) for case in suite.cases for f in case.files
    ]
    paths = [path for _, _, path in sources]
    results: dict[str, corpus.Results] = {
        case.id: {f.name: {} for f in case.files} for case in suite.cases
    }
    runs: dict[str, dict[str, str]] = {}
    for (
        artifact
    ) in artifacts:  # sequential on purpose: one JVM at a time on a shared machine
        jar = lock.jar_path(artifact, cache)
        if not jar.is_file():
            raise lock.LockError(
                f"{artifact.coordinate} is not cached; run `python -m tools.groovy_oracle fetch`"
            )
        lock.verify_jar(jar, artifact)
        java = runner.resolve_java(artifact.line, overrides, os.environ)
        outcome = runner.run_line(jar, java, paths)
        if outcome.groovy_version != artifact.version:
            raise runner.RunError(
                f"{artifact.coordinate}: jar reports Groovy {outcome.groovy_version}"
            )
        for case, source, path in sources:
            results[case.id][source.name][artifact.line] = outcome.observations[
                str(path)
            ]
        runs[artifact.line] = {
            "groovy": outcome.groovy_version,
            "jar_sha256": artifact.sha256,
            "jvm": outcome.java_version,
        }
        print(
            f"{artifact.line}: Groovy {outcome.groovy_version} on {outcome.java_version}",
            file=sys.stderr,
        )
    return Observed(results, runs)


def committed_oracle(case: corpus.Case) -> corpus.Results | None:
    path = case.directory / "oracle.json"
    return (
        corpus.parse_oracle(path.read_text(encoding="utf-8"))
        if path.is_file()
        else None
    )


def cmd_validate(args: Options) -> int:
    suite = corpus.load_suite(args.suite)
    lines = {a.line for a in _artifacts(None)}
    if lines != set(suite.lines):
        raise corpus.CorpusError(
            f"suite lines {list(suite.lines)} differ from lock lines {sorted(lines)}"
        )
    files = [f for c in suite.cases for f in c.files]
    covering = sum(f.discriminating for f in files)
    print(
        f"ok: {len(suite.cases)} cases, {len(files)} files ({covering} discriminating), lines {list(suite.lines)}"
    )
    return 0


def cmd_fetch(args: Options) -> int:
    for artifact in _artifacts(None):
        path = lock.fetch(artifact, args.cache)
        print(f"{artifact.coordinate} {artifact.sha256} {path}")
    return 0


def cmd_lock(args: Options) -> int:
    bumps = dict(item.split("=", 1) for item in args.bump)
    updated: list[lock.Artifact] = []
    for old in _artifacts(None):
        entry = lock.build_entry(
            old.line,
            old.group,
            old.artifact,
            bumps.get(old.line, old.version),
            args.cache,
        )
        if entry != old:
            print(f"changed: {old.coordinate} -> {entry.coordinate}", file=sys.stderr)
        updated.append(entry)
    _ = LOCK_FILE.write_text(lock.render_lock(updated), encoding="utf-8")
    print(f"wrote {LOCK_FILE}")
    return 0


def write_compiles_since(
    suite: corpus.Suite, results: dict[str, corpus.Results]
) -> int:
    """Rewrite `compiles_since` in each case.toml from the observations; returns how many files changed."""
    changed = 0
    for case in suite.cases:
        path = case.directory / "case.toml"
        text = path.read_text(encoding="utf-8")
        updated = text
        for source in case.files:
            derived = corpus.derive_compiles_since(
                suite.lines, results[case.id][source.name]
            )
            updated = corpus.set_compiles_since(updated, source.name, derived)
        if updated != text:
            _ = path.write_text(updated, encoding="utf-8")
            changed += 1
    return changed


def committed_all(suite: corpus.Suite) -> dict[str, corpus.Results]:
    return {case.id: committed_oracle(case) or {} for case in suite.cases}


def cmd_derive(args: Options) -> int:
    """Offline: derive `compiles_since` from the committed oracle.json; --write updates case.toml."""
    suite = corpus.load_suite(args.suite, bootstrap=args.write)
    committed = committed_all(suite)
    if args.write:
        changed = write_compiles_since(suite, committed)
        print(f"updated compiles_since in {changed} case.toml files")
        return 0
    problems = [
        p
        for case in suite.cases
        for p in corpus.check_compiles_since(case, committed[case.id], suite.lines)
    ]
    for problem in problems:
        print(f"compiles_since: {problem}", file=sys.stderr)
    print(
        "ok: compiles_since matches the committed oracle"
        if not problems
        else f"{len(problems)} problems"
    )
    return 1 if problems else 0


def cmd_run(args: Options) -> int:
    suite = corpus.load_suite(args.suite, bootstrap=args.write)
    if args.lines and args.write:
        raise ValueError("--write needs every release line; drop --lines")
    observed = observe(suite, _artifacts(args.lines), args.cache, _overrides(args.java))
    problems = [
        p
        for case in suite.cases
        for p in corpus.check_expectations(case, observed.results[case.id])
    ]
    if not args.lines and not args.write:
        problems += [
            p
            for case in suite.cases
            for p in corpus.check_compiles_since(
                case, observed.results[case.id], suite.lines
            )
        ]
    if args.write:
        for case in suite.cases:
            text = corpus.render_oracle(case, observed.results[case.id])
            _ = (case.directory / "oracle.json").write_text(text, encoding="utf-8")
        runs = {"schema": 1, "runs": observed.runs}
        print(
            f"updated compiles_since in {write_compiles_since(suite, observed.results)} case.toml files"
        )
        _ = (args.suite / RUNS_FILE).write_text(
            json.dumps(runs, indent=2, sort_keys=True) + "\n", encoding="utf-8"
        )
        print(f"wrote oracle.json for {len(suite.cases)} cases and {RUNS_FILE}")
    else:
        for case in suite.cases:
            print(corpus.render_oracle(case, observed.results[case.id]), end="")
    for problem in problems:
        print(f"expectation differs: {problem}", file=sys.stderr)
    return 1 if problems else 0


def cmd_check(args: Options) -> int:
    suite = corpus.load_suite(args.suite)
    artifacts = _artifacts(args.lines)
    observed = observe(suite, artifacts, args.cache, _overrides(args.java))
    wanted = {a.line for a in artifacts}
    problems: list[str] = []
    for case in suite.cases:
        committed = committed_oracle(case)
        if committed is not None:
            committed = {
                n: {k: v for k, v in per.items() if k in wanted}
                for n, per in committed.items()
            }
        fresh = observed.results[case.id]
        problems += corpus.diff_oracle(case, fresh, committed)
        problems += corpus.check_expectations(case, fresh, wanted)
        if not args.lines:
            problems += corpus.check_compiles_since(case, fresh, suite.lines)
    for problem in problems:
        print(f"drift: {problem}", file=sys.stderr)
    print(
        "ok: oracle matches the committed results"
        if not problems
        else f"{len(problems)} problems"
    )
    return 1 if problems else 0


def cmd_table(args: Options) -> int:
    suite = corpus.load_suite(args.suite)
    committed = {case.id: committed_oracle(case) or {} for case in suite.cases}
    print(corpus.render_table(suite, committed), end="")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="python -m tools.groovy_oracle", description=__doc__
    )
    _ = parser.add_argument(
        "--suite",
        type=Path,
        default=SUITE_ROOT,
        help="corpus root (default: tests/corpus/groovy-syntax)",
    )
    _ = parser.add_argument(
        "--cache",
        type=Path,
        default=lock.cache_dir(),
        help="jar cache outside the repository",
    )
    sub = parser.add_subparsers(dest="command", required=True)
    _ = sub.add_parser(
        "validate", help="offline: check case.toml, suite.toml and lock.json"
    )
    _ = sub.add_parser("fetch", help="download and SHA-256 verify the pinned jars")
    lock_parser = sub.add_parser(
        "lock", help="regenerate lock.json from Maven Central (use --bump LINE=VERSION)"
    )
    _ = lock_parser.add_argument(
        "--bump", action="append", default=[], metavar="LINE=VERSION"
    )
    for name, text in (
        ("run", "run every case on every jar"),
        ("check", "re-run and diff against oracle.json"),
    ):
        child = sub.add_parser(name, help=text)
        _ = child.add_argument(
            "--java",
            action="append",
            default=[],
            metavar="LINE=PATH",
            help="java executable for one line",
        )
        _ = child.add_argument(
            "--lines",
            action="append",
            default=None,
            metavar="LINE",
            help="restrict to a release line",
        )
        if name == "run":
            _ = child.add_argument(
                "--write",
                action="store_true",
                help="write oracle.json files and oracle-runs.json",
            )
    derive = sub.add_parser(
        "derive",
        help="offline: check (or --write) `compiles_since` against the committed oracle",
    )
    _ = derive.add_argument("--write", action="store_true", help="update case.toml")
    _ = sub.add_parser(
        "table", help="offline: print the committed feature x version matrix"
    )
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = build_parser().parse_args(argv, namespace=Options())
    commands: dict[str, Callable[[Options], int]] = {
        "validate": cmd_validate,
        "fetch": cmd_fetch,
        "lock": cmd_lock,
        "run": cmd_run,
        "check": cmd_check,
        "table": cmd_table,
        "derive": cmd_derive,
    }
    try:
        return commands[args.command](args)
    except (
        corpus.CorpusError,
        lock.LockError,
        runner.RunError,
        ValueError,
        OSError,
    ) as error:
        print(f"error: {error}", file=sys.stderr)
        return 2
