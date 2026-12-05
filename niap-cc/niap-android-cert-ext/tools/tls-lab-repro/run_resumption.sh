#!/bin/bash
# Runs a TLS session resumption test against a single persistent OpenSSL s_server,
# supporting either multiple sequential app launches (LAUNCHES=N) or an in-app
# repeat count (REPEAT=N passed via `-e repeat N`).
#
# Reports per-connection ClientHello resumption offers (pre_shared_key,
# session_ticket, session_id) and whether the server reported session reuse,
# followed by a machine-parsable summary line.
#
# Usage:
#   run_resumption.sh <case-name> <http|okhttp3> [-- <extra s_server args...>]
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
#   REPEAT        In-app repeat count passed as `-e repeat <N>` (optional; overrides default LAUNCHES=2 to LAUNCHES=1)
#   LAUNCHES      Number of sequential `am start -S -W` runs (default: 1 if REPEAT set, else 2)
#   EXTRA_EXTRAS  Additional `am start` intent flags
#   WAIT_STEPS    Poll iterations of 0.5s per launch (default: 30)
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
REPEAT="${REPEAT:-}"
if [ -n "$REPEAT" ]; then
  LAUNCHES="${LAUNCHES:-1}"
  MODE="repeat:$REPEAT"
else
  LAUNCHES="${LAUNCHES:-2}"
  MODE="launches:$LAUNCHES"
fi
EXTRA_EXTRAS="${EXTRA_EXTRAS:-}"
WAIT_STEPS="${WAIT_STEPS:-30}"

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
: > "$CLOG"

ADB_CMD=("$ADB")
if [ -n "$SERIAL" ]; then
  ADB_CMD+=(-s "$SERIAL")
fi

EXTRA_ARGS=()
if [ -n "$EXTRA_EXTRAS" ]; then
  eval "EXTRA_ARGS=($EXTRA_EXTRAS)"
fi
if [ -n "$REPEAT" ]; then
  EXTRA_ARGS+=(-e repeat "$REPEAT")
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
  pkill -f "s_server -accept $PORT" 2>/dev/null || true
}
trap cleanup EXIT

pkill -f "s_server -accept $PORT" 2>/dev/null || true

# Use a PTY (macOS `script`) or `stdbuf -oL` so s_server -trace flushes line-by-line
# instead of block-buffering 4 KB and truncating the final connection's trace on exit.
if command -v stdbuf >/dev/null 2>&1; then
  stdbuf -oL "$O" s_server -accept "$PORT" \
    -cert "$PKI_DIR/server.crt" \
    -key "$PKI_DIR/server.key" \
    -www -trace "$@" >"$SLOG" 2>&1 &
elif [ "$(uname -s)" = "Darwin" ] && command -v script >/dev/null 2>&1; then
  script -q /dev/null "$O" s_server -accept "$PORT" \
    -cert "$PKI_DIR/server.crt" \
    -key "$PKI_DIR/server.key" \
    -www -trace "$@" >"$SLOG" 2>&1 &
else
  "$O" s_server -accept "$PORT" \
    -cert "$PKI_DIR/server.crt" \
    -key "$PKI_DIR/server.key" \
    -www -trace "$@" >"$SLOG" 2>&1 &
fi
SPID=$!

sleep 0.5
if ! kill -0 "$SPID" 2>/dev/null; then
  echo "[$NAME/$TYPE] ERROR: s_server exited early. See $SLOG" >&2
  cat "$SLOG" >&2
  exit 1
fi

get_app_pid() {
  run_to 10 "${ADB_CMD[@]}" shell pidof "$PKG" 2>/dev/null | tr -d '\r' | awk '{print $1}' || true
}

CA_B64="$(tr -d '\r\n' < "$PKI_DIR/ca.b64")"
EXPECTED_RESPONSES_PER_LAUNCH="${REPEAT:-1}"
ALL_FOUND=1

