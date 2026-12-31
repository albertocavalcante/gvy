# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
import hashlib
import importlib.util
import io
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import tomllib
import unittest
from pathlib import Path
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location("license_check", Path(__file__).parents[1] / "check.py")
assert SPEC and SPEC.loader
check = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(check)

BENCHMARK_FIXTURE_PATHS: tuple[str, ...] = (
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
)

EDITOR_INPUT_FIXTURES: tuple[str, ...] = (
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
)


class HeaderTests(unittest.TestCase):
    def test_leading_header_required(self) -> None:
        valid = b"// SPDX-FileCopyrightText: Alice\n// SPDX-License-Identifier: Apache-2.0\npackage x\n"
        self.assertEqual([], check.header_errors(Path("src/A.kt"), valid))
        self.assertTrue(check.header_errors(Path("src/A.kt"), b'val x = "SPDX-License-Identifier: Apache-2.0"\n'))

    def test_shebang_and_encoding_allowed(self) -> None:
        script = b"#!/usr/bin/env python3\n# coding: utf-8\n# SPDX-FileCopyrightText: Alice\n# SPDX-License-Identifier: Apache-2.0\nprint(1)\n"
        self.assertEqual([], check.header_errors(Path("tools/a.py"), script))

    def test_unapproved_and_empty_holder(self) -> None:
        self.assertTrue(
            check.header_errors(Path("src/A.kt"), b"// SPDX-FileCopyrightText: \n// SPDX-License-Identifier: MIT\n")
        )

    def test_comment_block_and_annotation(self) -> None:
        data = b'/*\n * SPDX-FileCopyrightText: Alice\n * SPDX-License-Identifier: Apache-2.0\n */\n@file:Suppress("x")\npackage x\n'
        self.assertEqual([], check.header_errors(Path("build.gradle.kts"), data))

    def test_tags_after_code_and_fake_string_do_not_count(self) -> None:
        data = b'val x = "// SPDX-FileCopyrightText: Alice"\n// SPDX-License-Identifier: Apache-2.0\n'
        self.assertTrue(check.header_errors(Path("a.kt"), data))

    def test_pep723_and_unapproved_license(self) -> None:
        data = b"#!/usr/bin/env python3\n# /// script\n# requires-python = '>=3.11'\n# ///\n# SPDX-FileCopyrightText: Alice\n# SPDX-License-Identifier: MIT\n"
        self.assertTrue(check.header_errors(Path("a.py"), data))

    def test_classification(self) -> None:
        self.assertTrue(check.maintained(Path("third_party/BUCK"), b""))
        self.assertTrue(check.maintained(Path("tools/run"), b"#!/bin/sh\n"))
        self.assertFalse(check.maintained(Path("src/test/resources/fixture.kt"), b""))

    def test_native_helper_sources_require_c_comments(self) -> None:
        valid = (
            b"// SPDX-FileCopyrightText: Alice\n// SPDX-License-Identifier: Apache-2.0\nint main(void) { return 0; }\n"
        )
        wrong = b"# SPDX-FileCopyrightText: Alice\n# SPDX-License-Identifier: Apache-2.0\n"
        for suffix in (".c", ".h"):
            path = Path(f"tools/ci/helper{suffix}")
            with self.subTest(suffix=suffix):
                self.assertTrue(check.maintained(path, b""))
                self.assertEqual([], check.header_errors(path, valid))
                self.assertTrue(check.header_errors(path, wrong))

    def test_typescript_module_sources_require_slash_comments(self) -> None:
        valid_line = (
            b"// SPDX-FileCopyrightText: Alice\n// SPDX-License-Identifier: Apache-2.0\nexport const ok = true;\n"
        )
        valid_block = b"/*\n * SPDX-FileCopyrightText: Alice\n * SPDX-License-Identifier: Apache-2.0\n */\nexport const ok = true;\n"
        wrong = b"# SPDX-FileCopyrightText: Alice\n# SPDX-License-Identifier: Apache-2.0\nexport const ok = true;\n"
        for suffix in (".mts", ".cts"):
            path = Path(f"tools/ci/helper{suffix}")
            with self.subTest(suffix=suffix):
                self.assertTrue(check.maintained(path, b""))
                self.assertEqual([], check.header_errors(path, valid_line))
                self.assertEqual([], check.header_errors(path, valid_block))
                self.assertTrue(check.header_errors(path, wrong))
                self.assertTrue(check.header_errors(path, b"export const ok = true;\n"))

    def test_runtime_sources_and_explicit_imports_have_distinct_policies(self) -> None:
        self.assertTrue(check.maintained(Path("build-tool/src/main/kotlin/gvy/build/Build.kt"), b""))
        self.assertTrue(check.maintained(Path("build-tool/src/main/resources/runtime.gradle"), b""))
        self.assertTrue(check.maintained(Path(".devcontainer/Dockerfile"), b""))
        self.assertFalse(check.maintained(Path("gradlew"), b"#!/bin/sh\n"))
        self.assertFalse(check.maintained(Path("third_party/jvm/BUCK"), b"# DO NOT EDIT\n"))
        # Renovate rewrites this lockfile without its leading comment, so REUSE.toml covers it.
        self.assertFalse(check.maintained(Path("editors/code/pnpm-lock.yaml"), b"lockfileVersion: '9.0'\n"))

    def test_wrong_comment_syntax_does_not_count(self) -> None:
        data = b"# SPDX-FileCopyrightText: Alice\n# SPDX-License-Identifier: Apache-2.0\n"
        self.assertTrue(check.header_errors(Path("a.kt"), data))

    def test_exact_benchmark_fixture_paths_use_metadata_instead_of_source_headers(self) -> None:
        self.assertEqual(13, len(BENCHMARK_FIXTURE_PATHS))
        for name in BENCHMARK_FIXTURE_PATHS:
            with self.subTest(path=name):
                self.assertFalse(check.maintained(Path(name), b"println 'fixture data'\n"))

    def test_editor_input_fixtures_keep_payload_bytes_and_exact_metadata(self) -> None:
        self.assertEqual(14, len(EDITOR_INPUT_FIXTURES))
        self.assertEqual(frozenset(EDITOR_INPUT_FIXTURES), check.EDITOR_FIXTURE_PATHS)
        for name in EDITOR_INPUT_FIXTURES:
            with self.subTest(path=name):
                path = Path(name)
                self.assertFalse(check.maintained(path, b"import java.util.List\n"))
                neighbor = path.with_name("new-maintained-source.groovy")
                self.assertTrue(check.maintained(neighbor, b"println 'source'\n"))
                self.assertTrue(check.header_errors(neighbor, b"println 'source'\n"))

    def test_metadata_fixture_inventory_is_exact(self) -> None:
        self.assertEqual(frozenset(BENCHMARK_FIXTURE_PATHS), check.BYTE_SENSITIVE_FIXTURE_PATHS)

    def test_benchmark_neighbors_still_require_leading_source_headers(self) -> None:
        data = b"println 'maintained source'\n"
        for name in BENCHMARK_FIXTURE_PATHS:
            path = Path(name)
            neighbors = [path.with_name("neighbor.groovy"), path.with_name(path.name + ".groovy")]
            if path.suffix in {".groovy", ".gradle"}:
                neighbors.extend([Path("unlisted") / path, Path("Tools") / Path(*path.parts[1:])])
            for neighbor in neighbors:
                with self.subTest(path=neighbor.as_posix()):
                    self.assertTrue(check.maintained(neighbor, data))
                    self.assertTrue(check.header_errors(neighbor, data))

    def test_unrecognized_jenkins_neighbors_keep_generic_shebang_classification(self) -> None:
        path = Path("tools/perf/bench/corpus/fixtures/upstream/jenkins-docker-pipeline/JenkinsfileNeighbor")
        self.assertFalse(check.maintained(path, b"pipeline {}\n"))
        self.assertTrue(check.maintained(path, b"#!/usr/bin/env groovy\npipeline {}\n"))
        self.assertFalse(check.maintained(path.with_suffix(".neighbor"), b"#!/usr/bin/env groovy\npipeline {}\n"))

    def test_unlisted_jenkinsfile_is_maintained_source(self) -> None:
        for path in (
            Path("Jenkinsfile"),
            Path("tools/pipeline/Jenkinsfile"),
            Path("tools/perf/bench/corpus/fixtures/upstream/new/Jenkinsfile"),
        ):
            with self.subTest(path=path.as_posix()):
                self.assertTrue(check.maintained(path, b"pipeline {}\n"))

    def test_jenkinsfile_uses_groovy_comment_headers_even_after_a_shebang(self) -> None:
        path = Path("upstream/new/Jenkinsfile")
        valid_headers = (
            b"// SPDX-FileCopyrightText: Alice\n// SPDX-License-Identifier: Apache-2.0\n",
            b"/*\n * SPDX-FileCopyrightText: Alice\n * SPDX-License-Identifier: Apache-2.0\n */\n",
        )
        for shebang in (b"", b"#!/usr/bin/env groovy\n"):
            for header in valid_headers:
                with self.subTest(shebang=shebang, header=header):
                    self.assertEqual([], check.header_errors(path, shebang + header + b"pipeline {}\n"))
            hash_header = b"# SPDX-FileCopyrightText: Alice\n# SPDX-License-Identifier: Apache-2.0\n"
            self.assertTrue(check.header_errors(path, shebang + hash_header + b"pipeline {}\n"))


