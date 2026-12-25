# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
"""Scheduled source-only qualification of a pinned Project Piper workspace."""

from __future__ import annotations

import argparse
import contextlib
import hashlib
import json
import os
import re
import resource
import signal
import statistics
import subprocess
import sys
import tempfile
import time
from pathlib import Path

from tools.perf.startup_stats import (
    JsonObject,
    JsonValue,
    RunConfig,
    RunEnded,
    Session,
    stop_process,
)

PIPER_COMMIT = "03f64d0d14d158d60fc91514840001834b63f8a4"
PIPER_REPO = "https://github.com/SAP/jenkins-library.git"
GROOVY_FILE_COUNT = 414
JENKINSFILE = "documentation/docs/samples/cloud-cf-helloworld-nodejs/Jenkinsfile"
SPARSE_PATHS = (
    "/vars/",
    "/src/",
    "/resources/",
    "/test/groovy/",
    "/pom.xml",
    "/LICENSE",
    f"/{JENKINSFILE}",
)
CORPUS_LIMIT_KIB = 2 * 1024 * 1024
# The measured checkout is below 5 MiB. Stop growth far below the 2 GiB ceiling,
# and cap each child-created file while Git is fetching/materializing objects.
ACQUISITION_GUARD_KIB = 128 * 1024
GIT_FILE_LIMIT = ACQUISITION_GUARD_KIB * 1024
# Not `sh -c 'ulimit -f'`: its block size differs between shells.
_CAP_AND_EXEC = (
    "import os, resource, sys; limit = int(sys.argv[1]); "
    "resource.setrlimit(resource.RLIMIT_FSIZE, (limit, limit)); "
    "os.execvp(sys.argv[2], sys.argv[2:])"
)
STARTUP_MS = 120_000
REQUEST_MS = 25_000
SOURCE_ANCHORS = (
    ("vars/pipelineExecute.groovy", 37, "call"),
    ("src/com/sap/piper/ConfigurationHelper.groovy", 4, "ConfigurationHelper"),
    (
        "test/groovy/SetupCommonPipelineEnvironmentTest.groovy",
        25,
        "SetupCommonPipelineEnvironmentTest",
    ),
    ("vars/dockerExecuteOnKubernetes.groovy", 238, "call"),
)


def file_capped(limit_bytes: int, command: list[str]) -> list[str]:
    """Wrap ``command`` so that no file it or its children write exceeds ``limit_bytes``."""
    return [sys.executable, "-I", "-c", _CAP_AND_EXEC, str(limit_bytes), *command]


def public_message(error: BaseException) -> str:
    """The failure reason for the public report and log, without local paths."""
    if isinstance(error, subprocess.SubprocessError):
        # Its text repeats the command line, including private temporary paths.
        return type(error).__name__
    reason = (error.strerror if isinstance(error, OSError) else None) or str(error)
    reason = re.sub(r"(?:file:)?/[^\s'\"]+", "<path>", reason)
    return f"{type(error).__name__}: {reason[:300]}"


def acquire(workspace: Path) -> int:
    """Fetch the fixed commit as a shallow partial clone, materializing only selected paths."""
    env = {
        **{
            key: value
            for key, value in os.environ.items()
            if not key.startswith("GIT_")
        },
        "GIT_CONFIG_GLOBAL": os.devnull,
        "GIT_CONFIG_NOSYSTEM": "1",
        "GIT_LFS_SKIP_SMUDGE": "1",
    }

    def size() -> int:
        result = subprocess.check_output(
            ["du", "-sk", str(workspace)], text=True, timeout=10
        )
        kib = int(result.split()[0])
        if kib >= ACQUISITION_GUARD_KIB:
            raise ValueError("Piper acquisition exceeded its 128 MiB growth guard")
        return kib

    def git(*args: str) -> str:
        deadline = time.monotonic() + (120 if args[0] in {"fetch", "checkout"} else 10)
        with subprocess.Popen(
            file_capped(
                GIT_FILE_LIMIT, ["git", "-c", "core.hooksPath=" + os.devnull, *args]
            ),
            cwd=workspace,
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            text=True,
            start_new_session=True,
        ) as child:
            try:
                while True:
                    try:
                        output, _ = child.communicate(timeout=0.25)
                    except subprocess.TimeoutExpired:
                        _ = size()
                        if time.monotonic() >= deadline:
                            raise TimeoutError("Piper Git operation timed out")
                    else:
                        _ = size()
                        if child.returncode:
                            raise ValueError(f"Piper Git {args[0]} failed")
                        return output.strip()
            except BaseException:
                if child.poll() is None:
                    with contextlib.suppress(ProcessLookupError):
                        os.killpg(child.pid, signal.SIGKILL)
                _ = child.communicate()
                raise

    _ = git("init", "--template=")
    _ = git("remote", "add", "origin", PIPER_REPO)
    _ = git("sparse-checkout", "set", "--no-cone", *SPARSE_PATHS)
    _ = git(
        "fetch", "--depth=1", "--filter=blob:none", "--no-tags", "origin", PIPER_COMMIT
    )
    _ = size()
    _ = git("checkout", "--detach", PIPER_COMMIT)
    if git("rev-parse", "HEAD") != PIPER_COMMIT:
        raise ValueError("Unexpected Piper HEAD")
    return size()


