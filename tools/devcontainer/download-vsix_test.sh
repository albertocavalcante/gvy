#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

set -euo pipefail

script_dir=$(dirname -- "${BASH_SOURCE[0]}")
script_dir=$(cd -- "${script_dir}" && pwd)
repo_root=$(cd -- "${script_dir}/../.." && pwd)
real_config="${repo_root}/.devcontainer/devcontainer.json"

test_dir=$(mktemp -d)
trap 'rm -rf "${test_dir}"' EXIT

stripped_real=$(grep -v '^[[:space:]]*//' "${real_config}")
real_version=$(jq -r '.build.args.KOTLIN_LSP_VERSION // empty' <<<"${stripped_real}")
real_sha_x64=$(jq -r '.build.args.KOTLIN_LSP_SHA256_X64 // empty' <<<"${stripped_real}")
real_sha_arm64=$(jq -r '.build.args.KOTLIN_LSP_SHA256_ARM64 // empty' <<<"${stripped_real}")

if [[ -z "${real_version}" || -z "${real_sha_x64}" || -z "${real_sha_arm64}" ]]; then
    echo 'Real devcontainer.json is missing expected KOTLIN_LSP_* build args.' >&2
    exit 1
fi

setup_case() {
    local case_dir="$1"
    mkdir -p "${case_dir}/tools/devcontainer" "${case_dir}/.devcontainer/cache" "${case_dir}/bin"
    cp "${script_dir}/download-vsix.sh" "${case_dir}/tools/devcontainer/download-vsix.sh"
    cp "${real_config}" "${case_dir}/.devcontainer/devcontainer.json"
}

# 1. Checksum failure preserves the cached VSIX and does not invoke curl.
case1="${test_dir}/checksum-error"
setup_case "${case1}"
printf 'cached content\n' >"${case1}/.devcontainer/cache/kotlin-lsp-${real_version}-linux-x64.vsix"
cat >"${case1}/bin/sha256sum" <<'STUB'
#!/bin/sh
echo 'simulated checksum error' >&2
exit 1
STUB
cat >"${case1}/bin/curl" <<'STUB'
#!/bin/sh
: "${VSIX_TEST_MARKER:?}"
touch "${VSIX_TEST_MARKER}"
exit 1
STUB
chmod +x "${case1}/bin/sha256sum" "${case1}/bin/curl"
if PATH="${case1}/bin:${PATH}" KOTLIN_LSP_ARCH=x86_64 VSIX_TEST_MARKER="${case1}/curl-called" \
    "${BASH}" "${case1}/tools/devcontainer/download-vsix.sh" >"${case1}/out" 2>&1; then
    echo 'Checksum failure must stop the download.' >&2
    exit 1
fi
if [[ ! -f "${case1}/.devcontainer/cache/kotlin-lsp-${real_version}-linux-x64.vsix" || -e "${case1}/curl-called" ]]; then
    echo 'Checksum failure removed the cache or attempted a download.' >&2
    exit 1
fi
echo 'ok - checksum errors preserve the cached VSIX'

# 2. Downloads the exact arch-specific file and checksum against the real devcontainer.json.
for pair in "x86_64:linux-x64:${real_sha_x64}" "arm64:linux-aarch64:${real_sha_arm64}"; do
    IFS=':' read -r arch platform expected_sha <<<"${pair}"
    case_dir="${test_dir}/real-${arch}"
    setup_case "${case_dir}"
    cat >"${case_dir}/bin/curl" <<'STUB'
#!/bin/sh
: "${VSIX_URL_LOG:?}"
out=""
url=""
while [ "$#" -gt 0 ]; do
    case "$1" in
        -o) out="$2"; shift 2 ;;
        http://*|https://*) url="$1"; shift ;;
        *) shift ;;
    esac
done
printf '%s\n' "${url}" >"${VSIX_URL_LOG}"
printf 'downloaded payload\n' >"${out}"
STUB
    cat >"${case_dir}/bin/sha256sum" <<'STUB'
#!/bin/sh
printf '%s  %s\n' "${VSIX_EXPECTED_SHA:?}" "$1"
STUB
    chmod +x "${case_dir}/bin/curl" "${case_dir}/bin/sha256sum"
    PATH="${case_dir}/bin:${PATH}" KOTLIN_LSP_ARCH="${arch}" \
        VSIX_URL_LOG="${case_dir}/url.txt" VSIX_EXPECTED_SHA="${expected_sha}" \
        "${BASH}" "${case_dir}/tools/devcontainer/download-vsix.sh" >"${case_dir}/out" 2>&1
    expected_file="kotlin-lsp-${real_version}-${platform}.vsix"
    expected_url="https://download-cdn.jetbrains.com/kotlin-lsp/${real_version}/${expected_file}"
    actual_url=$(cat "${case_dir}/url.txt")
    if [[ "${actual_url}" != "${expected_url}" ]]; then
        echo "Unexpected download URL for ${arch}: ${actual_url}" >&2
        exit 1
    fi
    if [[ ! -f "${case_dir}/.devcontainer/cache/${expected_file}" ]]; then
        echo "Expected cached VSIX missing for ${arch}: ${expected_file}" >&2
        exit 1
    fi
    echo "ok - real devcontainer.json resolves ${arch} -> ${expected_file}"
done

# 3. Stale key name (KOTLIN_LSP_SHA256 instead of KOTLIN_LSP_SHA256_X64) must fail.
case3="${test_dir}/stale-key"
setup_case "${case3}"
sed 's/"KOTLIN_LSP_SHA256_X64"/"KOTLIN_LSP_SHA256"/' "${real_config}" >"${case3}/.devcontainer/devcontainer.json"
if KOTLIN_LSP_ARCH=x86_64 "${BASH}" "${case3}/tools/devcontainer/download-vsix.sh" >"${case3}/out" 2>&1; then
    echo 'Stale KOTLIN_LSP_SHA256 key must fail against real schema expectations.' >&2
    exit 1
fi
grep -Fq 'KOTLIN_LSP_SHA256_X64' "${case3}/out"
echo 'ok - stale config key fails cleanly'

# 4. Works without sha256sum on PATH by falling back to shasum -a 256.
case4="${test_dir}/shasum-fallback"
setup_case "${case4}"
# Build a minimal PATH that intentionally excludes sha256sum.
for tool in jq grep awk rm mkdir uname dirname; do
    tool_path=$(command -v "${tool}")
    ln -s "${tool_path}" "${case4}/bin/${tool}"
done
cat >"${case4}/bin/shasum" <<'STUB'
#!/bin/sh
if [ "$1" != "-a" ] || [ "$2" != "256" ]; then
    echo "unexpected shasum args: $*" >&2
    exit 1
fi
printf '%s  %s\n' "${VSIX_EXPECTED_SHA:?}" "$3"
STUB
chmod +x "${case4}/bin/shasum"
printf 'cached payload\n' >"${case4}/.devcontainer/cache/kotlin-lsp-${real_version}-linux-aarch64.vsix"
PATH="${case4}/bin" KOTLIN_LSP_ARCH=arm64 VSIX_EXPECTED_SHA="${real_sha_arm64}" \
    "${BASH}" "${case4}/tools/devcontainer/download-vsix.sh" >"${case4}/out" 2>&1
grep -Fq 'Cache is valid' "${case4}/out"
echo 'ok - works without sha256sum via shasum -a 256 fallback'
