#!/bin/bash
# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

#
# Jenkins GDSL Extraction Script
#
# Starts a Jenkins container, waits for it to be ready, then extracts
# GDSL metadata from the /pipeline-syntax/gdsl endpoint.
#
# Usage:
#   ./extract.sh [output_dir]
#
# Output:
#   output_dir/gdsl-output.groovy  - Raw GDSL from Jenkins
#   output_dir/globals-output.html - Global variables reference
#   output_dir/metadata.json       - Parsed JSON metadata

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONTAINER_NAME="jenkins-gdsl-extractor"
JENKINS_PORT=8888
MAX_WAIT_SECONDS=300
# Additional wait time for Pipeline Syntax plugin after Jenkins core is ready
MAX_PLUGIN_WAIT_SECONDS=180

# Colors for output
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m' # No Color

log_info() {
    echo -e "${GREEN}[INFO]${NC} $1"
}

log_warn() {
    echo -e "${YELLOW}[WARN]${NC} $1"
}

log_error() {
    echo -e "${RED}[ERROR]${NC} $1"
}

sha256_file() {
    local file="$1"
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "${file}" | awk '{print $1}'
        return 0
    fi
    if command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "${file}" | awk '{print $1}'
        return 0
    fi
    log_error "No SHA-256 tool found (need sha256sum or shasum)"
    return 1
}

# Count fixed-string matches in a file without tripping pipefail or duplicating "0".
count_matches() {
    local pattern="$1"
    local file="$2"
    local count
    count=$(grep -Fc -- "${pattern}" "${file}" 2>/dev/null || true)
    printf '%s\n' "${count:-0}"
}

# Extract the X-Jenkins header value from HTTP response headers (case-insensitive).
# Never fails under set -euo pipefail when the header is missing.
extract_jenkins_version_from_headers() {
    awk '
        {
            line = $0
            sub(/\r$/, "", line)
            if (tolower(line) ~ /^[[:space:]]*x-jenkins[[:space:]]*:/) {
                sub(/^[[:space:]]*[^:]+:[[:space:]]*/, "", line)
                sub(/[[:space:]]+$/, "", line)
                if (length(line) > 0) {
                    version = line
                }
            }
        }
        END {
            if (version != "") {
                print version
            }
        }
    '
}

# Extract a Jenkins version token from `jenkins.war --version` output.
extract_jenkins_version_from_war_output() {
    awk '
        {
            line = $0
            sub(/\r$/, "", line)
            sub(/^[[:space:]]+/, "", line)
            sub(/[[:space:]]+$/, "", line)
            if (line ~ /^[0-9]+\.[0-9]+(\.[0-9]+)*([._-][A-Za-z0-9]+)*$/) {
                print line
                exit
            }
        }
    '
}

# Extract the top-level <version> value from Jenkins config.xml.
extract_jenkins_version_from_config_xml() {
    awk '
        /<version>[^<]+<\/version>/ {
            line = $0
            sub(/^.*<version>[[:space:]]*/, "", line)
            sub(/[[:space:]]*<\/version>.*$/, "", line)
            sub(/\r$/, "", line)
            if (length(line) > 0) {
                print line
                exit
            }
        }
    '
}

# Detect the running Jenkins version using HTTP headers, then container fallbacks.
# Always prints a non-empty value (defaulting to "unknown") and never aborts extraction.
detect_jenkins_version() {
    local jenkins_url="$1"
    local container_name="$2"
    local headers version war_output config_xml

    # 1. Probe /api/json headers (already verified reachable during startup)
    headers=$(curl -s -D - -o /dev/null "${jenkins_url}/api/json" 2>/dev/null || true)
    # Header parser intentionally handles missing values and always exits 0.
    # shellcheck disable=SC2311
    version=$(extract_jenkins_version_from_headers <<<"${headers}")
    if [[ -n "${version}" ]]; then
        printf '%s\n' "${version}"
        return 0
    fi

    # 2. Fallback to HEAD / headers
    headers=$(curl -s -I "${jenkins_url}/" 2>/dev/null || true)
    # Header parser intentionally handles missing values and always exits 0.
    # shellcheck disable=SC2311
    version=$(extract_jenkins_version_from_headers <<<"${headers}")
    if [[ -n "${version}" ]]; then
        printf '%s\n' "${version}"
        return 0
    fi

    # 3. Fallback to jenkins.war --version inside the running container
    war_output=$(docker exec "${container_name}" java -jar /usr/share/jenkins/jenkins.war --version 2>/dev/null || true)
    # Version parser intentionally handles empty output and always exits 0.
    # shellcheck disable=SC2311
    version=$(extract_jenkins_version_from_war_output <<<"${war_output}")
    if [[ -n "${version}" ]]; then
        printf '%s\n' "${version}"
        return 0
    fi

    # 4. Fallback to /var/jenkins_home/config.xml inside the running container
    config_xml=$(docker exec "${container_name}" cat /var/jenkins_home/config.xml 2>/dev/null || true)
    # XML parser intentionally handles empty output and always exits 0.
    # shellcheck disable=SC2311
    version=$(extract_jenkins_version_from_config_xml <<<"${config_xml}")
    if [[ -n "${version}" ]]; then
        printf '%s\n' "${version}"
        return 0
    fi

    log_warn "Could not determine Jenkins version from HTTP headers or container; defaulting to 'unknown'" >&2
    printf 'unknown\n'
}