def obj(value: JsonValue) -> JsonObject:
    if not isinstance(value, dict):
        raise TypeError("Expected an object")
    return value


def integer(value: JsonValue) -> int:
    if not isinstance(value, int) or isinstance(value, bool) or value < 0:
        raise ValueError("Expected a nonnegative integer")
    return value


def units(text: str) -> int:
    return len(text.encode("utf-16-le")) // 2


def character_index(line: str, column: int) -> int:
    """Reject columns between the two UTF-16 units of an astral character."""
    offset = 0
    for index, char in enumerate(line):
        if offset == column:
            return index
        offset += units(char)
    if offset == column:
        return len(line)
    raise ValueError("Range is outside source or splits a UTF-16 surrogate pair")


def position(lines: list[str], value: JsonValue) -> tuple[int, int]:
    point = obj(value)
    row, column = integer(point.get("line")), integer(point.get("character"))
    if row >= len(lines):
        raise ValueError("Range line is outside source")
    _ = character_index(lines[row], column)
    return row, column


def span(lines: list[str], value: JsonValue) -> tuple[tuple[int, int], tuple[int, int]]:
    bounds = obj(value)
    start, end = (
        position(lines, bounds.get("start")),
        position(lines, bounds.get("end")),
    )
    if start > end:
        raise ValueError("Reversed range")
    return start, end


def anchor_column(lines: list[str], line: int, name: str) -> int:
    """UTF-16 column of ``name`` on the 1-based ``line``; ValueError when the pinned anchor moved."""
    if not 0 < line <= len(lines) or name not in lines[line - 1]:
        raise ValueError(f"Pinned anchor has moved: {name} at line {line}")
    return units(lines[line - 1].split(name, 1)[0])


def validate_symbols(
    lines: list[str], value: JsonValue, anchor: tuple[int, int], name: str
) -> int:
    """Validate all nested ranges and require one reviewed, exact selection range."""
    matched = False
    count = 0

    def visit(
        symbols: JsonValue,
        parent: tuple[tuple[int, int], tuple[int, int]] | None = None,
    ) -> None:
        nonlocal matched, count
        if not isinstance(symbols, list):
            raise TypeError("Expected document symbols")
        for item in symbols:
            symbol = obj(item)
            bounds = span(lines, symbol.get("range"))
            selection = span(lines, symbol.get("selectionRange"))
            if not bounds[0] <= selection[0] <= selection[1] <= bounds[1]:
                raise ValueError("Symbol selection is outside its range")
            if parent and not parent[0] <= bounds[0] <= bounds[1] <= parent[1]:
                raise ValueError("Child symbol is outside its parent")
            if selection == (anchor, (anchor[0], anchor[1] + units(name))):
                matched = True
            count += 1
            if "children" in symbol:
                visit(symbol["children"], bounds)

    visit(value)
    if not matched:
        raise ValueError(f"Missing exact selection range for {name}")
    return count


