#!/usr/bin/env bash
#
# Reproducible packaging script for NIAP lab resubmission (app-level library track).
#
# Usage:
#   tools/package-submission.sh [--allow-dirty] [outdir]
#
# Defaults:
#   outdir = dist/<yyyyMMdd>

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

ALLOW_DIRTY=false
OUT_DIR_ARG=""

usage() {
    cat <<EOF
Usage: $(basename "$0") [--allow-dirty] [outdir]

Builds the app-level NIAP library and test APKs with -PskipTestbedCopy=true,
packages niap-android-cert-ext.zip and niap-cert-lib-release.zip, copies built
artifacts alongside, and writes MANIFEST.txt and SHA256SUMS.

Options:
  --allow-dirty   Allow packaging when the git working tree has uncommitted changes.
  -h, --help      Show this help message and exit.

Arguments:
  outdir          Output directory (default: dist/<yyyyMMdd>).
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --allow-dirty)
            ALLOW_DIRTY=true
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        -*)
            echo "Error: unknown option: $1" >&2
            usage >&2
            exit 1
            ;;
        *)
            if [[ -n "$OUT_DIR_ARG" ]]; then
                echo "Error: unexpected extra argument: $1" >&2
                usage >&2
                exit 1
            fi
            OUT_DIR_ARG="$1"
            shift
            ;;
    esac
done

cd "$REPO_ROOT"

# 1. Verify git cleanliness unless --allow-dirty is specified
GIT_STATUS="$(git status --porcelain)"
if [[ -n "$GIT_STATUS" && "$ALLOW_DIRTY" != "true" ]]; then
    echo "Error: git working tree is dirty. Commit or stash changes, or pass --allow-dirty." >&2
    echo "$GIT_STATUS" >&2
    exit 1
fi

TREE_STATE="clean"
if [[ -n "$GIT_STATUS" ]]; then
    TREE_STATE="dirty (--allow-dirty)"
fi

# 2. Run non-SDK (hidden) platform API guards before building artifacts
echo "==> Running static hidden-API check..."
"${SCRIPT_DIR}/check-no-hidden-api.sh"

echo "==> Running Android Lint hidden-API guard (-PskipTestbedCopy=true)..."
./gradlew --console=plain -PskipTestbedCopy=true \
    :cert-lib:lintDebug \
    :validator-test-app:lintStrictDebug \
    :cert-manager:lintDebug \
    :cert-test-app:lintDebug

# 3. Resolve output directory
DATE_STAMP="$(date +%Y%m%d)"
if [[ -z "$OUT_DIR_ARG" ]]; then
    OUT_DIR="${REPO_ROOT}/dist/${DATE_STAMP}"
