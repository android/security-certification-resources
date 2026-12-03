#!/bin/bash
# Runs a single TLS reproduction case: starts OpenSSL s_server with the given
# options, launches validator-test-app on the target Android device, collects
# PID-scoped logcat and server trace logs, and prints a one-line machine-parsable
# summary.
#
# Usage:
#   run_case.sh <case-name> <http|okhttp3> [-- <extra s_server args...>]
#
# Environment variables:
#   OPENSSL       Path to OpenSSL binary (default: /opt/homebrew/bin/openssl if present, else openssl)
#   ADB           Path to adb binary (default: adb)
#   SERIAL        Android device serial (optional; uses default adb device if unset)
#   PORT          Localhost / adb-reverse TCP port (default: 9443)
#   PKG           Target app package (default: com.example.niap.cert.ext.testapp)
#   ACTIVITY      Target activity (default: .MainActivity)
#   OUT           Output root directory (default: <script_dir>/out)
#   PKI_DIR       PKI directory (default: $OUT/pki)
#   LOG_DIR       Log directory (default: $OUT/logs)
#   EXTRA_EXTRAS  Extra `am start` intent flags (e.g. "-e client_p12_b64 ... -e repeat 2")
#   WAIT_STEPS    Poll iterations of 0.5s waiting for NetworkWorker result (default: 20)
set -euo pipefail

if [ "$#" -lt 2 ]; then
  echo "Usage: $0 <case-name> <http|okhttp3> [-- <extra s_server args...>]" >&2
  exit 2
fi

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
DEFAULT_OPENSSL="/opt/homebrew/bin/openssl"
if [ -n "${OPENSSL:-}" ]; then
  O="$OPENSSL"
elif [ -x "$DEFAULT_OPENSSL" ]; then
  O="$DEFAULT_OPENSSL"
else
  O="openssl"
fi

ADB="${ADB:-adb}"
SERIAL="${SERIAL:-}"
PORT="${PORT:-9443}"
PKG="${PKG:-com.example.niap.cert.ext.testapp}"
ACTIVITY="${ACTIVITY:-.MainActivity}"
OUT="${OUT:-$SCRIPT_DIR/out}"
PKI_DIR="${PKI_DIR:-$OUT/pki}"
LOG_DIR="${LOG_DIR:-$OUT/logs}"
EXTRA_EXTRAS="${EXTRA_EXTRAS:-}"
WAIT_STEPS="${WAIT_STEPS:-20}"

NAME="$1"
TYPE="$2"
shift 2
if [ "${1:-}" = "--" ]; then
  shift
fi

if [ ! -f "$PKI_DIR/server.crt" ] || [ ! -f "$PKI_DIR/server.key" ] || [ ! -f "$PKI_DIR/ca.b64" ]; then
  echo "ERROR: PKI files not found in $PKI_DIR. Run gen_pki.sh first." >&2
  exit 1
fi

mkdir -p "$LOG_DIR"
SLOG="$LOG_DIR/$NAME.$TYPE.server.txt"
CLOG="$LOG_DIR/$NAME.$TYPE.client.txt"
HLOG="$LOG_DIR/$NAME.$TYPE.hiddenapi.txt"

ADB_CMD=("$ADB")
if [ -n "$SERIAL" ]; then
  ADB_CMD+=(-s "$SERIAL")
fi

EXTRA_ARGS=()
if [ -n "$EXTRA_EXTRAS" ]; then
  # Split EXTRA_EXTRAS respecting shell quoting.
  eval "EXTRA_ARGS=($EXTRA_EXTRAS)"
fi

run_to() {
  local secs="$1"
  shift
  perl -e 'alarm shift; exec @ARGV' "$secs" "$@"
}

SPID=""
cleanup() {
  if [ -n "$SPID" ]; then
    kill "$SPID" 2>/dev/null || true
    wait "$SPID" 2>/dev/null || true
    SPID=""
  fi
}
trap cleanup EXIT

pkill -f "s_server -accept $PORT" 2>/dev/null || true

"$O" s_server -accept "$PORT" \
  -cert "$PKI_DIR/server.crt" \
  -key "$PKI_DIR/server.key" \
  -www -trace "$@" >"$SLOG" 2>&1 &
SPID=$!

sleep 0.5
if ! kill -0 "$SPID" 2>/dev/null; then
  echo "[$NAME/$TYPE] ERROR: s_server exited early. See $SLOG" >&2
  cat "$SLOG" >&2
  exit 1
fi

CA_B64="$(tr -d '\r\n' < "$PKI_DIR/ca.b64")"
AM_ARGS=(
  shell am start -S -W -n "$PKG/$ACTIVITY"
  -e openurl "https://localhost:$PORT/"
  -e type "$TYPE"
  -e ca_b64 "$CA_B64"
)
if [ "${#EXTRA_ARGS[@]}" -gt 0 ]; then
  AM_ARGS+=("${EXTRA_ARGS[@]}")
fi

run_to 20 "${ADB_CMD[@]}" "${AM_ARGS[@]}" >/dev/null

