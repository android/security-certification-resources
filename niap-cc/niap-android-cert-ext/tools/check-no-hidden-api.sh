#!/usr/bin/env bash
#
# Static guard preventing app-level Android modules from depending on
# non-SDK (hidden) platform APIs.
#
# Scans non-test Kotlin/Java sources (*.kt, *.java) under:
#   cert-lib, cert-manager, validator-test-app, cert-test-app
#
# Per-line exemption syntax (must include a non-empty reason):
#   // hidden-api-check: allow <reason>
#
# Usage:
#   tools/check-no-hidden-api.sh

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

MODULES=(
    "cert-lib"
    "cert-manager"
    "validator-test-app"
    "cert-test-app"
)

cd "$REPO_ROOT"

# Collect non-test *.kt and *.java files across the app-level modules.
FILES=()
for mod in "${MODULES[@]}"; do
    src_root="${mod}/src"
    if [[ ! -d "$src_root" ]]; then
        echo "Warning: source directory not found: ${src_root}" >&2
        continue
    fi
    for variant_dir in "${src_root}"/*; do
        [[ -d "$variant_dir" ]] || continue
        variant_name="$(basename "$variant_dir")"
        case "$variant_name" in
            test|test*|androidTest|androidTest*)
                continue
                ;;
        esac
        while IFS= read -r file; do
            [[ -n "$file" ]] && FILES+=("$file")
        done < <(find "$variant_dir" -type f \( -name "*.kt" -o -name "*.java" \) | LC_ALL=C sort)
    done
done

if [[ ${#FILES[@]} -eq 0 ]]; then
    echo "Error: no source files found to scan." >&2
    exit 1
fi

awk '
BEGIN {
    n_rules = 0
    rules[++n_rules] = "Class\\.forName\\([[:space:]]*\"com\\.android\\."
    names[n_rules]   = "Class.forName(\"com.android.*\")"

    rules[++n_rules] = "Class\\.forName\\([[:space:]]*\"android\\."
    names[n_rules]   = "Class.forName(\"android.*\")"

    rules[++n_rules] = "com\\.android\\.org\\.conscrypt"
    names[n_rules]   = "com.android.org.conscrypt"

    rules[++n_rules] = "android\\.security\\.net\\.config"
    names[n_rules]   = "android.security.net.config"

    rules[++n_rules] = "\\.javaClass\\.getMethod\\("
    names[n_rules]   = ".javaClass.getMethod("

    rules[++n_rules] = "\\.javaClass\\.getDeclaredMethod\\("
    names[n_rules]   = ".javaClass.getDeclaredMethod("

    rules[++n_rules] = "\\.getClass\\(\\)\\.getMethod\\("
    names[n_rules]   = ".getClass().getMethod("

    rules[++n_rules] = "\\.getClass\\(\\)\\.getDeclaredMethod\\("
    names[n_rules]   = ".getClass().getDeclaredMethod("

    rules[++n_rules] = "getDeclaredMethod\\("
    names[n_rules]   = "getDeclaredMethod("

    rules[++n_rules] = "getDeclaredField\\("
    names[n_rules]   = "getDeclaredField("

    rules[++n_rules] = "setAccessible\\([[:space:]]*true[[:space:]]*\\)"
    names[n_rules]   = "setAccessible(true)"

    rules[++n_rules] = "isAccessible[[:space:]]*=[[:space:]]*true"
    names[n_rules]   = "isAccessible = true"

    rules[++n_rules] = "dalvik\\.system\\.VMRuntime"
    names[n_rules]   = "dalvik.system.VMRuntime"

    rules[++n_rules] = "sun\\.misc\\.Unsafe"
    names[n_rules]   = "sun.misc.Unsafe"

    violations = 0
    exemptions = 0
    files_scanned = 0
    in_block_comment = 0
    prev_file = ""
}

function trim(s) {
    sub(/^[[:space:]]+/, "", s)
    sub(/[[:space:]]+$/, "", s)
    return s
}

{
    if (FILENAME != prev_file) {
        in_block_comment = 0
        prev_file = FILENAME
        files_scanned++
    }

    raw = $0
    sub(/\r$/, "", raw)

    # Check for an explicit per-line exemption comment with a non-empty reason:
    #   // hidden-api-check: allow <reason>
    exempt_reason = ""
    if (match(raw, /\/\/[[:space:]]*hidden-api-check:[[:space:]]*allow[[:space:]]+[^[:space:]].*$/)) {
        exempt_reason = substr(raw, RSTART, RLENGTH)
        sub(/^\/\/[[:space:]]*hidden-api-check:[[:space:]]*allow[[:space:]]+/, "", exempt_reason)
        exempt_reason = trim(exempt_reason)
    }

    # Strip block comments and line comments (respecting double-quoted strings)
    # to inspect only active code.
    code = ""
    n_chars = length(raw)
    in_str = 0
    escaped = 0
    pos = 1
    while (pos <= n_chars) {
        ch = substr(raw, pos, 1)
        nxt = (pos < n_chars) ? substr(raw, pos + 1, 1) : ""
        if (in_block_comment) {
            if (ch == "*" && nxt == "/") {
                in_block_comment = 0
                pos += 2
            } else {
                pos++
            }
        } else if (in_str) {
            code = code ch
            if (escaped) {
                escaped = 0
            } else if (ch == "\\") {
                escaped = 1
            } else if (ch == "\"") {
                in_str = 0
            }
            pos++
        } else {
            if (ch == "\"") {
                in_str = 1
                code = code ch
                pos++
            } else if (ch == "/" && nxt == "/") {
                break
            } else if (ch == "/" && nxt == "*") {
                in_block_comment = 1
                pos += 2
            } else {
                code = code ch
                pos++
            }
        }
    }

    # Match against forbidden patterns; report all distinct matches on this line.
    matched = ""
    for (i = 1; i <= n_rules; i++) {
        if (code ~ rules[i]) {
            if (matched == "") {
                matched = names[i]
            } else {
                matched = matched ", " names[i]
            }
        }
    }

    if (matched != "") {
        if (exempt_reason != "") {
            exemptions++
            exempt_list[exemptions] = sprintf("  %s:%d: [%s] allow: %s", FILENAME, FNR, matched, exempt_reason)
        } else {
            violations++
            viol_list[violations] = sprintf("  %s:%d: [%s] %s", FILENAME, FNR, matched, trim(raw))
        }
    }
}

END {
    print "Hidden-API static check: scanned " files_scanned " source file(s)."
    if (exemptions > 0) {
        print "Exemptions (" exemptions "):"
        for (i = 1; i <= exemptions; i++) {
            print exempt_list[i]
        }
    }
    if (violations > 0) {
        print "FAIL: found " violations " forbidden non-SDK/hidden-API pattern(s):" > "/dev/stderr"
        for (i = 1; i <= violations; i++) {
            print viol_list[i] > "/dev/stderr"
        }
        print "Use public SDK APIs only, or add \"// hidden-api-check: allow <reason>\" if strictly justified." > "/dev/stderr"
        exit 1
    }
    print "PASS: 0 hidden-API violations found (" exemptions " exemption(s))."
    exit 0
}
' "${FILES[@]}"
