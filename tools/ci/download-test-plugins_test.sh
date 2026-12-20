#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

set -euo pipefail

script="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/jenkins/src/test/resources/download-test-plugins.sh"
tmp=$(mktemp -d)
trap 'rm -rf "${tmp}"' EXIT

# Simulate a release and its JAR without contacting GitHub or Jenkins.
export fixture="${tmp}/fixture.zip"
printf 'plugin fixture\n' >"${tmp}/plugin.txt"
(cd "${tmp}" && zip -q "${fixture}" plugin.txt)
export fixture_fail=0
gh() {
  if [[ ${fixture_fail} == 1 ]]; then
    return 1
  fi
  printf '1.0\n'
}
curl() { cp "${fixture}" "$3"; }
export -f gh curl

mode() {
  local platform
  platform=$(uname -s)
  if [[ ${platform} == Darwin ]]; then
    stat -f '%Lp' "$1"
  else
    stat -c '%a' "$1"
  fi
}

export HOME="${tmp}/home"
mkdir "${HOME}"
umask 002
status=0
output=$(bash "${script}" 2>&1) || status=$?
for dir in .groovy-lsp .groovy-lsp/cache .groovy-lsp/cache/test-plugins; do
  actual=$(mode "${HOME}/${dir}")
  if [[ ${actual} != 700 ]]; then
    printf 'Expected 700 for %s; got %s\n' "${dir}" "${actual}" >&2
    exit 1
  fi
done
if [[ ${status} -ne 0 || ${output} != *'Success: 11'* || ${output} != *'Failed:  0'* ]]; then
  printf 'Expected all 11 fixture plugins to be downloaded; got status %s:\n%s\n' "${status}" "${output}" >&2
  exit 1
fi

# A failed release lookup is counted and the remaining plugins are attempted.
export HOME="${tmp}/failed-home"
mkdir "${HOME}"
export fixture_fail=1
output=$(bash "${script}" 2>&1)
if [[ ${output} != *'Success: 0'* || ${output} != *'Failed:  11'* ]]; then
  printf 'Expected all 11 fixture failures to be counted:\n%s\n' "${output}" >&2
  exit 1
fi
