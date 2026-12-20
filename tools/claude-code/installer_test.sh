#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
cp -R "${root}/editors/claude-code" "${scratch}/plugin"
launcher="${scratch}/plugin/scripts/gvy-server"
export GVY_CLAUDE_CACHE="${scratch}/cache"
export GVY_CLAUDE_JAVA="${scratch}/java"
export HOME="${scratch}/home"
mkdir -p "${HOME}"
export TEST_LOG="${scratch}/java.log"
cat >"${GVY_CLAUDE_JAVA}" <<'JAVA'
#!/bin/sh
printf '%s\n' "$@" >"$TEST_LOG"
JAVA
chmod +x "${GVY_CLAUDE_JAVA}"

expect_failure() {
  if "$@" >"${scratch}/failure.log" 2>&1; then
    printf 'Unexpected success: %s\n' "$*" >&2
    exit 1
  fi
}

# Synthetic bytes are sufficient for testing artifact checks and Java argv.
commit=0123456789abcdef0123456789abcdef01234567
printf 'synthetic server\n' >"${scratch}/gls.jar"
(cd "${scratch}" && zip -q archive.zip gls.jar)
zip_sha=$(shasum -a 256 "${scratch}/archive.zip" | cut -d ' ' -f1)
jar_sha=$(shasum -a 256 "${scratch}/gls.jar" | cut -d ' ' -f1)
jq -n --arg commit "${commit}" --arg zip "${zip_sha}" --arg jar "${jar_sha}" \
  '{repository:"albertocavalcante/gvy",commit:$commit,run:1,artifact:2,zip_sha256:$zip,jar_sha256:$jar}' >"${scratch}/plugin/pin.json"

expect_failure "${launcher}"
"${launcher}" install "${scratch}/archive.zip"
"${launcher}"
printf '%s\n' -Xmx1g "-Duser.home=${HOME}" -jar "${GVY_CLAUDE_CACHE}/${commit}/gls.jar" --trust-from-client >"${scratch}/expected"
cmp "${scratch}/expected" "${TEST_LOG}"
# A cached verified JAR avoids installation, even if the archive is unavailable.
"${launcher}" install "${scratch}/no-archive.zip"
printf 'corruption\n' >>"${GVY_CLAUDE_CACHE}/${commit}/gls.jar"
expect_failure "${launcher}"
printf 'invalid zip\n' >"${scratch}/bad.zip"
expect_failure "${launcher}" install "${scratch}/bad.zip"
expect_failure "${launcher}"
"${launcher}" install "${scratch}/archive.zip"
"${launcher}"

# An online install checks provenance before accepting the same archive.
rm -- "${GVY_CLAUDE_CACHE}/${commit}/gls.jar"
export MOCK_ARCHIVE="${scratch}/archive.zip" MOCK_METADATA="${scratch}/metadata.json"
mkdir "${scratch}/bin"
cat >"${scratch}/bin/gh" <<'GH'
#!/bin/sh
case "$2" in
	*/zip) cat "$MOCK_ARCHIVE" ;;
	*) cat "$MOCK_METADATA" ;;
esac
GH
chmod +x "${scratch}/bin/gh"
export PATH="${scratch}/bin:${PATH}"
jq -n --arg commit "${commit}" --arg digest "sha256:${zip_sha}" \
  '{name:"current-editor-server",expired:false,digest:$digest,workflow_run:{head_branch:"main",head_sha:$commit,id:1}}' >"${MOCK_METADATA}"
cp "${MOCK_METADATA}" "${scratch}/good.json"
jq '.workflow_run.head_sha="wrong"' "${scratch}/good.json" >"${MOCK_METADATA}"
expect_failure "${launcher}" install
expect_failure "${launcher}"
cp "${scratch}/good.json" "${MOCK_METADATA}"
"${launcher}" install
"${launcher}"

printf 'Installer checks passed\n'
