#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

set -euo pipefail

script_dir=$(dirname -- "${BASH_SOURCE[0]}")
script_dir=$(cd -- "${script_dir}" && pwd)
test_dir=$(mktemp -d)
trap 'rm -rf "${test_dir}"' EXIT
mkdir -p "${test_dir}/tools/editor" "${test_dir}/.devcontainer" "${test_dir}/bin"
cp "${script_dir}/install-kotlin-lsp" "${test_dir}/tools/editor/install-kotlin-lsp"
cat >"${test_dir}/bin/curl" <<'STUB'
#!/bin/sh
case "$*" in
    *.sha256*) printf 'untrusted\n'; exit 22 ;;
esac
while [ "$#" -gt 0 ]; do
    if [ "$1" = -o ]; then shift; printf 'payload\n' > "$1"; exit 0; fi
    shift
done
exit 1
STUB
cat >"${test_dir}/bin/sha256sum" <<'STUB'
#!/bin/sh
printf 'untrusted  file\n'
STUB
cat >"${test_dir}/bin/test-editor" <<'STUB'
#!/bin/sh
: "${LSP_TEST_MARKER:?}"
touch "${LSP_TEST_MARKER}"
STUB
chmod +x "${test_dir}/bin/curl" "${test_dir}/bin/sha256sum" "${test_dir}/bin/test-editor"
export PATH="${test_dir}/bin:${PATH}"
export LSP_TEST_MARKER="${test_dir}/installed"
if "${BASH}" "${test_dir}/tools/editor/install-kotlin-lsp" --version 1.2.3 --no-update-config test-editor >"${test_dir}/out" 2>&1; then
    echo 'A failed checksum fetch must fail the install.' >&2
    exit 1
fi
if [[ -e "${LSP_TEST_MARKER}" ]]; then
    echo 'The editor was invoked despite a failed checksum fetch.' >&2
    exit 1
fi
echo 'A failed checksum fetch cannot install an extension.'

# Verify checksum verification succeeds without sha256sum by falling back to shasum -a 256.
fallback_dir="${test_dir}/fallback"
mkdir -p "${fallback_dir}/tools/editor" "${fallback_dir}/.devcontainer" "${fallback_dir}/bin"
cp "${script_dir}/install-kotlin-lsp" "${fallback_dir}/tools/editor/install-kotlin-lsp"
for tool in jq awk sed uname dirname mkdir rm; do
    tool_path=$(command -v "${tool}")
    ln -s "${tool_path}" "${fallback_dir}/bin/${tool}"
done
cat >"${fallback_dir}/bin/curl" <<'STUB'
#!/bin/sh
case "$*" in
    *.sha256*) printf 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa  file.vsix\n'; exit 0 ;;
esac
while [ "$#" -gt 0 ]; do
    if [ "$1" = -o ]; then shift; printf 'payload\n' > "$1"; exit 0; fi
    shift
done
exit 1
STUB
cat >"${fallback_dir}/bin/shasum" <<'STUB'
#!/bin/sh
if [ "$1" != "-a" ] || [ "$2" != "256" ]; then
    echo "unexpected shasum args: $*" >&2
    exit 1
fi
printf 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa  %s\n' "$3"
STUB
cat >"${fallback_dir}/bin/test-editor" <<'STUB'
#!/bin/sh
: "${LSP_FALLBACK_MARKER:?}"
: >"${LSP_FALLBACK_MARKER}"
STUB
chmod +x "${fallback_dir}/bin/curl" "${fallback_dir}/bin/shasum" "${fallback_dir}/bin/test-editor"
PATH="${fallback_dir}/bin" LSP_FALLBACK_MARKER="${fallback_dir}/installed" \
    "${BASH}" "${fallback_dir}/tools/editor/install-kotlin-lsp" --version 261.13587.0 --no-update-config test-editor >"${fallback_dir}/out" 2>&1
if [[ ! -e "${fallback_dir}/installed" ]]; then
    echo 'Install did not complete via shasum fallback.' >&2
    exit 1
fi
echo 'Install succeeds without sha256sum via shasum -a 256 fallback.'