class ReportEnvelopeTests(unittest.TestCase):
    def test_scanner_ignores_escaped_quotes_backslashes_and_braces_in_strings(self) -> None:
        value = {"key": ['a"\\{[', True, None, -12]}
        text = json.dumps(value)
        self.assertEqual((7, 2), check._json_envelope(text))
        self.assertEqual(value, check._load_report(text.encode()))

    def test_rejects_invalid_utf8_and_malformed_json(self) -> None:
        for data, message in ((b"\xff", "invalid report UTF-8"), (b'{"a":}', "invalid report JSON")):
            with self.subTest(data=data), self.assertRaisesRegex(ValueError, message):
                check._load_report(data)

    def test_depth_boundary(self) -> None:
        for depth in (31, 32, 33):
            data = ("[" * depth + "0" + "]" * depth).encode()
            with self.subTest(depth=depth):
                if depth == 33:
                    with self.assertRaisesRegex(ValueError, "report exceeds 32-container depth limit"):
                        check._load_report(data)
                else:
                    value: object = check._load_report(data)
                    for _ in range(depth):
                        if not isinstance(value, list):
                            self.fail("expected nested array")
                        value = value[0]
                    self.assertEqual(0, value)

    def test_duplicate_keys_and_float_are_counted_lexically(self) -> None:
        text = '{"x": -1.25e+3, "x": 2.0}'
        self.assertEqual((5, 1), check._json_envelope(text))
        self.assertEqual({"x": 2.0}, check._load_report(text.encode()))

    def test_file_count_boundary(self) -> None:
        for count in (16383, 16384, 16385):
            report = {
                "lint_version": "1.0",
                "reuse_spec_version": "3.3",
                "reuse_tool_version": "6.3.0",
                "summary": {"compliant": True},
                "files": [{"path": f"x{i}", "spdx_expressions": []} for i in range(count)],
            }
            with self.subTest(count=count):
                if count <= 16384:
                    compliant, paths = check.parse_report(report)
                    self.assertTrue(compliant)
                    self.assertEqual(count, len(paths))
                else:
                    with self.assertRaisesRegex(ValueError, "report exceeds 16384-file limit"):
                        check.parse_report(report)

    def test_token_boundary_for_shallow_array(self) -> None:
        for tokens in (524287, 524288, 524289):
            data = b"[" + b"0," * (tokens - 2) + b"0]"
            with self.subTest(tokens=tokens):
                if tokens <= 524288:
                    self.assertEqual(tokens - 1, len(check._load_report(data)))
                else:
                    with self.assertRaisesRegex(ValueError, "report exceeds 524288-token limit"):
                        check._load_report(data)

    def test_byte_boundary_with_valid_json_padding(self) -> None:
        cap = 8 * 1024 * 1024
        for size in (cap - 1, cap, cap + 1):
            data = b"0" + b" " * (size - 1)
            with self.subTest(size=size):
                if size <= cap:
                    self.assertEqual(0, check._load_report(data))
                else:
                    with patch.object(check.json, "loads") as loads:
                        with self.assertRaisesRegex(ValueError, "report exceeds 8388608-byte limit"):
                            check._load_report(data)
                        loads.assert_not_called()

    def test_hostile_json_is_rejected_before_json_loads(self) -> None:
        for data in (b'{"unterminated": "text', b'{"escape": "text\\', b"[" * 33 + b"0" + b"]" * 33):
            with self.subTest(data=data), patch.object(check.json, "loads") as loads:
                with self.assertRaises(ValueError):
                    check._load_report(data)
                loads.assert_not_called()

    def test_large_valid_report(self) -> None:
        value = {"padding": "x" * (1024 * 1024), "files": []}
        self.assertEqual(value, check._load_report(json.dumps(value).encode()))


