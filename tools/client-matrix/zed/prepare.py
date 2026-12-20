# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
"""Prepare a Zed GUI run without building anything or opening a window."""

from __future__ import annotations

import hashlib
import json
import re
import shutil
import subprocess
import sys
from collections.abc import Generator
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import TypeGuard, cast


@dataclass(frozen=True)
class Position:
    line: int
    character: int


@dataclass(frozen=True)
class Project:
    id: str
    file: str
    cursor: Position
    source: bytes
    renamed: bytes


def is_mapping(value: object) -> TypeGuard[dict[str, object]]:
    # JSON object keys are strings.
    return isinstance(value, dict)


def is_array(value: object) -> TypeGuard[list[object]]:
    return isinstance(value, list)


def mapping(value: object) -> dict[str, object]:
    if not is_mapping(value):
        raise ValueError("expected JSON object")
    return value


def array(value: object) -> list[object]:
    if not is_array(value) or not value:
        raise ValueError("expected nonempty JSON array")
    return value


def string(value: object) -> str:
    if not isinstance(value, str) or not value:
        raise ValueError("expected nonempty string")
    return value


def parse_position(value: object) -> Position:
    line = mapping(value)["line"]
    character = mapping(value)["character"]
    if type(line) is not int or type(character) is not int or line < 0 or character < 0:
        raise ValueError("expected nonnegative integer position")
    return Position(line, character)