elif [[ "$OUT_DIR_ARG" = /* ]]; then
    OUT_DIR="$OUT_DIR_ARG"
else
    OUT_DIR="${REPO_ROOT}/${OUT_DIR_ARG}"
fi

mkdir -p "$OUT_DIR"

echo "==> Packaging NIAP app-level submission into: ${OUT_DIR}"

# 4. Build artifacts and run cert-lib unit tests without copying APKs to testbed-core
echo "==> Running Gradle build & unit tests (-PskipTestbedCopy=true)..."
./gradlew --console=plain -PskipTestbedCopy=true \
    :cert-lib:testDebugUnitTest \
    :cert-lib:assembleRelease \
    :validator-test-app:assembleStrictDebug \
    :validator-test-app:assembleRelaxedDebug \
    :cert-manager:assembleDebug \
    :cert-test-app:assembleDebug

# 4. Locate and verify built artifacts
AAR_SRC="${REPO_ROOT}/cert-lib/build/outputs/aar/cert-lib-release.aar"
VALIDATOR_STRICT_APK="${REPO_ROOT}/validator-test-app/build/outputs/apk/strict/debug/validator-test-app-strict-debug.apk"
VALIDATOR_RELAXED_APK="${REPO_ROOT}/validator-test-app/build/outputs/apk/relaxed/debug/validator-test-app-relaxed-debug.apk"
CERT_MANAGER_APK="${REPO_ROOT}/cert-manager/build/outputs/apk/debug/cert-manager-debug.apk"
CERT_TEST_APP_APK="${REPO_ROOT}/cert-test-app/build/outputs/apk/debug/cert-test-app-debug.apk"

for artifact in \
    "$AAR_SRC" \
    "$VALIDATOR_STRICT_APK" \
    "$VALIDATOR_RELAXED_APK" \
    "$CERT_MANAGER_APK" \
    "$CERT_TEST_APP_APK"; do
    if [[ ! -f "$artifact" ]]; then
        echo "Error: expected build artifact not found: $artifact" >&2
        exit 1
    fi
done

# 5. Stage source zips in a temporary directory
STAGE_DIR="$(mktemp -d)"
trap 'rm -rf "$STAGE_DIR"' EXIT

# Exclude platform-level modules and local/build/IDE/packaging files from git ls-files
filter_app_level_sources() {
    git ls-files | LC_ALL=C sort | grep -Ev \
        '^(poc_patch_for_26q2/|cert-manager-system/|cert-testapp-system/|strict-browser-app/|poc-design/|dist/|\.idea/|\.gradle/|\.claude/|\.kotlin/|build/|[^/]+/build/|local\.properties$|\.DS_Store$|.*\.iml$|.*\.jks$|.*\.hprof$|\.env$|adb_key\..*|.*\.log$|.*\.class$)'
}

# 5a. niap-android-cert-ext.zip (top folder: niap-android-cert-ext/)
FULL_STAGE="${STAGE_DIR}/niap-android-cert-ext"
mkdir -p "$FULL_STAGE"
while IFS= read -r relpath; do
    [[ -z "$relpath" ]] && continue
    [[ ! -e "${REPO_ROOT}/${relpath}" ]] && continue
    dest="${FULL_STAGE}/${relpath}"
    mkdir -p "$(dirname "$dest")"
    cp -p "${REPO_ROOT}/${relpath}" "$dest"
done < <(filter_app_level_sources)

rm -f "${OUT_DIR}/niap-android-cert-ext.zip"
(cd "$STAGE_DIR" && zip -r -X -q "${OUT_DIR}/niap-android-cert-ext.zip" niap-android-cert-ext)

# 5b. niap-cert-lib-release.zip (top folder: niap-cert-lib/)
LIB_STAGE="${STAGE_DIR}/niap-cert-lib"
mkdir -p "$LIB_STAGE"
cp -p "${REPO_ROOT}/LICENSE" "${LIB_STAGE}/LICENSE"
cp -p "${REPO_ROOT}/README.md" "${LIB_STAGE}/README.md"
cp -p "$AAR_SRC" "${LIB_STAGE}/cert-lib-release.aar"

while IFS= read -r relpath; do
    [[ -z "$relpath" ]] && continue
    [[ ! -e "${REPO_ROOT}/${relpath}" ]] && continue
    dest="${LIB_STAGE}/${relpath}"
    mkdir -p "$(dirname "$dest")"
    cp -p "${REPO_ROOT}/${relpath}" "$dest"
done < <(filter_app_level_sources | grep '^cert-lib/')

rm -f "${OUT_DIR}/niap-cert-lib-release.zip"
(cd "$STAGE_DIR" && zip -r -X -q "${OUT_DIR}/niap-cert-lib-release.zip" niap-cert-lib)

# 6. Copy built AAR and APKs alongside the zips
cp -p "$AAR_SRC" "${OUT_DIR}/cert-lib-release.aar"
cp -p "$VALIDATOR_STRICT_APK" "${OUT_DIR}/validator-test-app-strict-debug.apk"
cp -p "$VALIDATOR_RELAXED_APK" "${OUT_DIR}/validator-test-app-relaxed-debug.apk"
cp -p "$CERT_MANAGER_APK" "${OUT_DIR}/cert-manager-debug.apk"
cp -p "$CERT_TEST_APP_APK" "${OUT_DIR}/cert-test-app-debug.apk"

# 7. Write MANIFEST.txt
GIT_COMMIT="$(git rev-parse HEAD)"
GIT_BRANCH="$(git rev-parse --abbrev-ref HEAD)"
BUILD_DATE_UTC="$(date -u +"%Y-%m-%dT%H:%M:%SZ")"
JAVA_VER="$(java -version 2>&1 | head -n 1)"
GRADLE_VER="$(./gradlew --version 2>/dev/null | grep -E '^Gradle ' | head -n 1 || echo "unknown")"
GIT_VER="$(git --version)"

ARTIFACTS=(
    "cert-lib-release.aar"
    "cert-manager-debug.apk"
    "cert-test-app-debug.apk"
    "niap-android-cert-ext.zip"
    "niap-cert-lib-release.zip"
    "validator-test-app-relaxed-debug.apk"
    "validator-test-app-strict-debug.apk"
)

MANIFEST_FILE="${OUT_DIR}/MANIFEST.txt"
{
    echo "NIAP Android Cert Ext - Submission Package Manifest"
    echo "==================================================="
    echo "Date (UTC):   ${BUILD_DATE_UTC}"
    echo "Git Commit:   ${GIT_COMMIT}"
    echo "Git Branch:   ${GIT_BRANCH}"
    echo "Tree State:   ${TREE_STATE}"
    echo ""
    echo "Tool Versions:"
    echo "  Java:       ${JAVA_VER}"
    echo "  Gradle:     ${GRADLE_VER}"
    echo "  Git:        ${GIT_VER}"
    echo "  OS:         $(uname -srm)"
    echo ""
    echo "Packaged Files:"
    for f in "${ARTIFACTS[@]}"; do
        size="$(wc -c < "${OUT_DIR}/${f}" | tr -d ' ')"
        printf "  %-40s %12s bytes\n" "$f" "$size"
    done
} > "$MANIFEST_FILE"

# 8. Write SHA256SUMS
SHA256_FILE="${OUT_DIR}/SHA256SUMS"
if command -v sha256sum >/dev/null 2>&1; then
    HASH_CMD=(sha256sum)
else
    HASH_CMD=(shasum -a 256)
fi

(
    cd "$OUT_DIR"
    "${HASH_CMD[@]}" "${ARTIFACTS[@]}" "MANIFEST.txt" > "$SHA256_FILE"
)

echo "==> Packaging complete:"
ls -lh "$OUT_DIR"
