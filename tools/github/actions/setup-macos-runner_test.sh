#!/usr/bin/env bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

set -euo pipefail

script_dir=$(dirname -- "${BASH_SOURCE[0]}")
script_dir=$(cd -- "${script_dir}" && pwd)
test_dir=$(mktemp -d)
trap 'rm -rf "${test_dir}"' EXIT
mkdir -p "${test_dir}/tools/github/actions" "${test_dir}/bin"
cp "${script_dir}/setup-macos-runner.sh" "${test_dir}/tools/github/actions/setup-macos-runner.sh"
cat >"${test_dir}/bin/curl" <<'STUB'
#!/bin/sh
: "${RUNNER_TEST_FILENAME:?}" "${RUNNER_TEST_MARKER:?}"
case "$*" in
    *api.github.com*)
        printf '{"assets":[{"name":"%s","digest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]}\n' "${RUNNER_TEST_FILENAME}"
        exit 22
        ;;
    *) touch "${RUNNER_TEST_MARKER}"; exit 1 ;;
esac
STUB
chmod +x "${test_dir}/bin/curl"
arch=$(uname -m)
case "${arch}" in
    arm64) runner_arch=arm64 ;;
    x86_64) runner_arch=x64 ;;
    *)
        echo 'Unsupported test architecture' >&2
        exit 1
        ;;
esac
export PATH="${test_dir}/bin:${PATH}"
export RUNNER_TEST_FILENAME="actions-runner-osx-${runner_arch}-2.329.0.tar.gz"
export RUNNER_TEST_MARKER="${test_dir}/download-called"
if printf 'n\n' | "${BASH}" "${test_dir}/tools/github/actions/setup-macos-runner.sh" --no-svc --name test --dir "${test_dir}/runner" test-token >"${test_dir}/out" 2>&1; then
    echo 'Failed checksum lookup must not continue without confirmation.' >&2
    exit 1
fi
if [[ -e "${RUNNER_TEST_MARKER}" ]]; then
    echo 'Download started after a failed checksum lookup.' >&2
    exit 1
fi
grep -Fq 'Could not fetch checksum' "${test_dir}/out"
echo 'Runner download does not trust output from a failed checksum lookup.'

# 2. Failed download stops the script and leaves no archive in the cache.
fail_dir="${test_dir}/download-fail"
mkdir -p "${fail_dir}/tools/github/actions" "${fail_dir}/bin"
cp "${script_dir}/setup-macos-runner.sh" "${fail_dir}/tools/github/actions/setup-macos-runner.sh"
cat >"${fail_dir}/bin/curl" <<'STUB'
#!/bin/sh
: "${RUNNER_TEST_FILENAME:?}"
case "$*" in
    *api.github.com*)
        printf '{"assets":[{"name":"%s","digest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]}\n' "${RUNNER_TEST_FILENAME}"
        exit 0
        ;;
esac
has_fail_flag=false
out=""
for arg in "$@"; do
    case "${arg}" in
        -*f*) has_fail_flag=true ;;
    esac
done
while [ "$#" -gt 0 ]; do
    if [ "$1" = "-o" ]; then out="$2"; shift 2; continue; fi
    shift
done
if [ "${has_fail_flag}" != "true" ]; then
    echo 'curl missing -f flag' >&2
    exit 99
fi
printf '<html>404 Not Found</html>\n' >"${out}"
exit 22
STUB
chmod +x "${fail_dir}/bin/curl"
if PATH="${fail_dir}/bin:${PATH}" "${BASH}" "${fail_dir}/tools/github/actions/setup-macos-runner.sh" \
    --no-svc --name mac --dir "${fail_dir}/r" test-token >"${fail_dir}/out" 2>&1; then
    echo 'Failed download must stop setup-macos-runner.sh.' >&2
    exit 1
fi
if [[ -e "${fail_dir}/.github/.cache/runners/${RUNNER_TEST_FILENAME}" ]]; then
    echo 'Failed download left a file in the runner cache.' >&2
    exit 1
fi
echo 'Failed runner download stops and leaves no cached archive.'

# 3. --count 2 --name mac --dir <path> produces two distinct names/folders and registers for gvy.
multi_dir="${test_dir}/multi"
mkdir -p "${multi_dir}/tools/github/actions" "${multi_dir}/bin" "${multi_dir}/archive-src"
cp "${script_dir}/setup-macos-runner.sh" "${multi_dir}/tools/github/actions/setup-macos-runner.sh"
cat >"${multi_dir}/archive-src/config.sh" <<'STUB'
#!/bin/sh
: "${RUNNER_CONFIG_LOG:?}"
printf '%s|%s\n' "${PWD}" "$*" >>"${RUNNER_CONFIG_LOG}"
STUB
chmod +x "${multi_dir}/archive-src/config.sh"
tar -czf "${multi_dir}/${RUNNER_TEST_FILENAME}" -C "${multi_dir}/archive-src" config.sh
archive_sha=$(shasum -a 256 "${multi_dir}/${RUNNER_TEST_FILENAME}" | awk '{print $1}')
cat >"${multi_dir}/bin/curl" <<'STUB'
#!/bin/sh
: "${RUNNER_TEST_FILENAME:?}" "${RUNNER_TEST_SHA:?}" "${RUNNER_TEST_TARBALL:?}"
case "$*" in
    *api.github.com*)
        printf '{"assets":[{"name":"%s","digest":"sha256:%s"}]}\n' "${RUNNER_TEST_FILENAME}" "${RUNNER_TEST_SHA}"
        exit 0
        ;;
esac
out=""
while [ "$#" -gt 0 ]; do
    if [ "$1" = "-o" ]; then out="$2"; shift 2; continue; fi
    shift
done
cp "${RUNNER_TEST_TARBALL}" "${out}"
STUB
chmod +x "${multi_dir}/bin/curl"
PATH="${multi_dir}/bin:${PATH}" \
    RUNNER_TEST_SHA="${archive_sha}" \
    RUNNER_TEST_TARBALL="${multi_dir}/${RUNNER_TEST_FILENAME}" \
    RUNNER_CONFIG_LOG="${multi_dir}/config.log" \
    "${BASH}" "${multi_dir}/tools/github/actions/setup-macos-runner.sh" \
    --no-svc --count 2 --name mac --dir "${multi_dir}/r" test-token >"${multi_dir}/out" 2>&1

[[ -d "${multi_dir}/r-1" && -d "${multi_dir}/r-2" ]]
[[ ! -e "${multi_dir}/r" ]]
grep -Fq -- "--name mac-1 " "${multi_dir}/config.log"
grep -Fq -- "--name mac-2 " "${multi_dir}/config.log"
grep -Fq -- "--url https://github.com/albertocavalcante/gvy " "${multi_dir}/config.log"
grep -Fq -- "groovy-lsp" "${multi_dir}/config.log"
echo 'Multi-runner setup uses distinct names/folders and registers against gvy.'