def validate_tokens(
    lines: list[str], value: JsonValue, anchor: tuple[int, int, int] | None = None
) -> int:
    """Check decoded single-line tokens for order, overlap and UTF-16 source bounds."""
    raw = obj(value).get("data")
    if not isinstance(raw, list) or not raw or len(raw) % 5:
        raise ValueError("Expected nonempty semantic tokens in five-integer tuples")
    row = column = prior_end = 0
    matched = anchor is None
    for offset in range(0, len(raw), 5):
        delta_line, delta_column, length, _, _ = [
            integer(item) for item in raw[offset : offset + 5]
        ]
        row += delta_line
        column = delta_column if delta_line else column + delta_column
        if not length or (not delta_line and column < prior_end):
            raise ValueError(
                f"Empty or overlapping semantic token at {row + 1}:{column}"
            )
        _ = position(lines, {"line": row, "character": column})
        _ = position(lines, {"line": row, "character": column + length})
        prior_end = column + length
        matched = matched or (row, column, length) == anchor
    if not matched:
        raise ValueError("Semantic tokens omit the exact reviewed node anchor")
    return len(raw) // 5


def validate_definition(value: JsonValue, target: Path, name: str, line: int) -> None:
    """Require a cross-file method definition on the reviewed identifier."""
    locations = value if isinstance(value, list) else [value]
    lines = target.read_text(encoding="utf-8").split("\n")
    column = anchor_column(lines, line, name)
    expected = ((line - 1, column), (line - 1, column + units(name)))
    for item in locations:
        location = obj(item)
        if location.get("uri", location.get("targetUri")) != target.as_uri():
            continue
        bounds = span(
            lines, location.get("range", location.get("targetSelectionRange"))
        )
        if bounds == expected:
            return
    raise ValueError(f"No definition at {target.name}:{line} {name}")


def open_document(
    session: Session, workspace: Path, path: str
) -> tuple[JsonObject, list[str]]:
    source = (workspace / path).read_text(encoding="utf-8")
    uri = (workspace / path).as_uri()
    session.notify(
        "textDocument/didOpen",
        {
            "textDocument": {
                "uri": uri,
                "languageId": "groovy",
                "version": 1,
                "text": source,
            }
        },
    )
    return {"uri": uri}, source.split("\n")


def request(
    session: Session, method: str, params: JsonObject, rows: list[JsonValue], path: str
) -> JsonValue:
    started = time.monotonic()
    row: JsonObject = {"method": method, "path": path}
    rows.append(row)
    request_id: int | None = None
    try:
        request_id = session.request(method, params)
        response = session.await_response(request_id, started + REQUEST_MS / 1000)
        row["ms"] = round((response.at - started) * 1000)
        row["responseReceived"] = True
        if "error" in response.message or "result" not in response.message:
            raise ValueError("LSP error response")
        if integer(row["ms"]) > REQUEST_MS:
            raise ValueError("Request exceeded latency budget")
        row["status"] = "response"
        return response.message["result"]
    except RunEnded as error:
        row["status"] = error.outcome
        row["ms"] = round((time.monotonic() - started) * 1000)
        if error.outcome == "timeout" and request_id is not None:
            with contextlib.suppress(RunEnded):
                session.notify("$/cancelRequest", {"id": request_id})
        raise
    except ValueError:
        row["status"] = "failed"
        row["ms"] = round((time.monotonic() - started) * 1000)
        raise


