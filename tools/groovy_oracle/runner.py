# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Runs probe.groovy on one pinned Groovy jar in its own JVM and parses the verdict lines."""

from __future__ import annotations

import json
import os
import subprocess
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from pathlib import Path

from tools.groovy_oracle import jsonish
from tools.groovy_oracle.corpus import CorpusError, Observation

PROBE = Path(__file__).with_name("probe.groovy")
MAX_HEAP = "-Xmx512m"
TIMEOUT_SECONDS = 300
VERDICT_PREFIX = "@@ORACLE "
ENV_PREFIX = "@@ENV "


class RunError(Exception):
    """The JVM failed, or its output does not match what was asked."""


@dataclass(frozen=True)
class LineRun:
    groovy_version: str
    java_version: str
    java: str
    observations: dict[str, Observation]  # source path -> observation


def resolve_java(
    line: str, overrides: Mapping[str, str], environ: Mapping[str, str]
) -> str:
    """Pick the java executable: --java LINE=PATH, GROOVY_ORACLE_JAVA_<MAJOR>_<MINOR>, GROOVY_ORACLE_JAVA, JAVA_HOME, PATH."""
    if line in overrides:
        return overrides[line]
    specific = environ.get("GROOVY_ORACLE_JAVA_" + line.replace(".", "_"))
    if specific:
        return specific
    general = environ.get("GROOVY_ORACLE_JAVA")
    if general:
        return general
    home = environ.get("JAVA_HOME")
    if home:
        return str(Path(home) / "bin" / "java")
    return "java"


def parse_probe_output(
    stdout: str, sources: Sequence[Path]
) -> tuple[str, str, dict[str, Observation]]:
    """Map stdout lines to (groovy version, java version, observations by source path), in source order."""
    java_version = groovy_version = ""
    verdicts: list[Observation] = []
    for raw in stdout.splitlines():
        if raw.startswith(ENV_PREFIX):
            parts = raw[len(ENV_PREFIX) :].split(" ", 1)
            if len(parts) != 2:
                raise RunError(f"malformed environment line: {raw!r}")
            groovy_version, java_version = parts
        elif raw.startswith(VERDICT_PREFIX):
            try:
                verdicts.append(
                    Observation.from_json(jsonish.loads(raw[len(VERDICT_PREFIX) :]))
                )
            except (json.JSONDecodeError, CorpusError) as error:
                raise RunError(f"malformed verdict line: {raw!r}") from error
    if not groovy_version:
        raise RunError("probe did not report its Groovy version")
    if len(verdicts) != len(sources):
        raise RunError(
            f"probe returned {len(verdicts)} verdicts for {len(sources)} sources"
        )
    return (
        groovy_version,
        java_version,
        {str(path): verdict for path, verdict in zip(sources, verdicts, strict=True)},
    )


def run_line(jar: Path, java: str, sources: Sequence[Path]) -> LineRun:
    """One JVM per release line, parse-only; no CompilationUnit is created by the probe."""
    command = [
        java,
        MAX_HEAP,
        "-cp",
        str(jar),
        "groovy.ui.GroovyMain",
        str(PROBE),
        *map(str, sources),
    ]
    environment = {
        k: v
        for k, v in os.environ.items()
        if k not in {"JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS"}
    }
    try:
        completed = subprocess.run(
            command,
            capture_output=True,
            text=True,
            timeout=TIMEOUT_SECONDS,
            check=False,
            env=environment,
        )
    except (OSError, subprocess.TimeoutExpired) as error:
        raise RunError(f"could not run {java}: {error}") from error
    if completed.returncode != 0:
        raise RunError(
            f"{java} exited {completed.returncode}: {completed.stderr.strip()[-2000:]}"
        )
    groovy_version, java_version, observations = parse_probe_output(
        completed.stdout, sources
    )
    return LineRun(groovy_version, java_version, java, observations)