# Check if content is valid GDSL (starts with // comment, not HTML)
is_valid_gdsl() {
    local content="$1"
    # Trim leading whitespace (GDSL may start with newlines)
    content="${content#"${content%%[![:space:]]*}"}"
    # Valid GDSL starts with "//" (Groovy comment) not "<" (HTML)
    if [[ "${content}" == //* ]]; then
        return 0
    fi
    return 1
}

# Wait for the GDSL endpoint to return actual GDSL content
wait_for_gdsl_endpoint() {
    local max_seconds=$1
    local seconds_waited=0

    log_info "Waiting for Pipeline Syntax plugin to initialize (max ${max_seconds}s)..."

    while [[ "${seconds_waited}" -lt "${max_seconds}" ]]; do
        # Fetch the GDSL endpoint
        local response
        response=$(curl -s "http://localhost:${JENKINS_PORT}/pipeline-syntax/gdsl" 2>/dev/null || echo "")

        # Check if we got valid GDSL content
        # The validator uses explicit conditional returns.
        # shellcheck disable=SC2310
        if is_valid_gdsl "${response}"; then
            log_info "Pipeline Syntax plugin ready after ${seconds_waited}s"
            return 0
        fi

        sleep 5
        seconds_waited=$((seconds_waited + 5))
        echo -n "."
    done
    echo ""
    return 1
}

cleanup() {
    log_info "Cleaning up..."
    docker stop "${CONTAINER_NAME}" 2>/dev/null || true
    docker rm "${CONTAINER_NAME}" 2>/dev/null || true
}

main() {
    local output_dir="${1:-${SCRIPT_DIR}/output}"

    # Set trap for cleanup
    trap cleanup EXIT

    # Create output directory and resolve to an absolute path so relative paths
    # stay valid regardless of the caller's or Gradle's working directory.
    mkdir -p -- "${output_dir}"
    output_dir="$(CDPATH='' cd -- "${output_dir}" && pwd)"

    # Build the image if needed
    log_info "Building Jenkins extractor image..."
    docker build \
        --build-arg "JENKINS_TAG=${JENKINS_TAG:-lts-jdk21}" \
        -t jenkins-extractor \
        "${SCRIPT_DIR}"

    # Remove any existing container
    docker rm -f "${CONTAINER_NAME}" 2>/dev/null || true

    # Start Jenkins
    log_info "Starting Jenkins container..."
    docker run -d \
        --name "${CONTAINER_NAME}" \
        -p "${JENKINS_PORT}:8080" \
        jenkins-extractor

    # Phase 1: Wait for Jenkins core to be ready
    log_info "Waiting for Jenkins core to start (max ${MAX_WAIT_SECONDS}s)..."
    local seconds_waited=0
    while [[ "${seconds_waited}" -lt "${MAX_WAIT_SECONDS}" ]]; do
        if curl -s "http://localhost:${JENKINS_PORT}/api/json" >/dev/null 2>&1; then
            log_info "Jenkins core ready after ${seconds_waited}s"
            break
        fi
        sleep 5
        seconds_waited=$((seconds_waited + 5))
        echo -n "."
    done
    echo ""

    if [[ "${seconds_waited}" -ge "${MAX_WAIT_SECONDS}" ]]; then
        log_error "Jenkins failed to start within ${MAX_WAIT_SECONDS}s"
        docker logs "${CONTAINER_NAME}"
        exit 1
    fi

    # Phase 2: Wait for Pipeline Syntax plugin to be ready
    # The /pipeline-syntax/gdsl endpoint is provided by the workflow-cps plugin
    # and may take additional time to initialize after Jenkins core is ready
    # Polling failures are handled explicitly by the caller.
    # shellcheck disable=SC2310
    if ! wait_for_gdsl_endpoint "${MAX_PLUGIN_WAIT_SECONDS}"; then
        log_error "Pipeline Syntax plugin failed to initialize within ${MAX_PLUGIN_WAIT_SECONDS}s"
        log_error "This may indicate the workflow-cps plugin is not installed or failed to load"
        docker logs "${CONTAINER_NAME}" | tail -100
        exit 1
    fi

    # Extract GDSL with validation
    log_info "Extracting GDSL..."
    local gdsl_content
    gdsl_content=$(curl -s "http://localhost:${JENKINS_PORT}/pipeline-syntax/gdsl")

    # Validate the content is actual GDSL, not HTML error page
    # The validator uses explicit conditional returns.
    # shellcheck disable=SC2310
    if ! is_valid_gdsl "${gdsl_content}"; then
        log_error "Extracted content is not valid GDSL (possibly HTML error page)"
        log_error "First 200 characters: ${gdsl_content:0:200}"
        exit 1
    fi

    # Save the validated GDSL
    echo "${gdsl_content}" >"${output_dir}/gdsl-output.groovy"
    log_info "GDSL saved to ${output_dir}/gdsl-output.groovy"

    # Count extracted methods for validation
    local method_count
    # count_matches handles zero matches internally and always returns a single integer.
    # shellcheck disable=SC2311
    method_count=$(count_matches "method(name:" "${output_dir}/gdsl-output.groovy")
    log_info "Extracted ${method_count} method definitions"

    if [[ "${method_count}" -lt 5 ]]; then
        log_warn "Unusually low method count (${method_count}). GDSL may be incomplete."
    fi

    # Extract globals reference with validation
    log_info "Extracting globals reference..."
    local globals_content
    globals_content=$(curl -s "http://localhost:${JENKINS_PORT}/pipeline-syntax/globals") || globals_content=""

    # Check if globals is actual HTML content (should contain <html or <!DOCTYPE)
    if [[ "${globals_content}" == *"<html"* ]] || [[ "${globals_content}" == *"<!DOCTYPE"* ]]; then
        # Check it is not the "Jenkins is starting" page
        if [[ "${globals_content}" == *"Jenkins is getting ready"* ]]; then
            log_warn "Globals endpoint returned startup page, skipping"
        else
            echo "${globals_content}" >"${output_dir}/globals-output.html"
            log_info "Globals saved to ${output_dir}/globals-output.html"
        fi
    else
        log_warn "Globals endpoint did not return HTML content, skipping"
    fi

    # Get Jenkins version
    local jenkins_version
    # detect_jenkins_version handles missing headers and probe failures internally.
    # shellcheck disable=SC2311
    jenkins_version=$(detect_jenkins_version "http://localhost:${JENKINS_PORT}" "${CONTAINER_NAME}")
    log_info "Jenkins version: ${jenkins_version}"

    # Count properties for metadata
    local property_count
    # count_matches handles zero matches internally and always returns a single integer.
    # shellcheck disable=SC2311
    property_count=$(count_matches "property(name:" "${output_dir}/gdsl-output.groovy")

    # Create deterministic extraction metadata (used by the converter + audit trail)
    # sha256_file uses explicit return codes rather than relying on set -e.
    # shellcheck disable=SC2311
    PLUGINS_MANIFEST_SHA256=$(sha256_file "${SCRIPT_DIR}/plugins.txt")
    # sha256_file uses explicit return codes rather than relying on set -e.
    # shellcheck disable=SC2311
    GDSL_SHA256=$(sha256_file "${output_dir}/gdsl-output.groovy")
    EXTRACTED_AT="${EXTRACTED_AT:-1970-01-01T00:00:00Z}"

    export PLUGINS_MANIFEST_SHA256
    export GDSL_SHA256
    export EXTRACTED_AT

    cat >"${output_dir}/extraction-info.json" <<EOF
{
    "jenkinsVersion": "${jenkins_version}",
    "extractedAt": "${EXTRACTED_AT}",
    "pluginsManifestSha256": "${PLUGINS_MANIFEST_SHA256}",
    "gdslSha256": "${GDSL_SHA256}",
    "extractorVersion": "1.0.0",
    "statistics": {
        "methodCount": ${method_count},
        "propertyCount": ${property_count}
    }
}
EOF

    log_info "Extraction complete!"
    log_info "Output files:"
    ls -la "${output_dir}"

    # Validate extraction was successful
    if [[ "${method_count}" -gt 0 ]]; then
        log_info "SUCCESS: Extracted ${method_count} methods and ${property_count} properties"
    else
        log_error "FAILURE: No methods extracted. Check Jenkins logs for errors."
        docker logs "${CONTAINER_NAME}" | tail -50
        exit 1
    fi

    log_info ""
    log_info "Converting GDSL to JSON..."

    local repo_root json_output_dir
    repo_root="$(cd "${SCRIPT_DIR}/../.." && pwd)"
    json_output_dir="${output_dir}/json"
    mkdir -p "${json_output_dir}"

    "${repo_root}/gradlew" -p "${repo_root}" :tools:jenkins-extractor:convertGdsl \
        -PgdslFile="${output_dir}/gdsl-output.groovy" \
        -PoutputDir="${json_output_dir}" \
        -PjenkinsVersion="${jenkins_version}" \
        -PpluginId="jenkins" \
        -PpluginVersion="${jenkins_version}" \
        -PpluginDisplayName="Jenkins (combined)" \
        --console=plain

    log_info "JSON written to ${json_output_dir}/jenkins.json"
}

# Sourced by unit tests: do not run when imported.
if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
    main "$@"
fi