def digest(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def non_whitespace_digest(data: bytes) -> str:
    # The three fixed samples use ASCII whitespace, like Lua %s in Neovim.
    return digest(data.translate(None, b" \t\r\n\v\f"))


def file_digest(path: Path) -> str:
    with path.open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def write_json(path: Path, data: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    _ = path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")


def symbol_offset(lines: list[str], position: Position, symbol: str) -> int:
    """Validate the UTF-16 position and return its offset in a Python string."""
    if position.line >= len(lines):
        raise ValueError(f"line outside source: {position}")
    line = lines[position.line].encode("utf-16-le")
    start = 2 * position.character
    if line[start : start + len(symbol.encode("utf-16-le"))] != symbol.encode(
        "utf-16-le"
    ):
        raise ValueError(f"symbol {symbol!r} missing at {position}")
    prefix = line[:start].decode("utf-16-le")
    return sum(len(previous) + 1 for previous in lines[: position.line]) + len(prefix)


def parse_projects(scenario: dict[str, object], workspace: Path) -> list[Project]:
    if scenario.get("version") != 1:
        raise ValueError("expected scenario version 1")
    projects: list[Project] = []
    ids: set[str] = set()
    for item in array(scenario["projects"]):
        value = mapping(item)
        id_ = string(value["id"])
        file = string(value["file"])
        if not re.fullmatch(r"[a-zA-Z0-9_-]+", id_) or id_ in ids:
            raise ValueError(f"invalid or repeated project id {id_!r}")
        ids.add(id_)
        if Path(file).name != file or not file.endswith(".groovy"):
            raise ValueError("expected one Groovy source file per project")

        source = (workspace / id_ / file).read_bytes()
        text = source.decode("utf-8")
        lines = text.split("\n")
        symbol = string(value["symbol"])
        new_name = string(value["newName"])
        cursor = parse_position(value["position"])
        declaration = parse_position(value["declaration"])
        occurrences = [
            parse_position(position) for position in array(value["occurrences"])
        ]
        symbol_units = len(symbol.encode("utf-16-le")) // 2
        _ = symbol_offset(lines, declaration, symbol)
        offsets = [symbol_offset(lines, position, symbol) for position in occurrences]
        if len(set(offsets)) != len(offsets):
            raise ValueError(f"{id_}: repeated occurrence")
        if not any(
            occurrence.line == cursor.line
            and occurrence.character
            <= cursor.character
            < occurrence.character + symbol_units
            for occurrence in occurrences
        ):
            raise ValueError(f"{id_}: cursor must be inside an expected symbol")
        renamed = text
        for offset in sorted(offsets, reverse=True):
            renamed = renamed[:offset] + new_name + renamed[offset + len(symbol) :]
        projects.append(Project(id_, file, cursor, source, renamed.encode("utf-8")))
    return projects


def check_java(java: Path) -> str:
    if not java.is_absolute():
        raise ValueError("JAVA must be an absolute executable path")
    process = subprocess.run(
        [java, "-Xmx64m", "-version"],
        capture_output=True,
        text=True,
        timeout=10,
        check=True,
    )
    version = (process.stdout + process.stderr).strip()
    major = re.search(r'version "(\d+)', version)
    if not major or int(major.group(1)) < 17:
        raise ValueError(f"Java 17 or newer required: {version}")
    return version


def project_settings(jar: Path, java: Path, java_home: Path) -> dict[str, object]:
    # The source-only workspace contains no executable build configuration.
    # This adapter cannot opt into gvy's trust protocol yet.
    return {
        "lsp": {
            "gvy": {
                "settings": {
                    "launch": {
                        "jar_path": str(jar),
                        "java_path": str(java),
                        "jvm_args": ["-Xmx1g", f"-Duser.home={java_home}"],
                    },
                    "server": {"groovy.server.maxNumberOfProblems": 100},
                },
            },
        },
        "languages": {
            "Groovy": {
                "language_servers": ["gvy"],
                "formatter": {"language_server": {"name": "gvy"}},
                "format_on_save": "off",
                "semantic_tokens": "full",
                "document_symbols": "on",
                "document_folding_ranges": "on",
            },
        },
    }


EXTENSION_FILES = ("extension.toml", "extension.wasm", "languages/groovy/config.toml")


@contextmanager
def owned_output(path: Path) -> Generator[None, None, None]:
    # mkdir itself rejects existing directories and symlinks. Do not clean up
    # unless this invocation actually created the output.
    path.mkdir(mode=0o700)
    try:
        yield
    except BaseException:
        shutil.rmtree(path)
        raise


def main(args: list[str]) -> int:
    if len(args) not in (7, 9):
        print(
            "usage: prepare.py SCENARIOS WORKSPACES JAR JAR_SHA COMMIT JAVA OUTPUT [EXTENSION_DIR WASM_SHA]",
            file=sys.stderr,
        )
        return 2
    scenario_file, workspace, jar, expected_jar_sha, commit, java, output = args[:7]
    extension = Path(args[7]).resolve() if len(args) == 9 else None
    output_path, jar_path, java_path = (
        Path(output).absolute(),
        Path(jar).resolve(),
        Path(java),
    )
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("supply the full gvy commit")
    jar_sha = file_digest(jar_path)
    if jar_sha != expected_jar_sha:
        raise ValueError("server JAR SHA-256 mismatch")
    java_version = check_java(java_path)
    scenario_bytes = Path(scenario_file).read_bytes()
    scenario = mapping(cast(object, json.loads(scenario_bytes)))
    projects = parse_projects(scenario, Path(workspace))
    checks = ["startup", *mapping(scenario["checks"])]
    extension_hashes = (
        {file: file_digest(extension / file) for file in EXTENSION_FILES}
        if extension
        else None
    )
    if extension_hashes and extension_hashes["extension.wasm"] != args[8]:
        raise ValueError("extension WASM SHA-256 mismatch")

    with owned_output(output_path):
        profile = output_path / "profile"
        java_home = output_path / "java-home"
        java_home.mkdir()
        write_json(
            profile / "config/settings.json",
            {
                "autosave": "off",
                "auto_update": False,
                "auto_install_extensions": {"html": False},
                "disable_ai": True,
                "show_edit_predictions": False,
                "telemetry": {"metrics": False, "diagnostics": False},
            },
        )
        if extension:
            destination = profile / "extensions/installed/groovy-gvy"
            for extension_file in EXTENSION_FILES:
                target = destination / extension_file
                target.parent.mkdir(parents=True, exist_ok=True)
                _ = shutil.copyfile(extension / extension_file, target)

        rows: list[dict[str, str]] = []
        launch_commands: dict[str, list[str]] = {}
        inputs: dict[str, dict[str, str]] = {}
        (output_path / "expected").mkdir()
        for project in projects:
            root = output_path / "projects" / project.id
            root.mkdir(parents=True)
            file = root / project.file
            _ = file.write_bytes(project.source)
            expected = Path("expected") / f"{project.id}-rename.groovy"
            _ = (output_path / expected).write_bytes(project.renamed)
            inputs[project.id] = {
                "file": project.file,
                "sha256": digest(project.source),
                "nonWhitespaceSha256": non_whitespace_digest(project.source),
                "expectedRename": str(expected),
                "expectedRenameSha256": digest(project.renamed),
            }
            write_json(
                root / ".zed/settings.json",
                project_settings(jar_path, java_path, java_home),
            )
            # Zed CLI positions are one-based; these shared scenario cursors are ASCII.
            location = (
                f"{file}:{project.cursor.line + 1}:{project.cursor.character + 1}"
            )
            launch_commands[project.id] = [
                "zed",
                "--foreground",
                "--user-data-dir",
                str(profile),
                "--new",
                str(root),
                location,
            ]
            for capability in checks:
                rows.append(
                    {
                        "project": project.id,
                        "capability": capability,
                        "status": "not-run" if extension else "blocked",
                        "detail": "Awaiting Zed GUI action and evidence."
                        if extension
                        else (
                            "No verified Zed extension WASM package supplied. No Zed GUI session launched."
                        ),
                    }
                )
        write_json(
            output_path / "results.json",
            {
                "client": "zed",
                "clientVersion": None,
                "commit": commit,
                "jarSha256": jar_sha,
                "javaVersion": java_version,
                "extensionHashes": extension_hashes,
                "scenarioSha256": digest(scenario_bytes),
                "inputs": inputs,
                "rows": rows,
            },
        )
        write_json(output_path / "launch.json", launch_commands)
        _ = (output_path / "scenarios.json").write_bytes(scenario_bytes)
    print(
        f"Prepared {len(projects)} source-only projects at {output_path}. No editor was launched."
    )
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv[1:]))
    except (KeyError, ValueError, OSError, subprocess.SubprocessError) as error:
        print(f"Zed preparation failed: {error}", file=sys.stderr)
        sys.exit(1)