def session_probe(
    jar: Path, workspace: Path, home: Path, mode: str, expected_commit: str
) -> JsonObject:
    env = {
        k: v
        for k, v in os.environ.items()
        if k
        not in {"JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH"}
    }
    command = (
        "java",
        "-Xmx1g",
        f"-Duser.home={home}",
        "-jar",
        str(jar),
        "--trust-from-client",
    )
    # With --trust-from-client, denied authority stops the Maven import of Piper's pom.xml.
    options: JsonObject = {"authority": {"execution": "denied"}}
    if mode == "index-only-control":
        options["groovy.compilation.maxWorkspaceFiles"] = 1
    started = time.monotonic()
    process = subprocess.Popen(
        command,
        cwd=workspace,
        env=env,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        bufsize=0,
    )
    assert (
        process.stdin is not None
        and process.stdout is not None
        and process.stderr is not None
    )
    config = RunConfig(command, env, workspace, 1, STARTUP_MS / 1000, 1.0)
    session = Session(process, process.stdin, config, started)
    session.listen(process.stdout, process.stderr)
    rows: list[JsonValue] = []
    failures: list[JsonValue] = []
    report: JsonObject = {"mode": mode, "requests": rows, "failures": failures}
    try:
        capabilities: JsonObject = {
            "general": {"positionEncodings": ["utf-16"]},
            "workspace": {"configuration": True},
            "textDocument": {
                "documentSymbol": {"hierarchicalDocumentSymbolSupport": True}
            },
        }
        report["initializeMs"] = session.initialize(
            started + REQUEST_MS / 1000, options, capabilities
        )
        if integer(report["initializeMs"]) > REQUEST_MS:
            failures.append("Initialize exceeded latency budget")
        source_path = "vars/pipelineExecute.groovy"
        document, lines = open_document(session, workspace, source_path)
        # Cold user interaction, immediately after initialize, on the same call as #2961.
        column = anchor_column(lines, 45, "newInstance")
        try:
            result = request(
                session,
                "textDocument/hover",
                {
                    "textDocument": document,
                    "position": {"line": 44, "character": column},
                },
                rows,
                source_path,
            )
            hover = obj(result)
            if not hover.get("contents"):
                raise ValueError("Cold hover returned no content")
            if "range" in hover:
                _ = span(lines, hover["range"])
            obj(rows[-1])["status"] = "valid"
        except (RunEnded, TypeError, ValueError) as error:
            failures.append(f"Cold hover: {error}")
            if obj(rows[-1]).get("status") == "response":
                obj(rows[-1])["status"] = "invalid"
        stats, settled_ms = session.wait_settled(started + STARTUP_MS / 1000)
        report["settledMs"], report["serverStats"] = settled_ms, stats
        if settled_ms > STARTUP_MS:
            failures.append("Startup exceeded latency budget")
        build = obj(stats.get("build"))
        if build.get("commit") != expected_commit or build.get("dirty") is not False:
            raise ValueError(
                "Server stamp disagrees with the expected clean gvy commit"
            )
        phases = obj(stats.get("startup")).get("phases")
        if not isinstance(phases, list):
            raise TypeError("Startup phases unavailable")
        if not any(
            isinstance(phase, dict)
            and phase.get("name") == "workspace.index"
            and phase.get("status") == "completed"
            for phase in phases
        ):
            raise ValueError("Workspace did not finish indexing")
        if any(
            isinstance(phase, dict) and phase.get("status") in ("failed", "cancelled")
            for phase in phases
        ):
            failures.append("At least one startup phase failed or was cancelled")
        if mode == "index-only-control" and not any(
            isinstance(phase, dict)
            and phase.get("name") == "workspace.compile"
            and phase.get("status") == "skipped"
            for phase in phases
        ):
            failures.append("Control did not skip eager compilation")
        try:
            result = request(
                session,
                "textDocument/definition",
                {
                    "textDocument": document,
                    "position": {"line": 44, "character": column},
                },
                rows,
                source_path,
            )
            validate_definition(
                result,
                workspace / "src/com/sap/piper/ConfigurationHelper.groovy",
                "newInstance",
                8,
            )
            obj(rows[-1])["status"] = "valid"
        except (RunEnded, TypeError, ValueError) as error:
            failures.append(f"Cross-file definition: {error}")
            if obj(rows[-1]).get("status") == "response":
                obj(rows[-1])["status"] = "invalid"
            if isinstance(error, RunEnded) and error.outcome != "timeout":
                raise
        for path, line, name in SOURCE_ANCHORS:
            if path != source_path:
                document, lines = open_document(session, workspace, path)
            anchor = (line - 1, anchor_column(lines, line, name))
            for method in (
                "textDocument/documentSymbol",
                "textDocument/semanticTokens/full",
            ):
                try:
                    result = request(
                        session, method, {"textDocument": document}, rows, path
                    )
                    if method == "textDocument/documentSymbol":
                        count = validate_symbols(lines, result, anchor, name)
                    else:
                        expected_node = (38, 4, 4) if path == source_path else None
                        count = validate_tokens(lines, result, expected_node)
                    obj(rows[-1])["count"] = count
                    obj(rows[-1])["status"] = "valid"
                except (RunEnded, TypeError, ValueError) as error:
                    failures.append(f"{path} {method}: {error}")
                    if obj(rows[-1]).get("status") == "response":
                        obj(rows[-1])["status"] = "invalid"
                    if isinstance(error, RunEnded) and error.outcome != "timeout":
                        raise
        document, lines = open_document(session, workspace, JENKINSFILE)
        result = request(
            session,
            "textDocument/semanticTokens/full",
            {"textDocument": document},
            rows,
            JENKINSFILE,
        )
        try:
            obj(rows[-1])["count"] = validate_tokens(lines, result)
            obj(rows[-1])["status"] = "valid"
        except (TypeError, ValueError):
            obj(rows[-1])["status"] = "invalid"
            raise
    except (RunEnded, TypeError, ValueError) as error:
        failures.append(str(error))
        if session.last_stats is not None:
            report["lastServerStats"] = session.last_stats
    finally:
        asked_to_exit = session.request_shutdown()
        report["shutdown"] = stop_process(process, asked_to_exit)
        process.stdin.close()
        report["exitCode"] = process.returncode
        if report["shutdown"] != "clean" or process.returncode != 0:
            failures.append("Server did not exit cleanly")
        # As in run_once (#3108): a framing fault can follow the last awaited response.
        if session.finish_reading():
            failures.append("Server output broke LSP framing")
    timings: JsonObject = {}
    for method in sorted({str(obj(row)["method"]) for row in rows}):
        attempts = [obj(row) for row in rows if obj(row)["method"] == method]
        samples = sorted(
            integer(row["ms"])
            for row in attempts
            if row.get("responseReceived") is True
        )
        timings[method] = {
            "attempts": len(attempts),
            "responses": len(samples),
            "timeouts": sum(row.get("status") == "timeout" for row in attempts),
            "responseP50Ms": statistics.median(samples) if samples else None,
            "responseP95Ms": samples[(95 * len(samples) + 99) // 100 - 1]
            if samples
            else None,
        }
    report["latency"] = timings
    return report


class Arguments(argparse.Namespace):
    def __init__(self) -> None:
        super().__init__()
        self.jar: Path = Path()
        self.gvy_commit: str = ""
        self.output: Path = Path()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    _ = parser.add_argument("--jar", required=True, type=Path)
    _ = parser.add_argument("--gvy-commit", required=True)
    _ = parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args(namespace=Arguments())
    report: JsonObject = {
        "piperCommit": PIPER_COMMIT,
        "gvyCommit": args.gvy_commit,
        "startupBudgetMs": STARTUP_MS,
        "requestBudgetMs": REQUEST_MS,
    }
    sessions: list[JsonValue] = []
    report["sessions"] = sessions
    report["status"] = "incomplete"
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("x", encoding="utf-8") as output:
        json.dump(report, output, indent=2)

    def checkpoint() -> None:
        # The initially exclusive output belongs to this run. Atomic replacement
        # keeps the last complete report readable if the process receives a signal.
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", dir=args.output.parent, delete=False
        ) as pending:
            pending_path = Path(pending.name)
            try:
                json.dump(report, pending, indent=2)
                pending.close()
                _ = pending_path.replace(args.output)
            finally:
                pending_path.unlink(missing_ok=True)

    try:
        jar = args.jar.resolve(strict=True)
        with jar.open("rb") as stream:
            report["jarSha256"] = hashlib.file_digest(stream, "sha256").hexdigest()
        with tempfile.TemporaryDirectory(prefix="gvy-piper-") as temporary:
            scratch = Path(temporary).resolve()
            workspace = scratch / "piper"
            workspace.mkdir()
            report["checkoutKiB"] = acquire(workspace)
            if integer(report["checkoutKiB"]) >= CORPUS_LIMIT_KIB:
                raise ValueError("Piper checkout exceeds the 2 GiB limit")
            report["groovyFiles"] = sum(1 for _ in workspace.rglob("*.groovy"))
            if report["groovyFiles"] != GROOVY_FILE_COUNT:
                raise ValueError("Incomplete pinned Piper corpus")
            checkpoint()
            for mode in ("default", "index-only-control"):
                home = scratch / mode
                home.mkdir()
                sessions.append(
                    session_probe(jar, workspace, home, mode, args.gvy_commit)
                )
                checkpoint()
    except (OSError, subprocess.SubprocessError, TypeError, ValueError) as error:
        report["failure"] = public_message(error)
        print(report["failure"], file=sys.stderr)
    rss = resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss
    report["childrenMaxRssKiB"] = rss // 1024 if sys.platform == "darwin" else rss
    failed = (
        "failure" in report
        or len(sessions) != 2
        or any(obj(session)["failures"] for session in sessions)
    )
    report["status"] = "failed" if failed else "passed"
    for session in sessions:
        failures = obj(session)["failures"]
        assert isinstance(failures, list)
        for failure in failures:
            print(f"{obj(session)['mode']}: {failure}", file=sys.stderr)
    checkpoint()
    return int(failed)


if __name__ == "__main__":
    raise SystemExit(main())