class IntegrationTests(unittest.TestCase):
    def git(self, *arguments: str, directory: Path | None = None) -> subprocess.CompletedProcess[bytes]:
        environment = {name: value for name, value in os.environ.items() if not name.upper().startswith("GIT_")}
        environment.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull, GIT_ATTR_NOSYSTEM="1")
        with tempfile.TemporaryDirectory() as template:
            command = ["git", "-c", f"core.attributesFile={os.devnull}", "-C", str(directory or self.root), *arguments]
            if arguments[0] == "init":
                command.append(f"--template={template}")
            return subprocess.run(command, env=environment, stdout=subprocess.PIPE, check=True, timeout=30)

    def write_inventory(self, *, include_mit: bool = False) -> None:
        """Give each synthetic project only the license texts it actually uses."""
        approved_paths = {"LICENSE", "LICENSES/Apache-2.0.txt", "editors/code/LICENSE", "editors/zed/LICENSE"}
        if include_mit:
            approved_paths.add("LICENSES/MIT.txt")
        inventory = tomllib.loads((Path(__file__).parents[1] / "license-hashes.toml").read_text(encoding="utf-8"))
        entries = inventory.get("license")
        if not isinstance(entries, list):
            raise TypeError("missing approved test inventory")
        blocks = ["# SPDX-FileCopyrightText: Alice\n# SPDX-License-Identifier: Apache-2.0\n"]
        seen: set[str] = set()
        for raw_entry in entries:
            entry = check.as_object(raw_entry)
            name = entry.get("path")
            if not isinstance(name, str) or name not in approved_paths:
                continue
            lines = ["[[license]]"]
            for key in ("path", "sha256", "source"):
                value = entry.get(key)
                if not isinstance(value, str):
                    raise TypeError("invalid approved test inventory entry")
                lines.append(f"{key} = {json.dumps(value)}")
            blocks.append("\n".join(lines) + "\n")
            seen.add(name)
        if seen != approved_paths:
            raise ValueError("missing approved test license")
        (self.root / ".reuse/license-hashes.toml").write_text("\n".join(blocks), encoding="utf-8")

    def add_mit_data(self, expression: str = "MIT") -> None:
        shutil.copy(Path(__file__).parents[2] / "LICENSES/MIT.txt", self.root / "LICENSES/MIT.txt")
        (self.root / "fixture.txt").write_text("Synthetic metadata-only fixture\n", encoding="utf-8")
        (self.root / "REUSE.toml").write_text(
            "version = 1\n[[annotations]]\n"
            'path = "fixture.txt"\n'
            'SPDX-FileCopyrightText = "Synthetic fixture author"\n'
            f"SPDX-License-Identifier = {json.dumps(expression)}\n",
            encoding="utf-8",
        )

    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / "LICENSES").mkdir()
        shutil.copy(Path(__file__).parents[2] / "LICENSES/Apache-2.0.txt", self.root / "LICENSES/Apache-2.0.txt")
        shutil.copy(Path(__file__).parents[2] / "LICENSE", self.root / "LICENSE")
        (self.root / ".reuse").mkdir()
        self.write_inventory()
        for editor in ("code", "zed"):
            directory = self.root / "editors" / editor
            directory.mkdir(parents=True)
            shutil.copy(self.root / "LICENSE", directory / "LICENSE")
        (self.root / "src").mkdir()
        self.source = self.root / "src/a.py"
        self.source.write_text("# SPDX-FileCopyrightText: Alice\n# SPDX-License-Identifier: Apache-2.0\nprint(1)\n")

    @staticmethod
    def reuse_result(
        returncode: int, compliant: bool, stderr: str = "", expression: str = "Apache-2.0"
    ) -> subprocess.CompletedProcess[bytes]:
        report = {
            "lint_version": "1.0",
            "reuse_spec_version": "3.3",
            "reuse_tool_version": "6.3.0",
            "summary": {"compliant": compliant},
            "files": [{"path": "src/a.py", "spdx_expressions": [{"value": expression, "is_valid": True}]}],
            "private_field": "PRIVATE_REPORT_SENTINEL",
        }
        return subprocess.CompletedProcess(["reuse"], returncode, json.dumps(report).encode(), stderr.encode())

    def test_reuse_success_contract_in_shared_api_and_cli(self) -> None:
        mismatch = "REUSE check failed: exit/report mismatch"
        noncompliance = "REUSE lint failed; run reuse --root . lint for details"
        policy = "gvy diagnostic policy failed: unclassified stderr from successful REUSE (exit 0)"
        cases: list[tuple[int, bool, str, list[str]]] = [
            (0, True, "", []),
            (1, False, "", [noncompliance]),
            (1, True, "", [mismatch]),
            (0, False, "", [mismatch, noncompliance]),
        ]
        for capture in ("warning: PRIVATE_STDERR_SENTINEL\n", "unclassified text", " \r\n\t", "\x1b[0m", "\0"):
            cases.append((0, True, capture, [policy]))
        for code, compliant, capture, expected in cases:
            with self.subTest(code=code, compliant=compliant, capture=capture):
                result = self.reuse_result(code, compliant, capture)
                with patch.object(check.subprocess, "run", return_value=result) as run:
                    self.assertEqual(expected, check.check(self.root))
                    with (
                        patch.object(sys, "argv", ["check.py", "--root", str(self.root)]),
                        patch.object(sys, "stderr", new_callable=io.StringIO) as stderr,
                        patch.object(sys, "stdout", new_callable=io.StringIO) as stdout,
                    ):
                        self.assertEqual(int(bool(expected)), check.main())
                    self.assertEqual(2, run.call_count)
                self.assertEqual("\n".join(expected) + ("\n" if expected else ""), stderr.getvalue())
                self.assertEqual("" if expected else "REUSE and first-party header checks passed\n", stdout.getvalue())

    def test_success_contract_failures_preserve_other_repository_gates(self) -> None:
        self.git("init", "-q")
        (self.root / "src/unreported.txt").write_text("unreported data\n", encoding="utf-8")
        self.git("add", "--", "src/a.py", "src/unreported.txt")
        tracked = self.git("ls-files", "-z")
        (self.root / "LICENSE").write_text("tampered\n", encoding="utf-8")
        self.source.write_text("print(1)\n", encoding="utf-8")
        for code, capture, expected in (
            (1, "", "REUSE check failed: exit/report mismatch"),
            (
                0,
                "unclassified text",
                "gvy diagnostic policy failed: unclassified stderr from successful REUSE (exit 0)",
            ),
        ):
            with self.subTest(code=code):
                result = self.reuse_result(code, True, capture, "MIT")
                with patch.object(check.subprocess, "run", side_effect=[result, tracked]) as run:
                    errors = check.check(self.root)
                self.assertEqual(2, run.call_count)
                for error in (
                    expected,
                    "LICENSE: license text does not match approved SHA-256",
                    "LICENSES/MIT.txt: used MIT license must have an approved inventory entry",
                    "src/unreported.txt: tracked file omitted by REUSE",
                    "src/a.py: missing nonempty leading SPDX-FileCopyrightText",
                    "src/a.py: leading license must be Apache-2.0",
                    "src/a.py: effective REUSE license must be Apache-2.0",
                ):
                    self.assertIn(error, errors)

    def assert_report_envelope_failure(self, stdout: str, expected: str) -> None:
        result = self.reuse_result(0, True)
        result.stdout = stdout.encode()
        with patch.object(check.subprocess, "run", return_value=result):
            errors = check.check(self.root)
        self.assertTrue(expected in errors, "unbounded report was accepted or lost its stable limit diagnostic")

    def test_report_envelope_rejects_bytes_before_parsing(self) -> None:
        report = json.loads(self.reuse_result(0, True).stdout)
        report["padding"] = "x" * (8 * 1024 * 1024)
        self.assert_report_envelope_failure(json.dumps(report), "REUSE check failed: report exceeds 8388608-byte limit")

    def test_report_envelope_rejects_deep_input_before_parsing(self) -> None:
        base = self.reuse_result(0, True).stdout.decode()
        report = base[:-1] + ', "padding": ' + "[" * 33 + "0" + "]" * 33 + "}"
        self.assert_report_envelope_failure(report, "REUSE check failed: report exceeds 32-container depth limit")

    def test_report_envelope_rejects_shallow_object_amplification(self) -> None:
        base = self.reuse_result(0, True).stdout.decode()
        report = base[:-1] + ', "padding": [' + ",".join(["0"] * 524288) + "]}"
        self.assert_report_envelope_failure(report, "REUSE check failed: report exceeds 524288-token limit")

    def test_report_envelope_limits_per_file_work(self) -> None:
        report = json.loads(self.reuse_result(0, True).stdout)
        report["files"] = [{"path": f"x{i}.txt", "spdx_expressions": []} for i in range(16385)]
        self.assert_report_envelope_failure(json.dumps(report), "REUSE check failed: report exceeds 16384-file limit")

    def test_compliant_and_tampered_license(self) -> None:
        self.assertEqual([], check.check(self.root))
        (self.root / "LICENSES/Apache-2.0.txt").write_text("tampered")
        self.assertTrue(any("SHA-256" in error for error in check.check(self.root)))

    def test_used_mit_requires_approved_inventory(self) -> None:
        self.add_mit_data()
        self.assertEqual(
            ["LICENSES/MIT.txt: used MIT license must have an approved inventory entry"], check.check(self.root)
        )

    def test_used_mit_text_and_inventory_integrity(self) -> None:
        self.add_mit_data()
        self.write_inventory(include_mit=True)
        canonical = (self.root / "LICENSES/MIT.txt").read_bytes()
        self.assertEqual(
            "b05785f9f18e6716bab63424b11454513b9943a222595b70411009202fc592b5",
            hashlib.sha256(canonical).hexdigest(),
        )
        self.assertEqual([], check.check(self.root))
        (self.root / "LICENSES/MIT.txt").write_text("tampered\n", encoding="utf-8")
        self.assertIn("LICENSES/MIT.txt: license text does not match approved SHA-256", check.check(self.root))

        (self.root / "LICENSES/MIT.txt").write_bytes(canonical)
        self.write_inventory()
        self.assertEqual(
            ["LICENSES/MIT.txt: used MIT license must have an approved inventory entry"], check.check(self.root)
        )

    def test_compound_mit_use_requires_inventory(self) -> None:
        for expression in ("MIT OR Apache-2.0", "(MIT AND Apache-2.0)"):
            with self.subTest(expression=expression):
                self.add_mit_data(expression)
                self.assertEqual(
                    ["LICENSES/MIT.txt: used MIT license must have an approved inventory entry"], check.check(self.root)
                )
                self.write_inventory(include_mit=True)
                self.assertEqual([], check.check(self.root))
                self.write_inventory()

    def test_git_archive_preserves_licensed_corpus_and_excludes_other_tools(self) -> None:
        project = Path(__file__).parents[2]
        shutil.copy(project / ".gitattributes", self.root / ".gitattributes")
        shutil.copy(project / "LICENSES/MIT.txt", self.root / "LICENSES/MIT.txt")
        self.write_inventory(include_mit=True)
        metadata = tomllib.loads((project / "REUSE.toml").read_text(encoding="utf-8"))
        blocks = ["version = 1\n"]
        corpus_paths: list[str] = []
        for raw_annotation in metadata["annotations"]:
            annotation = check.as_object(raw_annotation)
            if annotation.get("SPDX-License-Identifier") != "MIT":
                continue
            blocks.append(
                "[[annotations]]\n" + "\n".join(f"{key} = {json.dumps(value)}" for key, value in annotation.items())
            )
            paths = annotation.get("path")
            if not isinstance(paths, list):
                raise TypeError("missing corpus annotation paths")
            for name in paths:
                if not isinstance(name, str):
                    raise TypeError("invalid corpus annotation path")
                source = project / name
                destination = self.root / name
                destination.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(source, destination)
                corpus_paths.append(name)
        self.assertEqual(4, len(corpus_paths))
        (self.root / "REUSE.toml").write_text("\n\n".join(blocks), encoding="utf-8")
        excluded = ("tools/other.py", "tools/perf/other.py", "tools/perf/bench/driver.py")
        for name in excluded:
            (self.root / name).write_text("not part of the distributed corpus\n", encoding="utf-8")
        tracked = [
            ".gitattributes",
            "REUSE.toml",
            ".reuse/license-hashes.toml",
            "LICENSE",
            "LICENSES/Apache-2.0.txt",
            "LICENSES/MIT.txt",
            "editors/code/LICENSE",
            "editors/zed/LICENSE",
            "src/a.py",
            *corpus_paths,
            *excluded,
        ]
        self.git("init", "-q")
        self.git("add", "--", *tracked)
        executable = "tools/perf/bench/corpus/fixtures/upstream/jenkins-docker-pipeline/Jenkinsfile"
        self.git("update-index", "--chmod=+x", "--", executable)
        tree = self.git("write-tree").stdout.strip()
        archive = self.git("archive", "--format=tar", tree.decode("ascii")).stdout
        export_temp = tempfile.TemporaryDirectory()
        self.addCleanup(export_temp.cleanup)
        exported = Path(export_temp.name)
        with tarfile.open(fileobj=io.BytesIO(archive)) as contents:
            members = {member.name: member for member in contents if member.isfile()}
            self.assertEqual(set(tracked) - set(excluded), set(members))
            self.assertEqual(0o111, members[executable].mode & 0o111)
            self.assertEqual(0, members["src/a.py"].mode & 0o111)
            for name, member in members.items():
                stream = contents.extractfile(member)
                if stream is None:
                    raise AssertionError(f"missing archived contents: {name}")
                with stream:
                    data = stream.read()
                if name in corpus_paths:
                    self.assertEqual((project / name).read_bytes(), data)
                destination = exported / name
                destination.parent.mkdir(parents=True, exist_ok=True)
                destination.write_bytes(data)
        self.assertFalse((exported / ".git").exists())
        self.assertEqual([], check.check(exported))
        mit = exported / "LICENSES/MIT.txt"
        canonical = mit.read_bytes()
        mit.unlink()
        self.assertTrue(any(error.startswith("LICENSES/MIT.txt: cannot read:") for error in check.check(exported)))
        mit.write_bytes(canonical)
        for name in corpus_paths:
            (exported / name).unlink()
        self.assertIn("REUSE lint failed; run reuse --root . lint for details", check.check(exported))
        result = subprocess.run(
            [sys.executable, "-m", "reuse", "--no-multiprocessing", "--root", str(exported), "lint", "--json"],
            capture_output=True,
            check=False,
        )
        report = check.as_object(json.loads(result.stdout))
        self.assertEqual(1, result.returncode)
        self.assertEqual(["MIT"], check.as_object(report["non_compliant"])["unused_licenses"])

    def test_git_archive_preserves_external_git_state_with_hostile_environment(self) -> None:
        with tempfile.TemporaryDirectory() as external_temp:
            external = Path(external_temp)
            self.git("init", "-q", directory=external)
            (external / "sentinel.txt").write_text("external work\n", encoding="utf-8")
            self.git("config", "core.filemode", "false", directory=external)
            self.git("add", "--", "sentinel.txt", directory=external)
            template = external / "template"
            (template / "hooks").mkdir(parents=True)
            (template / "hooks/sentinel").write_bytes(b"caller-owned template sentinel\n")
            config = external / "caller.gitconfig"
            config.write_text(f'[init]\n\ttemplateDir = "{template.as_posix()}"\n', encoding="utf-8")

            def snapshot() -> dict[str, str]:
                return {
                    path.relative_to(external).as_posix(): hashlib.sha256(path.read_bytes()).hexdigest()
                    for path in external.rglob("*")
                    if path.is_file()
                }

            before = snapshot()
            hostile = {
                "GIT_DIR": str(external / ".git"),
                "GIT_COMMON_DIR": str(external / ".git"),
                "GIT_WORK_TREE": str(self.root),
                "GIT_INDEX_FILE": str(external / ".git/index"),
                "GIT_OBJECT_DIRECTORY": str(external / ".git/objects"),
                "GIT_ALTERNATE_OBJECT_DIRECTORIES": str(external / ".git/objects"),
                "GIT_CONFIG_GLOBAL": str(config),
                "GIT_CONFIG_SYSTEM": str(config),
                "GIT_CONFIG_COUNT": "1",
                "GIT_CONFIG_KEY_0": "core.filemode",
                "GIT_CONFIG_VALUE_0": "false",
                "GIT_CONFIG_PARAMETERS": "'core.ignorecase=true'",
                "GIT_TEMPLATE_DIR": str(template),
                "GIT_TRACE": str(external / "unexpected-trace"),
            }
            with patch.dict(os.environ, hostile):
                try:
                    self.test_git_archive_preserves_licensed_corpus_and_excludes_other_tools()
                finally:
                    self.assertEqual(before, snapshot())
            self.assertFalse((self.root / ".git/hooks/sentinel").exists())

    def test_mit_like_custom_license_does_not_require_canonical_mit(self) -> None:
        (self.root / "LICENSES/LicenseRef-MIT-fixture.txt").write_text("Synthetic custom license\n", encoding="utf-8")
        (self.root / "fixture.txt").write_text("Synthetic fixture\n", encoding="utf-8")
        (self.root / "REUSE.toml").write_text(
            "version = 1\n[[annotations]]\n"
            'path = "fixture.txt"\n'
            'SPDX-FileCopyrightText = "Synthetic fixture author"\n'
            'SPDX-License-Identifier = "LicenseRef-MIT-fixture"\n',
            encoding="utf-8",
        )
        self.assertEqual([], check.check(self.root))

    def test_sidecar_cannot_mask_missing_header(self) -> None:
        self.source.write_text("print(1)\n")
        (self.root / "src/a.py.license").write_text(
            "SPDX-FileCopyrightText: Alice\nSPDX-License-Identifier: Apache-2.0\n"
        )
        self.assertTrue(any("leading" in error for error in check.check(self.root)))

    def test_native_helper_metadata_cannot_mask_missing_header(self) -> None:
        (self.root / "src/helper.c").write_text("int main(void) { return 0; }\n")
        (self.root / "src/helper.c.license").write_text(
            "SPDX-FileCopyrightText: Alice\nSPDX-License-Identifier: Apache-2.0\n"
        )
        self.assertTrue(any("src/helper.c: missing" in error for error in check.check(self.root)))

    def test_unknown_license_and_missing_text_fail(self) -> None:
        self.source.write_text("# SPDX-FileCopyrightText: Alice\n# SPDX-License-Identifier: NotARealLicense\n")
        self.assertTrue(any("REUSE lint failed" in error for error in check.check(self.root)))
        (self.root / "LICENSES/Apache-2.0.txt").unlink()
        self.assertTrue(any("cannot read" in error for error in check.check(self.root)))

    def test_metadata_cannot_mask_missing_header(self) -> None:
        self.source.write_text("print(1)\n")
        (self.root / "REUSE.toml").write_text(
            'version = 1\n[[annotations]]\npath = "src/a.py"\nSPDX-FileCopyrightText = "Alice"\nSPDX-License-Identifier = "Apache-2.0"\n'
        )
        self.assertTrue(any("leading" in error for error in check.check(self.root)))

    def test_exact_fixture_metadata_is_required_and_does_not_exempt_annotated_neighbors(self) -> None:
        relative = Path("tools/perf/bench/native-contract/fixtures/valid.groovy")
        fixture = self.root / relative
        fixture.parent.mkdir(parents=True)
        fixture.write_text("println 'synthetic fixture'\n", encoding="utf-8")
        metadata = self.root / "REUSE.toml"
        annotation = (
            "version = 1\n[[annotations]]\n"
            f'path = "{relative.as_posix()}"\n'
            'SPDX-FileCopyrightText = "Synthetic fixture author"\n'
            'SPDX-License-Identifier = "Apache-2.0"\n'
        )
        metadata.write_text(annotation, encoding="utf-8")
        self.assertEqual([], check.check(self.root))

        metadata.unlink()
        self.assertIn("REUSE lint failed; run reuse --root . lint for details", check.check(self.root))

        neighbor = relative.with_name("neighbor.groovy")
        (self.root / neighbor).write_text("println 'synthetic source'\n", encoding="utf-8")
        metadata.write_text(
            annotation
            + "[[annotations]]\n"
            + f'path = "{neighbor.as_posix()}"\n'
            + 'SPDX-FileCopyrightText = "Synthetic source author"\n'
            + 'SPDX-License-Identifier = "Apache-2.0"\n',
            encoding="utf-8",
        )
        errors = check.check(self.root)
        self.assertNotIn("REUSE lint failed; run reuse --root . lint for details", errors)
        self.assertTrue(any(error.startswith(f"{neighbor.as_posix()}:") and "leading" in error for error in errors))

    def test_editor_fixture_needs_metadata_and_cannot_exempt_annotated_neighbors(self) -> None:
        relative = Path("editors/code/client/src/test/fixtures/FoldingRanges.groovy")
        fixture = self.root / relative
        fixture.parent.mkdir(parents=True)
        payload = b"import java.util.List\nimport java.util.Map\n"
        fixture.write_bytes(payload)
        metadata = self.root / "REUSE.toml"
        annotation = (
            "version = 1\n[[annotations]]\n"
            f'path = "{relative.as_posix()}"\n'
            'SPDX-FileCopyrightText = "Synthetic fixture author"\n'
            'SPDX-License-Identifier = "Apache-2.0"\n'
        )
        metadata.write_text(annotation, encoding="utf-8")
        self.assertEqual([], check.check(self.root))
        self.assertEqual(payload, fixture.read_bytes())
        metadata.unlink()
        self.assertIn("REUSE lint failed; run reuse --root . lint for details", check.check(self.root))
        neighbor = relative.with_name("neighbor.groovy")
        (self.root / neighbor).write_bytes(b"println 'maintained source'\n")
        metadata.write_text(
            annotation
            + "[[annotations]]\n"
            + f'path = "{neighbor.as_posix()}"\n'
            + 'SPDX-FileCopyrightText = "Synthetic source author"\n'
            'SPDX-License-Identifier = "Apache-2.0"\n',
            encoding="utf-8",
        )
        errors = check.check(self.root)
        self.assertNotIn("REUSE lint failed; run reuse --root . lint for details", errors)
        self.assertTrue(any(error.startswith(f"{neighbor.as_posix()}:") and "leading" in error for error in errors))

    def test_metadata_cannot_mask_an_unlisted_jenkinsfile_header(self) -> None:
        relative = Path("tools/perf/bench/corpus/fixtures/upstream/new/Jenkinsfile")
        source = self.root / relative
        source.parent.mkdir(parents=True)
        source.write_text("pipeline {}\n", encoding="utf-8")
        (self.root / "REUSE.toml").write_text(
            "version = 1\n[[annotations]]\n"
            f'path = "{relative.as_posix()}"\n'
            'SPDX-FileCopyrightText = "Synthetic source author"\n'
            'SPDX-License-Identifier = "Apache-2.0"\n',
            encoding="utf-8",
        )
        errors = check.check(self.root)
        self.assertNotIn("REUSE lint failed; run reuse --root . lint for details", errors)
        self.assertTrue(any(error.startswith(f"{relative.as_posix()}:") and "leading" in error for error in errors))

        source.write_text(
            "// SPDX-FileCopyrightText: Synthetic source author\n// SPDX-License-Identifier: Apache-2.0\npipeline {}\n",
            encoding="utf-8",
        )
        self.assertEqual([], check.check(self.root))

    def test_reuse_ignored_tooling_is_checked(self) -> None:
        self.source.write_text("# SPDX-FileCopyrightText: Alice\n# SPDX-License-Identifier: Apache-2.0\n")
        (self.root / ".reuse/check.py").write_text("print(1)\n")
        self.assertTrue(any(".reuse/check.py: missing" in error for error in check.check(self.root)))

    def test_extra_effective_license_is_rejected(self) -> None:
        self.source.write_text(
            "# SPDX-FileCopyrightText: Alice\n# SPDX-License-Identifier: Apache-2.0\nprint(1)\n# SPDX-License-Identifier: MIT\n"
        )
        self.assertTrue(any("effective REUSE license" in error for error in check.check(self.root)))

    def test_tracked_ignored_binary_is_detected(self) -> None:
        self.git("init", "-q")
        (self.root / ".gitignore").write_text(
            "# SPDX-FileCopyrightText: Alice\n# SPDX-License-Identifier: Apache-2.0\nignored.bin\n"
        )
        self.assertEqual([], check.check(self.root))
        (self.root / "ignored.bin").write_bytes(b"\x00\x01")
        self.git("add", "-f", "ignored.bin")
        self.assertEqual(["REUSE lint failed; run reuse --root . lint for details"], check.check(self.root))

    def test_tracked_report_omission_is_rejected(self) -> None:
        self.git("init", "-q")
        self.git("add", "src/a.py")
        # Simulate a future scanner omission while using a real tracked source.
        with patch.object(check, "parse_report", return_value=(True, {})):
            self.assertIn("src/a.py: tracked file omitted by REUSE", check.check(self.root))

    def test_standard_spdx_documents_match_reuse_exemptions(self) -> None:
        self.git("init", "-q")
        names = ["report.spdx" + suffix for suffix in ("", ".rdf", ".json", ".xml", ".yml", ".yaml")]
        for name in names:
            (self.root / name).write_text("{}\n")
        self.git("add", *names)
        self.assertEqual([], check.check(self.root))

    def test_jsx_metadata_does_not_replace_a_leading_header(self) -> None:
        source = self.root / "src/view.jsx"
        source.write_text("export default () => <div />;\n")
        source.with_suffix(".jsx.license").write_text(
            "SPDX-FileCopyrightText: Alice\nSPDX-License-Identifier: Apache-2.0\n"
        )
        self.assertTrue(any("src/view.jsx: missing" in error for error in check.check(self.root)))

    def test_report_shape_is_validated(self) -> None:
        with self.assertRaises((ValueError, TypeError)):
            check.parse_report({"lint_version": "1.0", "files": []})

    def test_root_license_integrity(self) -> None:
        (self.root / "LICENSE").write_text("tampered")
        self.assertTrue(any("LICENSE: license text does not match" in error for error in check.check(self.root)))
        (self.root / "LICENSE").unlink()
        self.assertTrue(any("LICENSE: cannot read" in error for error in check.check(self.root)))

    def test_distributed_license_copy_and_inventory_are_checked(self) -> None:
        (self.root / "editors/code/LICENSE").write_text("tampered")
        self.assertTrue(
            any("editors/code/LICENSE: license text does not match" in error for error in check.check(self.root))
        )
        (self.root / ".reuse/license-hashes.toml").write_text("license = []\n")
        self.assertTrue(any("missing required entries" in error for error in check.check(self.root)))
