#!/bin/bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

set -euo pipefail

# Resolve paths
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$(dirname "${SCRIPT_DIR}")")"
DEVCONTAINER_DIR="${ROOT_DIR}/.devcontainer"
CACHE_DIR="${DEVCONTAINER_DIR}/cache"
JSON_FILE="${DEVCONTAINER_DIR}/devcontainer.json"

# -----------------------------------------------------------------------------
# Error Handling Documentation
# -----------------------------------------------------------------------------
# Common errors you might encounter:
#
# 1. curl: (56) Failure writing output to destination
#    - This typically means the disk is full (ENOSPC: no space left on device).
#    - The Kotlin VSIX is large (~600MB). Ensure you have at least 1GB free.
#    - Check space with: df -h
#    - Clean Docker builder cache: docker builder prune
#
# 2. ENOSPC: no space left on device
#    - Host filesystem is full.
#    - Docker builds may fail with "write error" or "no space left on device".
# -----------------------------------------------------------------------------

sha256_file() {
    local file="$1"
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "${file}" | awk '{print $1}'
        return
    fi
    if command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "${file}" | awk '{print $1}'
        return
    fi
    echo "Error: No SHA-256 tool found (need sha256sum or shasum)." >&2
    return 1
}

# Check dependencies
if ! command -v jq &>/dev/null; then
    echo "Error: 'jq' is not installed. Please install it to run this script." >&2
    exit 1
fi

# Target Linux container architecture (devcontainer always builds a Linux image).
ARCH="${KOTLIN_LSP_ARCH:-$(uname -m)}"
case "${ARCH}" in
    x86_64 | amd64 | x64)
        PLATFORM="linux-x64"
        CHECKSUM_KEY="KOTLIN_LSP_SHA256_X64"
        ;;
    aarch64 | arm64)
        PLATFORM="linux-aarch64"
        CHECKSUM_KEY="KOTLIN_LSP_SHA256_ARM64"
        ;;
    *)
        echo "Error: Unsupported architecture: ${ARCH}" >&2
        exit 1
        ;;
esac

# Read configuration from devcontainer.json
# Strip full-line // comments (JSONC) before parsing with jq.
STRIPPED_JSON="$(grep -v '^[[:space:]]*//' "${JSON_FILE}")"
VERSION="$(jq -r '.build.args.KOTLIN_LSP_VERSION // empty' <<<"${STRIPPED_JSON}")"
CHECKSUM="$(jq -r --arg key "${CHECKSUM_KEY}" '.build.args[$key] // empty' <<<"${STRIPPED_JSON}")"

if [[ -z "${VERSION}" ]] || [[ -z "${CHECKSUM}" ]]; then
    echo "Error: Could not extract KOTLIN_LSP_VERSION or ${CHECKSUM_KEY} from ${JSON_FILE}" >&2
    exit 1
fi

if [[ "${VERSION}" == 0.253* ]]; then
    FILENAME="kotlin-${VERSION}.vsix"
else
    FILENAME="kotlin-lsp-${VERSION}-${PLATFORM}.vsix"
fi
FILE_PATH="${CACHE_DIR}/${FILENAME}"
URL="https://download-cdn.jetbrains.com/kotlin-lsp/${VERSION}/${FILENAME}"

echo "Configured Version: ${VERSION} (${PLATFORM})"
echo "Target File: ${FILE_PATH}"

# Check if file exists and matches checksum
if [[ -f "${FILE_PATH}" ]]; then
    echo "File exists. Verifying checksum..."
    # sha256_file returns the exit status of the underlying hash pipeline.
    # shellcheck disable=SC2311
    CURRENT_SUM="$(sha256_file "${FILE_PATH}")"
    if [[ "${CURRENT_SUM}" == "${CHECKSUM}" ]]; then
        echo "✅ Cache is valid. No download needed."
        exit 0
    else
        echo "⚠️  Checksum mismatch! Cached file is invalid."
        echo "Expected: ${CHECKSUM}"
        echo "Found:    ${CURRENT_SUM}"
        rm -f "${FILE_PATH}"
    fi
fi

# Download
echo "⬇️  Downloading from ${URL}..."
mkdir -p "${CACHE_DIR}"

# Capture curl exit code to warn about disk space
set +e
curl -fSL -o "${FILE_PATH}" "${URL}"
CURL_EXIT=$?
set -e

if [[ "${CURL_EXIT}" -ne 0 ]]; then
    echo "❌ Download failed with exit code ${CURL_EXIT}." >&2
    if [[ "${CURL_EXIT}" -eq 56 ]] || [[ "${CURL_EXIT}" -eq 23 ]]; then
        echo "⚠️  Possible Cause: Disk Full (ENOSPC)." >&2
        echo "   - Please check your available disk space." >&2
        echo "   - Try running: docker system prune -a" >&2
    fi
    rm -f "${FILE_PATH}"
    exit "${CURL_EXIT}"
fi

# Verify again
echo "Verifying checksum..."
# sha256_file returns the exit status of the underlying hash pipeline.
# shellcheck disable=SC2311
CURRENT_SUM="$(sha256_file "${FILE_PATH}")"
if [[ "${CURRENT_SUM}" == "${CHECKSUM}" ]]; then
    echo "✅ Download successful and verified."
else
    echo "❌ Download corrupted." >&2
    rm -f "${FILE_PATH}"
    exit 1
fi