get_app_pid() {
  run_to 10 "${ADB_CMD[@]}" shell pidof "$PKG" 2>/dev/null | tr -d '\r' | awk '{print $1}' || true
}

APP_PID="$(get_app_pid)"
FOUND=0
for _ in $(seq 1 "$WAIT_STEPS"); do
  if [ -n "$APP_PID" ]; then
    LOG_SNAP="$(run_to 10 "${ADB_CMD[@]}" shell "logcat -d -b main -b crash --pid=$APP_PID -v brief" 2>/dev/null || true)"
    if printf '%s\n' "$LOG_SNAP" | grep -q -E "Response Code:|Connection failed|Worker result"; then
      FOUND=1
      break
    fi
  else
    APP_PID="$(get_app_pid)"
  fi
  sleep 0.5
done

sleep 0.5
if [ -n "$APP_PID" ]; then
  run_to 15 "${ADB_CMD[@]}" shell "logcat -d -b main -b crash --pid=$APP_PID -v brief" >"$CLOG" 2>&1 || true
else
  echo "ERROR: could not obtain APP_PID for $PKG" >"$CLOG"
fi

cleanup

grep -i 'hiddenapi' "$CLOG" >"$HLOG" 2>/dev/null || true
HIDDEN_DENIED="$(grep -i -c 'denied' "$HLOG" 2>/dev/null || true)"
HIDDEN_WARN="$(grep -i -c 'Accessing hidden' "$HLOG" 2>/dev/null || true)"
HIDDEN_NIAP="$(grep -i 'Accessing hidden' "$HLOG" 2>/dev/null | grep -i -c -E 'com[/.](android|example)[/.]niap' || true)"
if [ "$HIDDEN_DENIED" -gt 0 ]; then
  HIDDEN_SUMMARY="DENIED(denied=$HIDDEN_DENIED,warn=$HIDDEN_WARN,niap=$HIDDEN_NIAP)"
elif [ "$HIDDEN_WARN" -gt 0 ]; then
  HIDDEN_SUMMARY="warn(total=$HIDDEN_WARN,niap=$HIDDEN_NIAP)"
else
  HIDDEN_SUMMARY="ok"
fi

CODE="$(grep -o -E "(OkHttp )?Response Code: [0-9]+" "$CLOG" | head -1 | awk '{print $NF}' || true)"
if [ -n "$CODE" ]; then
  APP_RESULT="$CODE"
  DETAIL="HTTP $CODE"
elif [ "$FOUND" -eq 0 ]; then
  APP_RESULT="TIMEOUT"
  DETAIL="no NetworkWorker result"
else
  APP_RESULT="FAIL"
  DETAIL="$(grep -A2 "Connection failed" "$CLOG" | tail -n +2 | head -2 | tr '\r\n\t' '   ' | sed -E 's/[A-Z]\/[A-Za-z0-9_.]+\( *[0-9]+\): //g; s/  +/ /g; s/^ //; s/ $//' | cut -c1-160 || true)"
  if [ -z "$DETAIL" ]; then
    DETAIL="Connection failed"
  fi
fi

if [ "$HIDDEN_DENIED" -gt 0 ]; then
  APP_RESULT="HIDDENAPI_DENIED"
  DETAIL="hiddenapi denied ($HIDDEN_DENIED); $DETAIL"
fi

TRACE_SUMMARY="$(python3 - "$SLOG" <<'PYEOF'
import re, sys

text = open(sys.argv[1], 'r', errors='replace').read()
proto = "none"
cipher = "none"
staple = "no"

m_sh = re.search(r'ServerHello, Length=\d+\n(.*?)(?=\n(?:Sent|Received)\s+(?:TLS\s+)?Record|\Z)', text, re.S)
if m_sh:
    sh = m_sh.group(1)
    m_cs = re.search(r'cipher_suite\s+\{[^}]+\}\s+(\S+)', sh)
    if m_cs:
        cipher = m_cs.group(1)
    if re.search(r'extension_type=supported_versions\(43\).*?TLS 1\.3', sh, re.S):
        proto = "TLSv1.3"
    elif re.search(r'server_version=0x303\s*\(TLS 1\.2\)', sh):
        proto = "TLSv1.2"
    else:
        m_v = re.search(r'server_version=\S+\s*\(([^)]+)\)', sh)
        if m_v:
            proto = m_v.group(1).replace(" ", "")

if "CertificateStatus" in text:
    staple = "yes"
else:
    for m_sr in re.finditer(r'extension_type=status_request\(5\),\s*length=(\d+)', text):
        if int(m_sr.group(1)) > 5:
            staple = "yes"
            break

print(f"{proto}\t{cipher}\t{staple}")
PYEOF
)"

IFS=$'\t' read -r PROTO CIPHER STAPLE <<< "$TRACE_SUMMARY"
printf 'case=%s\ttype=%s\tresult=%s\tprotocol=%s\tcipher=%s\tstaple=%s\thiddenapi=%s\tdetail=%s\n' \
  "$NAME" "$TYPE" "$APP_RESULT" "$PROTO" "$CIPHER" "$STAPLE" "$HIDDEN_SUMMARY" "$DETAIL"