for RUN in $(seq 1 "$LAUNCHES"); do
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

  APP_PID="$(get_app_pid)"
  RUN_FOUND=0
  for _ in $(seq 1 "$WAIT_STEPS"); do
    if [ -n "$APP_PID" ]; then
      LOG_SNAP="$(run_to 10 "${ADB_CMD[@]}" shell "logcat -d -b main -b crash --pid=$APP_PID -v brief" 2>/dev/null || true)"
      RESP_CNT="$(printf '%s\n' "$LOG_SNAP" | grep -c -E "(OkHttp )?Response Code: [0-9]+" || true)"
      FAIL_CNT="$(printf '%s\n' "$LOG_SNAP" | grep -c -E "Connection failed" || true)"
      if [ "$((RESP_CNT + FAIL_CNT))" -ge "$EXPECTED_RESPONSES_PER_LAUNCH" ] || [ "$FAIL_CNT" -ge 1 ]; then
        RUN_FOUND=1
        break
      fi
    else
      APP_PID="$(get_app_pid)"
    fi
    sleep 0.5
  done

  if [ "$RUN_FOUND" -eq 0 ]; then
    ALL_FOUND=0
  fi

  sleep 0.5
  {
    echo "=== RUN $RUN (PID=${APP_PID:-unknown}) ==="
    if [ -n "$APP_PID" ]; then
      run_to 15 "${ADB_CMD[@]}" shell "logcat -d -b main -b crash --pid=$APP_PID -v brief" 2>&1 || true
    else
      echo "ERROR: could not obtain APP_PID for $PKG"
    fi
  } >> "$CLOG"
done

cleanup

grep -i 'hiddenapi' "$CLOG" >"$HLOG" 2>/dev/null || true

python3 - "$SLOG" "$CLOG" "$HLOG" "$NAME" "$TYPE" "$MODE" "$ALL_FOUND" <<'PYEOF'
import re, sys

slog_path, clog_path, hlog_path, name, rtype, mode, all_found = sys.argv[1:8]
stext = open(slog_path, 'r', errors='replace').read()
ctext = open(clog_path, 'r', errors='replace').read()
hlines = [l for l in open(hlog_path, 'r', errors='replace').read().splitlines() if l.strip()]
hidden_denied = sum(1 for l in hlines if 'denied' in l.lower())
hidden_warn = sum(1 for l in hlines if 'accessing hidden' in l.lower())
hidden_niap = sum(1 for l in hlines if 'accessing hidden' in l.lower() and re.search(r'com[/.](android|example)[/.]niap', l, re.I))
if hidden_denied > 0:
    hidden_summary = f"DENIED(denied={hidden_denied},warn={hidden_warn},niap={hidden_niap})"
elif hidden_warn > 0:
    hidden_summary = f"warn(total={hidden_warn},niap={hidden_niap})"
else:
    hidden_summary = "ok"

# Split trace into per-connection segments starting at each ClientHello.
positions = [m.start() for m in re.finditer(r'ClientHello, Length=\d+', stext)]
segments = []
for i, pos in enumerate(positions):
    end = positions[i + 1] if i + 1 < len(positions) else len(stext)
    segments.append(stext[pos:end])

prev_server_sids = set()
any_reused = False
nst_total = len(re.findall(r'NewSessionTicket, Length=\d+', stext))
first_proto = "none"
first_cipher = "none"

