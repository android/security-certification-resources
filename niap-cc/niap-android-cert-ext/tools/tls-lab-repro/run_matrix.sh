#!/bin/bash
# Runs the full TLS reproduction matrix across both HTTP stacks (http, okhttp3),
# compares each result against the expected TSV for the device's Android API
# level (expected_fixed_api36.tsv for API <= 36, expected_fixed.tsv for API 37+),
# and writes a Markdown report to $OUT/matrix_report.md.
#
# Usage:
#   run_matrix.sh
#
# Environment variables:
#   TYPES              Space-separated client types (default: "http okhttp3")
#   EXPECTED           Override expected profile ("api36", "api37") or TSV file path
#                      (default: auto-selected from adb shell getprop ro.build.version.sdk)
#   EXPECTED_FILE      Alias for EXPECTED (file path or profile name)
#   OUT                Output directory (default: <script_dir>/out)
#   PKI_DIR            PKI directory (default: $OUT/pki)
#   REPORT_FILE        Markdown report path (default: $OUT/matrix_report.md)
#   P12_PASS           PKCS#12 password for mTLS cases (default: changeit)
#   MTLS_EXTRA_EXTRAS  Override intent extras for mtls-required-with-cert
#   RESUMPTION_REPEAT  In-app repeat count for resumption-* cases (default: 2)
#   SERIAL, PORT, PKG, OPENSSL, ADB  Forwarded to run_case.sh / run_resumption.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ADB="${ADB:-adb}"
SERIAL="${SERIAL:-}"
OUT="${OUT:-$SCRIPT_DIR/out}"
PKI_DIR="${PKI_DIR:-$OUT/pki}"
LOG_DIR="${LOG_DIR:-$OUT/logs}"
REPORT_FILE="${REPORT_FILE:-$OUT/matrix_report.md}"
TYPES="${TYPES:-http okhttp3}"
P12_PASS="${P12_PASS:-changeit}"
RESUMPTION_REPEAT="${RESUMPTION_REPEAT:-2}"

export OUT PKI_DIR LOG_DIR P12_PASS

ADB_CMD=("$ADB")
if [ -n "$SERIAL" ]; then
  ADB_CMD+=(-s "$SERIAL")
fi

run_to() {
  local secs="$1"
  shift
  perl -e 'alarm shift; exec @ARGV' "$secs" "$@"
}

DEVICE_SDK="$(run_to 10 "${ADB_CMD[@]}" shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r\n ' || true)"
EXPECTED_OVERRIDE="${EXPECTED:-${EXPECTED_FILE:-}}"

if [ -n "$EXPECTED_OVERRIDE" ]; then
  case "$EXPECTED_OVERRIDE" in
    api36)
      EXPECTED_FILE="$SCRIPT_DIR/expected_fixed_api36.tsv"
      EXPECTED_PROFILE="api36 (override; TLS 1.2 only)"
      ;;
    api37|api37+|default)
      EXPECTED_FILE="$SCRIPT_DIR/expected_fixed.tsv"
      EXPECTED_PROFILE="api37+ (override; TLS 1.2 + 1.3)"
      ;;
    *)
      EXPECTED_FILE="$EXPECTED_OVERRIDE"
      EXPECTED_PROFILE="custom override ($(basename "$EXPECTED_FILE"))"
      ;;
  esac
else
  case "$DEVICE_SDK" in
    ''|*[!0-9]*)
      echo "WARNING: Could not detect device SDK via adb getprop ro.build.version.sdk (got '${DEVICE_SDK:-<empty>}'); defaulting to expected_fixed.tsv (API 37+ profile)." >&2
      EXPECTED_FILE="$SCRIPT_DIR/expected_fixed.tsv"
      EXPECTED_PROFILE="api37+ (fallback; SDK detection failed)"
      ;;
    *)
      if [ "$DEVICE_SDK" -le 36 ]; then
        EXPECTED_FILE="$SCRIPT_DIR/expected_fixed_api36.tsv"
        EXPECTED_PROFILE="api36 (auto-detected SDK $DEVICE_SDK <= 36; TLS 1.2 only)"
      else
        EXPECTED_FILE="$SCRIPT_DIR/expected_fixed.tsv"
        EXPECTED_PROFILE="api37+ (auto-detected SDK $DEVICE_SDK >= 37; TLS 1.2 + 1.3)"
      fi
      ;;
  esac
fi

if [ ! -f "$EXPECTED_FILE" ]; then
  echo "ERROR: Expected matrix file not found: $EXPECTED_FILE" >&2
  exit 1
fi

echo "Using expected profile: $EXPECTED_PROFILE ($EXPECTED_FILE)"

if [ ! -f "$PKI_DIR/ca.b64" ] || [ ! -f "$PKI_DIR/client.p12.b64" ]; then
  echo "PKI not found in $PKI_DIR; generating with gen_pki.sh..."
  "$SCRIPT_DIR/gen_pki.sh" "$PKI_DIR"
fi

mkdir -p "$OUT" "$LOG_DIR"

CLIENT_P12_B64="$(tr -d '\r\n' < "$PKI_DIR/client.p12.b64")"
DEFAULT_MTLS_EXTRAS="-e client_p12_b64 $CLIENT_P12_B64 -e client_p12_pass $P12_PASS"

TMP_ROWS="$(mktemp)"
trap 'rm -f "$TMP_ROWS"' EXIT

TOTAL=0
PASSED=0
MISMATCHED=0

extract_field() {
  local line="$1"
  local key="$2"
  printf '%s\n' "$line" | tr '\t' '\n' | awk -F= -v k="$key" '$1 == k { sub(/^[^=]*=/, ""); print; exit }'
}

escape_md() {
  printf '%s' "$1" | sed 's/|/\\|/g'
}

