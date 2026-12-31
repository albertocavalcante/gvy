# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
"""Check REUSE compliance and gvy's first-party source header policy."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tomllib
from pathlib import Path

REQUIRED_LICENSE_PATHS = {"LICENSE", "LICENSES/Apache-2.0.txt", "editors/code/LICENSE", "editors/zed/LICENSE"}
# Resources include byte-sensitive fixtures and bundled data; their provenance is
# described by REUSE metadata. Imported code is audited separately there too.
EXCLUDED_PARTS = {"node_modules", ".venv"}
# These retain upstream/generated contents; adjacent or scoped metadata covers them.
METADATA_SOURCE_PATHS = {"gradlew", "third_party/jvm/BUCK", "editors/code/pnpm-lock.yaml"}
# Exact byte-sensitive source data, not a directory-wide header exemption.
# The fixture-owning PRs add exact REUSE.toml records with audited holders and
# licenses. REUSE coverage and tracked-file omission checks still apply.
BYTE_SENSITIVE_FIXTURE_PATHS: frozenset[str] = frozenset(
    {
        "tools/perf/bench/corpus/fixtures/upstream/groovy-cli-exception/CliBuilderException.groovy",
        "tools/perf/bench/corpus/fixtures/upstream/spock-blocking-variables/BlockingVariables.groovy",
        "tools/perf/bench/corpus/fixtures/upstream/groovy-grape-ivy/GrapeIvy.groovy",
        "tools/perf/bench/corpus/fixtures/upstream/groovy-benchmark-driver/bench.groovy",
        "tools/perf/bench/corpus/fixtures/upstream/ofbiz-filter-receipts/FilterOutReceipts.groovy",
        "tools/perf/bench/corpus/fixtures/upstream/spock-gradle-build/build.gradle",
        "tools/perf/bench/corpus/fixtures/upstream/geb-gradle-bootstrap/build.gradle",
        "tools/perf/bench/corpus/fixtures/upstream/pipeline-parallel-list/parallelFromList.groovy",
        "tools/perf/bench/corpus/fixtures/upstream/jenkins-docker-pipeline/Jenkinsfile",
        "tools/perf/bench/corpus/fixtures/upstream/spock-feature-methods/FeatureMethods.groovy",
        "tools/perf/bench/corpus/fixtures/upstream/geb-browser-spec/BrowserSpec.groovy",
        "tools/perf/bench/native-contract/fixtures/valid.groovy",
        "tools/perf/bench/native-contract/fixtures/malformed.groovy",
    }
)
# Editor test inputs retain original source positions; exact REUSE metadata is still required.
EDITOR_FIXTURE_PATHS: frozenset[str] = frozenset(
    {
        "editors/code/client/src/test/fixtures/CodeNarcRanges.groovy",
        "editors/code/client/src/test/fixtures/FoldingRanges.groovy",
        "editors/code/client/src/test/fixtures/Implementation.groovy",
        "editors/code/client/src/test/fixtures/ImportedAliases.groovy",
        "editors/code/client/src/test/fixtures/PrepareRename.groovy",
        "editors/code/client/src/test/fixtures/RenameDefaults.groovy",
        "editors/code/client/src/test/fixtures/RenameMemoized.groovy",
        "editors/code/client/src/test/fixtures/RenameParameter.groovy",
        "editors/code/client/src/test/fixtures/ScriptClassLiterals.groovy",
        "editors/code/client/src/test/fixtures/SelectionRanges.groovy",
        "editors/code/client/src/test/fixtures/SemanticTokens.groovy",
        "editors/code/client/src/test/fixtures/codenarc.groovy",
        "editors/zed/fixtures/basic/Greeter.groovy",
        "editors/zed/fixtures/basic/Main.groovy",
    }
)
SUFFIXES = {
    ".kt",
    ".kts",
    ".java",
    ".groovy",
    ".gradle",
    ".py",
    ".sh",
    ".bash",
    ".zsh",
    ".js",
    ".mjs",
    ".cjs",
    ".ts",
    ".mts",
    ".cts",
    ".tsx",
    ".jsx",
    ".rs",
    ".go",
    ".c",
    ".h",
    ".css",
    ".bzl",
    ".bazel",
    ".yml",
    ".yaml",
    ".toml",
    ".properties",
    ".proto",
    ".tf",
    ".hcl",
    ".gdsl",
    ".sky",
    ".bxl",
    ".graphql",
    ".pro",
}
NAMES = {
    "Dockerfile",
    "Makefile",
    "Jenkinsfile",
    "BUCK",
    "BUILD",
    "WORKSPACE",
    "MODULE.bazel",
    ".bazelrc",
    ".buckconfig",
    ".editorconfig",
    ".envrc",
    "gradlew",
}
TAG = re.compile(r"^SPDX-(FileCopyrightText|License-Identifier):\s*(.*?)\s*$")


# Admission bounds for parsing, after the current unbounded subprocess capture.
# REUSE 6.3.0 at 38f7f2b produced <=1,917,343 bytes, depth 5 and 3,003 files.
REPORT_BYTES = 8 * 1024 * 1024
REPORT_DEPTH = 32
REPORT_TOKENS = 524288
REPORT_FILES = 16384


def _json_envelope(text: str) -> tuple[int, int]:
    """Count strings (including keys), scalars and container starts before parsing."""
    depth = maximum = tokens = 0
    quoted = escaped = scalar = False
    for character in text:
        if quoted:
            if escaped:
                escaped = False
            elif character == "\\":
                escaped = True
            elif character == '"':
                quoted = False
            continue
        if character == '"':
            quoted = True
            scalar = False
            tokens += 1
        elif character in "{[":
            depth += 1
            maximum = max(maximum, depth)
            scalar = False
            tokens += 1
        elif character in "}]":
            depth -= 1
            scalar = False
            if depth < 0:
                raise ValueError("invalid report JSON")
        elif character in " \t\r\n,:":
            scalar = False
        elif not scalar:
            scalar = True
            tokens += 1
        if depth > REPORT_DEPTH:
            raise ValueError(f"report exceeds {REPORT_DEPTH}-container depth limit")
        if tokens > REPORT_TOKENS:
            raise ValueError(f"report exceeds {REPORT_TOKENS}-token limit")
    if quoted or depth != 0:
        raise ValueError("invalid report JSON")
    return tokens, maximum


def _load_report(data: bytes) -> object:
    if len(data) > REPORT_BYTES:
        raise ValueError(f"report exceeds {REPORT_BYTES}-byte limit")
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        raise ValueError("invalid report UTF-8") from None
    _json_envelope(text)
    try:
        return json.loads(text)
    except (ValueError, RecursionError):
        raise ValueError("invalid report JSON") from None


def maintained(path: Path, data: bytes) -> bool:
    """Classify original maintained source; REUSE still covers all other files."""
    if path.as_posix() in METADATA_SOURCE_PATHS | BYTE_SENSITIVE_FIXTURE_PATHS | EDITOR_FIXTURE_PATHS:
        return False
    if any(part in EXCLUDED_PARTS for part in path.parts):
        return False
    parts = path.parts
    if parts[:3] == ("tests", "e2e", "resources"):
        return False
    if any(
        parts[i] == "src" and (parts[i + 1] == "test" or parts[i + 1].endswith("Test")) and parts[i + 2] == "resources"
        for i in range(len(parts) - 2)
    ):
        return False
    return path.name in NAMES or path.suffix in SUFFIXES or (not path.suffix and data.startswith(b"#!"))


def header_errors(path: Path, data: bytes) -> list[str]:
    """Read only the leading comment, never strings or metadata overrides."""
    text = data.decode("utf-8-sig", errors="replace")
    lines = text.splitlines()
    tags: dict[str, list[str]] = {"FileCopyrightText": [], "License-Identifier": []}
    block = False
    hash_comments = path.name != "Jenkinsfile" and (
        path.suffix
        in {
            ".py",
            ".sh",
            ".bash",
            ".zsh",
            ".yml",
            ".yaml",
            ".toml",
            ".properties",
            ".bzl",
            ".bazel",
            ".tf",
            ".hcl",
            ".sky",
            ".bxl",
            ".graphql",
            ".pro",
        }
        or path.name in NAMES
        or (not path.suffix and data.startswith(b"#!"))
    )
    slash_comments = path.name == "Jenkinsfile" or path.suffix in {
        ".c",
        ".h",
        ".kt",
        ".kts",
        ".java",
        ".groovy",
        ".gradle",
        ".js",
        ".mjs",
        ".cjs",
        ".ts",
        ".mts",
        ".cts",
        ".tsx",
        ".jsx",
        ".rs",
        ".go",
        ".css",
        ".proto",
        ".tf",
        ".hcl",
        ".gdsl",
    }
    for index, line in enumerate(lines):
        stripped = line.strip()
        if index == 0 and stripped.startswith("#!"):
            continue
        if not stripped:
            continue
        if block:
            end = "*/" in stripped
            content = stripped.split("*/", 1)[0].lstrip("* ").strip()
            if end:
                block = False
                if stripped.split("*/", 1)[1].strip():
                    break
        elif slash_comments and stripped.startswith("/*"):
            content = stripped[2:].split("*/", 1)[0].lstrip("* ").strip()
            block = "*/" not in stripped
            if not block and stripped.split("*/", 1)[1].strip():
                break
        elif slash_comments and stripped.startswith("//"):
            content = stripped[2:].strip()
        elif hash_comments and stripped.startswith("#"):
            content = stripped[1:].strip()
        else:
            break
        match = TAG.fullmatch(content)
        if match:
            tags[match.group(1)].append(match.group(2))
    errors = []
    if not tags["FileCopyrightText"] or any(not holder for holder in tags["FileCopyrightText"]):
        errors.append(f"{path.as_posix()}: missing nonempty leading SPDX-FileCopyrightText")
    if tags["License-Identifier"] != ["Apache-2.0"]:
        errors.append(f"{path.as_posix()}: leading license must be Apache-2.0")
    return errors


def as_object(value: object) -> dict[str, object]:
    if not isinstance(value, dict):
        raise TypeError("expected JSON object")
    return {str(key): item for key, item in value.items()}


def parse_report(value: object) -> tuple[bool, dict[Path, set[str]]]:
    """Reject malformed or incompatible REUSE reports rather than guessing."""
    report = as_object(value)
    if (
        report.get("lint_version") != "1.0"
        or report.get("reuse_spec_version") != "3.3"
        or report.get("reuse_tool_version") != "6.3.0"
    ):
        raise ValueError("unexpected REUSE report version")
    summary = as_object(report.get("summary"))
    compliant = summary.get("compliant")
    files = report.get("files")
    if not isinstance(compliant, bool) or not isinstance(files, list):
        raise TypeError("invalid REUSE report summary or files")
    if len(files) > REPORT_FILES:
        raise ValueError(f"report exceeds {REPORT_FILES}-file limit")
    paths: dict[Path, set[str]] = {}
    for raw_item in files:
        item = as_object(raw_item)
        name = item.get("path")
        entries = item.get("spdx_expressions")
        if not isinstance(name, str) or not isinstance(entries, list):
            raise TypeError("invalid REUSE file entry")
        path = Path(name)
        if path.is_absolute() or ".." in path.parts or path in paths:
            raise ValueError("unsafe or duplicate REUSE path")
        expressions: set[str] = set()
        for raw_entry in entries:
            entry = as_object(raw_entry)
            expression = entry.get("value")
            if not isinstance(expression, str) or not isinstance(entry.get("is_valid"), bool):
                raise TypeError("invalid REUSE expression entry")
            expressions.add(expression)
        paths[path] = expressions
    return compliant, paths


def check(root: Path) -> list[str]:
    root = root.resolve()
    errors: list[str] = []
    seen: set[str] = set()
    try:
        inventory = tomllib.loads((root / ".reuse/license-hashes.toml").read_text(encoding="utf-8"))
        entries = inventory.get("license")
        if not isinstance(entries, list):
            raise TypeError("missing license inventory")
        for raw_entry in entries:
            entry = as_object(raw_entry)
            name, expected, source = entry.get("path"), entry.get("sha256"), entry.get("source")
            if not isinstance(name, str) or not isinstance(expected, str) or not isinstance(source, str) or not source:
                raise ValueError("invalid license inventory entry")
            path = Path(name)
            if path.is_absolute() or ".." in path.parts or name in seen or not re.fullmatch(r"[0-9a-f]{64}", expected):
                raise ValueError("unsafe or duplicate license inventory entry")
            seen.add(name)
            try:
                full_path = root / path
                if full_path.is_symlink() or not full_path.resolve().is_relative_to(root):
                    errors.append(f"{name}: unsafe symlink")
                    continue
                if hashlib.sha256(full_path.read_bytes()).hexdigest() != expected:
                    errors.append(f"{name}: license text does not match approved SHA-256")
            except OSError as exc:
                errors.append(f"{name}: cannot read: {exc.strerror}")
        if missing := REQUIRED_LICENSE_PATHS - seen:
            errors.append(f".reuse/license-hashes.toml: missing required entries: {', '.join(sorted(missing))}")
    except OSError as exc:
        errors.append(f".reuse/license-hashes.toml: cannot read: {exc.strerror}")
    except (ValueError, TypeError) as exc:
        errors.append(f".reuse/license-hashes.toml: invalid inventory: {exc}")
    env = os.environ.copy()
    env["REUSE_ENCODING_MODULE"] = "charset_normalizer"
    env["PYTHONIOENCODING"] = "utf-8"
    try:
        # TODO(#1928): Bound stdout/stderr collection before buffering; parser admission is separate.
        #   See: https://github.com/albertocavalcante/gvy/issues/1928
        result = subprocess.run(
            [sys.executable, "-m", "reuse", "--no-multiprocessing", "--root", str(root), "lint", "--json"],
            capture_output=True,
            env=env,
            check=False,
            timeout=120,
        )
        if result.returncode not in (0, 1):
            raise ValueError("REUSE did not return a lint report")
        compliant, paths = parse_report(_load_report(result.stdout))
        if (result.returncode == 0) != compliant:
            errors.append("REUSE check failed: exit/report mismatch")
        if not compliant:
            errors.append("REUSE lint failed; run reuse --root . lint for details")
        elif result.returncode == 0 and result.stderr != b"":
            errors.append("gvy diagnostic policy failed: unclassified stderr from successful REUSE (exit 0)")
        # REUSE validates the SPDX expressions; recognize only the exact MIT
        # identifier, including compound expressions, for the approved inventory.
        uses_mit = any(
            "MIT" in re.split(r"[\s()]+", expression) for expressions in paths.values() for expression in expressions
        )
        if uses_mit and "LICENSES/MIT.txt" not in seen:
            errors.append("LICENSES/MIT.txt: used MIT license must have an approved inventory entry")
        # Git can track files ignored by REUSE's traversal. Treat omissions as
        # failures, not as an implicit exclusion from coverage.
        if (root / ".git").exists():
            git = subprocess.run(
                ["git", "-C", str(root), "ls-files", "-z"], capture_output=True, check=False, timeout=30
            )
            if git.returncode != 0:
                raise ValueError("git ls-files failed in checkout")
            tracked = {Path(os.fsdecode(name)) for name in git.stdout.split(b"\0") if name}
            for path in sorted(tracked - paths.keys()):
                full_path = root / path
                # REUSE deliberately ignores symlinks, empty files and license
                # texts; they do not represent missing file-level coverage.
                if (
                    path.parts[0] in {".reuse", "LICENSES"}
                    or path.name == "REUSE.toml"
                    or re.fullmatch(r"(?:LICEN[CS]E|COPYING)(?:[-.].*)?", path.name)
                    or path.name.endswith(
                        (".license", ".spdx", ".spdx.rdf", ".spdx.json", ".spdx.xml", ".spdx.yml", ".spdx.yaml")
                    )
                    or full_path.is_symlink()
                ):
                    continue
                if full_path.is_file() and full_path.stat().st_size == 0:
                    continue
                errors.append(f"{path.as_posix()}: tracked file omitted by REUSE")
        for path in sorted(paths):
            if path.is_absolute() or ".." in path.parts:
                errors.append(f"{path}: unsafe path in REUSE report")
                continue
            try:
                full_path = root / path
                if full_path.is_symlink() or not full_path.resolve().is_relative_to(root):
                    errors.append(f"{path.as_posix()}: unsafe symlink")
                    continue
                data = full_path.read_bytes()
                if maintained(path, data):
                    errors.extend(header_errors(path, data))
                    if paths[path] != {"Apache-2.0"}:
                        errors.append(f"{path.as_posix()}: effective REUSE license must be Apache-2.0")
            except OSError as exc:
                errors.append(f"{path.as_posix()}: cannot read: {exc.strerror}")
        for path in sorted((root / ".reuse").rglob("*")):
            if (
                path.is_file()
                and ".venv" not in path.parts
                and "__pycache__" not in path.parts
                and path.suffix in {".py", ".toml"}
            ):
                relative = path.relative_to(root)
                errors.extend(header_errors(relative, path.read_bytes()))
    except (OSError, ValueError, KeyError, TypeError, subprocess.TimeoutExpired) as exc:
        errors.append(f"REUSE check failed: {exc}")
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path.cwd())
    args = parser.parse_args()
    errors = check(args.root.resolve())
    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    print("REUSE and first-party header checks passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