for idx, seg in enumerate(segments, 1):
    # Isolate ClientHello and ServerHello blocks within this connection segment.
    m_ch = re.match(r'(ClientHello, Length=\d+\n.*?)(?=\n(?:Sent|Received)\s+(?:TLS\s+)?Record|\Z)', seg, re.S)
    ch = m_ch.group(1) if m_ch else seg

    m_sh = re.search(r'(ServerHello, Length=\d+\n.*?)(?=\n(?:Sent|Received)\s+(?:TLS\s+)?Record|\Z)', seg, re.S)
    sh = m_sh.group(1) if m_sh else ""

    # ClientHello offers (OpenSSL 3.x prints pre_shared_key(41); OpenSSL 4.x prints psk(41))
    psk = "yes" if re.search(r'extension_type=(?:pre_shared_key|psk)\(41\)', ch) else "no"

    m_tkt = re.search(r'extension_type=session_ticket\(35\),\s*length=(\d+)', ch)
    if not m_tkt:
        ticket = "no"
    elif int(m_tkt.group(1)) == 0:
        ticket = "empty(len=0)"
    else:
        ticket = f"yes(len={m_tkt.group(1)})"

    m_csid = re.search(r'session_id\s*\(len=(\d+)\):(?:\s*([0-9A-Fa-f]+))?', ch)
    if m_csid:
        csid_len = int(m_csid.group(1))
        csid_hex = (m_csid.group(2) or "").strip()
        matched_prev = "yes" if (csid_len > 0 and csid_hex in prev_server_sids) else "no"
        sid_info = f"len={csid_len},matched_prev={matched_prev}"
    else:
        sid_info = "len=0,matched_prev=no"

    # ServerHello protocol, cipher, and session_id
    proto = "none"
    cipher = "none"
    if sh:
        m_cs = re.search(r'cipher_suite\s+\{[^}]+\}\s+(\S+)', sh)
        if m_cs:
            cipher = m_cs.group(1)
        if re.search(r'extension_type=supported_versions\(43\).*?TLS 1\.3', sh, re.S):
            proto = "TLSv1.3"
        elif re.search(r'server_version=0x303\s*\(TLS 1\.2\)', sh):
            proto = "TLSv1.2"
        m_ssid = re.search(r'session_id\s*\(len=(\d+)\):(?:\s*([0-9A-Fa-f]+))?', sh)
        if m_ssid and int(m_ssid.group(1)) > 0 and m_ssid.group(2):
            prev_server_sids.add(m_ssid.group(2).strip())

    if idx == 1:
        first_proto, first_cipher = proto, cipher

    # Detect server-reported reuse:
    # 1) Explicit "Reused," line from s_server
    # 2) TLS 1.3 ServerHello includes extension_type=pre_shared_key(41) / psk(41)
    # 3) TLS 1.2 abbreviated handshake: ServerHello present, Finished sent, no Certificate sent
    reused = False
    if "Reused," in seg:
        reused = True
    elif re.search(r'extension_type=(?:pre_shared_key|psk)\(41\)', sh):
        reused = True
    elif sh and "Finished," in seg and not re.search(r'\bCertificate,\s*Length=', seg):
        reused = True

    if reused:
        any_reused = True

    print(
        f"conn={idx}\tclient_psk={psk}\tclient_ticket={ticket}\t"
        f"client_sid={sid_info}\tserver_reused={'yes' if reused else 'no'}\t"
        f"protocol={proto}\tcipher={cipher}"
    )

codes = re.findall(r'(?:OkHttp )?Response Code: (\d+)', ctext)
fails = len(re.findall(r'Connection failed', ctext))

if fails > 0:
    result = "FAIL"
elif all_found == "0" and not codes:
    result = "TIMEOUT"
elif any_reused and len(codes) >= 2 and all(c == "200" for c in codes):
    result = "RESUMED"
elif codes and all(c == "200" for c in codes):
    result = "200"
else:
    result = "FAIL"

detail = f"codes={','.join(codes) if codes else 'none'} fails={fails}"
if hidden_denied > 0:
    result = "HIDDENAPI_DENIED"
    detail = f"hiddenapi denied ({hidden_denied}); {detail}"
print(
    f"case={name}\ttype={rtype}\tmode={mode}\tresult={result}\t"
    f"protocol={first_proto}\tcipher={first_cipher}\tconnections={len(segments)}\t"
    f"new_session_tickets={nst_total}\tresumed={'yes' if any_reused else 'no'}\t"
    f"hiddenapi={hidden_summary}\tdetail={detail}"
)
PYEOF