LINE_NO=0
while IFS=$'\t' read -r CASE ARGS_TMPL EXPECTED NOTES <&3; do
  LINE_NO=$((LINE_NO + 1))
  [ "$LINE_NO" -eq 1 ] && continue
  [ -z "${CASE:-}" ] && continue
  case "$CASE" in
    \#*) continue ;;
  esac

  S_ARGS=()
  if [ -n "${ARGS_TMPL:-}" ] && [ "$ARGS_TMPL" != "-" ]; then
    ARGS_EXPANDED="${ARGS_TMPL//\{\{PKI\}\}/$PKI_DIR}"
    eval "S_ARGS=($ARGS_EXPANDED)"
  fi

  for TYPE in $TYPES; do
    TOTAL=$((TOTAL + 1))
    SUMMARY=""
    STAPLE_OR_RESUMED="n/a"

    if [[ "$CASE" == resumption-* ]]; then
      RES_OUT="$(REPEAT="$RESUMPTION_REPEAT" "$SCRIPT_DIR/run_resumption.sh" "$CASE" "$TYPE" -- ${S_ARGS[@]+"${S_ARGS[@]}"} </dev/null || true)"
      printf '%s\n' "$RES_OUT" > "$LOG_DIR/$CASE.$TYPE.resumption.txt"
      SUMMARY="$(printf '%s\n' "$RES_OUT" | grep '^case=' | tail -1 || true)"
      STAPLE_OR_RESUMED="resumed=$(extract_field "$SUMMARY" resumed)"
    else
      CASE_EXTRA="${EXTRA_EXTRAS:-}"
      if [ "$CASE" = "mtls-required-with-cert" ]; then
        MTLS_PART="${MTLS_EXTRA_EXTRAS:-$DEFAULT_MTLS_EXTRAS}"
        if [ -n "$CASE_EXTRA" ]; then
          CASE_EXTRA="$CASE_EXTRA $MTLS_PART"
        else
          CASE_EXTRA="$MTLS_PART"
        fi
      fi
      SUMMARY="$(EXTRA_EXTRAS="$CASE_EXTRA" "$SCRIPT_DIR/run_case.sh" "$CASE" "$TYPE" -- ${S_ARGS[@]+"${S_ARGS[@]}"} </dev/null || true)"
      STAPLE_OR_RESUMED="staple=$(extract_field "$SUMMARY" staple)"
    fi

    ACTUAL="$(extract_field "$SUMMARY" result)"
    PROTO="$(extract_field "$SUMMARY" protocol)"
    CIPHER="$(extract_field "$SUMMARY" cipher)"
    HIDDENAPI="$(extract_field "$SUMMARY" hiddenapi)"
    DETAIL="$(extract_field "$SUMMARY" detail)"

    ACTUAL="${ACTUAL:-ERROR}"
    PROTO="${PROTO:-none}"
    CIPHER="${CIPHER:-none}"
    HIDDENAPI="${HIDDENAPI:-n/a}"
    DETAIL="${DETAIL:-no summary line}"

    if [ "$ACTUAL" = "$EXPECTED" ]; then
      MATCH="PASS"
      PASSED=$((PASSED + 1))
    else
      MATCH="MISMATCH"
      MISMATCHED=$((MISMATCHED + 1))
    fi

    printf '[%s] %s (%s): expected=%s actual=%s proto=%s cipher=%s %s hiddenapi=%s\n' \
      "$MATCH" "$CASE" "$TYPE" "$EXPECTED" "$ACTUAL" "$PROTO" "$CIPHER" "$STAPLE_OR_RESUMED" "$HIDDENAPI"

    printf '| `%s` | `%s` | `%s` | `%s` | **%s** | `%s` | `%s` | `%s` | `%s` | %s | %s |\n' \
      "$(escape_md "$CASE")" \
      "$(escape_md "$TYPE")" \
      "$(escape_md "$EXPECTED")" \
      "$(escape_md "$ACTUAL")" \
      "$MATCH" \
      "$(escape_md "$PROTO")" \
      "$(escape_md "$CIPHER")" \
      "$(escape_md "$STAPLE_OR_RESUMED")" \
      "$(escape_md "$HIDDENAPI")" \
      "$(escape_md "$DETAIL")" \
      "$(escape_md "$NOTES")" >> "$TMP_ROWS"
  done
done 3< "$EXPECTED_FILE"

{
  echo "# TLS Lab Reproduction Matrix Report"
  echo ""
  echo "- **Generated (UTC)**: $(date -u '+%Y-%m-%d %H:%M:%S UTC')"
  echo "- **Device API Level**: \`${DEVICE_SDK:-unknown}\`"
  echo "- **Expected Profile**: \`$EXPECTED_PROFILE\`"
  echo "- **Expected Table**: \`$EXPECTED_FILE\`"
  echo "- **Device Serial**: \`${SERIAL:-<default adb device>}\`"
  echo "- **Port**: \`${PORT:-9443}\`"
  echo "- **Target Package**: \`${PKG:-com.example.niap.cert.ext.testapp}\`"
  echo "- **Summary**: **$PASSED / $TOTAL matched** ($MISMATCHED mismatched)"
  echo ""
  echo "| Case | Type | Expected | Actual | Match | Protocol | Cipher | Staple / Resumed | HiddenAPI | Detail | Notes |"
  echo "|---|---|---|---|---|---|---|---|---|---|---|"
  cat "$TMP_ROWS"
} > "$REPORT_FILE"

echo ""
echo "Matrix complete: $PASSED/$TOTAL matched ($MISMATCHED mismatched)."
echo "Report written to: $REPORT_FILE"

if [ "$MISMATCHED" -gt 0 ]; then
  exit 1
fi
