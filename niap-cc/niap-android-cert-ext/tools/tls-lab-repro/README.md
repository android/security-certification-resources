# TLS Lab Reproduction Harness (`tools/tls-lab-repro`)

Reusable host-side OpenSSL + `adb` test harness for reproducing and verifying NIAP MDFPP TLS findings against `cert-lib` via `validator-test-app` (`com.example.niap.cert.ext.testapp`).

## Contents

| File | Purpose |
|---|---|
| `gen_pki.sh` | Generates a NIAP-compliant P-384 / `ecdsa-with-SHA384` server PKI, five stapled OCSP responses (`good`, `revoked`, `badsigner`, `corrupt`, `good-sha256`), a client CA + client leaf (`client.p12`), and single-line base64 files for `am start` extras. |
| `run_case.sh` | Runs a single test case (`http` or `okhttp3`) against `openssl s_server -www -trace`, captures PID-scoped `logcat`, and prints a one-line machine-parsable summary. |
| `run_resumption.sh` | Keeps one `openssl s_server` alive across multiple launches (`LAUNCHES=N`) or an in-app repeat (`REPEAT=N`), reporting per-connection `pre_shared_key`, `session_ticket`, `session_id`, and server reuse. |
| `run_matrix.sh` | Executes the full case matrix across `http` and `okhttp3`, auto-selects the expected profile from `ro.build.version.sdk` (`expected_fixed_api36.tsv` for API ≤ 36, `expected_fixed.tsv` for API 37+), and writes a Markdown report to `out/matrix_report.md`. |
| `expected_fixed.tsv` | Target behavior matrix for **Android 17+ (API 37+)** where `ExtendedSSLSession.getStatusResponses()` is public API (TLS 1.2 + TLS 1.3 enabled). |
| `expected_fixed_api36.tsv` | Target behavior matrix for **Android 16 and below (API ≤ 36)** where `cert-lib` runs in TLS-1.2-only mode and reads stapled OCSP responses from the plaintext TLS 1.2 `CertificateStatus` message. |

Generated artifacts (PKI, logs, reports) are placed under `tools/tls-lab-repro/out/`, which is git-ignored.

---

## Prerequisites

- **OpenSSL 3.x / 4.x** with `-trace`, `-status_file`, `-www`, and `-Verify` support (defaults to `/opt/homebrew/bin/openssl` on macOS if present, otherwise `openssl` on `PATH`; override with `OPENSSL=...`).
- **`adb`** connected to an Android device with `validator-test-app` (`com.example.niap.cert.ext.testapp`) installed.
- **`perl`** and **`python3`** on the host (used for bounded `adb` timeouts, OCSP byte-flipping, and trace parsing).

---

## Device Setup (`adb reverse`)

Forward the device's `localhost:9443` to the host's `s_server` port before running any test:

```bash
# Optional: set SERIAL if multiple devices are attached
export SERIAL=<device-serial>

adb -s "$SERIAL" reverse tcp:9443 tcp:9443
adb -s "$SERIAL" reverse --list
```

If using a different port, pass `PORT=<port>` and forward that same port with `adb reverse`.

---

## Usage

### 1. Generate the Test PKI

```bash
./tools/tls-lab-repro/gen_pki.sh
```

Options:
- Pass a custom output directory as `$1` (default: `tools/tls-lab-repro/out/pki`).
- `OCSP_DAYS=30` — validity window for generated OCSP responses (default `30`).
- `P12_PASS=changeit` — password for `client.p12` (default `changeit`).
- `OPENSSL=/path/to/openssl` — override the OpenSSL binary.

### 2. Run a Single Case

```bash
# Baseline TLS 1.3 with valid SHA-384 OCSP staple (HttpsURLConnection)
./tools/tls-lab-repro/run_case.sh baseline-good-staple http -- \
  -status_file tools/tls-lab-repro/out/pki/good.der

# TLS 1.3 ChaCha20-only (OkHttp)
./tools/tls-lab-repro/run_case.sh tls13-chacha-only okhttp3 -- \
  -tls1_3 -ciphersuites TLS_CHACHA20_POLY1305_SHA256 \
  -status_file tools/tls-lab-repro/out/pki/good.der

# Mutual TLS with client PKCS#12 passed via EXTRA_EXTRAS
CLIENT_P12_B64="$(cat tools/tls-lab-repro/out/pki/client.p12.b64)"
EXTRA_EXTRAS="-e client_p12_b64 $CLIENT_P12_B64 -e client_p12_pass changeit" \
./tools/tls-lab-repro/run_case.sh mtls-required-with-cert http -- \
  -Verify 1 -CAfile tools/tls-lab-repro/out/pki/client-ca.crt \
  -status_file tools/tls-lab-repro/out/pki/good.der
```

### 3. Run Session Resumption Tests

```bash
# In-app repeat=2 against a single persistent s_server (recommended)
REPEAT=2 ./tools/tls-lab-repro/run_resumption.sh resumption-tls13 http -- \
  -status_file tools/tls-lab-repro/out/pki/good.der

# Two sequential app launches against a single persistent s_server (TLS 1.2)
LAUNCHES=2 ./tools/tls-lab-repro/run_resumption.sh resumption-tls12 okhttp3 -- \
  -no_tls1_3 -status_file tools/tls-lab-repro/out/pki/good.der
```

### 4. Run the Full Matrix

```bash
SERIAL=<device-serial> ./tools/tls-lab-repro/run_matrix.sh
```

`run_matrix.sh` automatically queries `adb shell getprop ro.build.version.sdk` on the target device and selects the matching expected profile:
- **API ≤ 36 (Android 16 and below)**: `expected_fixed_api36.tsv` (TLS 1.2 only; `baseline-good-staple` negotiates TLS 1.2, `tls13-chacha-only` and `tls13-aes128-only` fail with `protocol_version`, `resumption-repeat` resumes TLS 1.2).
- **API 37+ (Android 17 and above)**: `expected_fixed.tsv` (TLS 1.2 + TLS 1.3; `baseline-good-staple` negotiates TLS 1.3, `tls13-aes128-only` returns `200`, `tls13-chacha-only` fails on unapproved cipher selection).

You can override the automatic selection with `EXPECTED=` (either `api36`, `api37`, or a path to a custom TSV file; `EXPECTED_FILE=` is also accepted as an alias):

```bash
# Explicitly select the API <= 36 profile or a custom TSV
EXPECTED=api36 ./tools/tls-lab-repro/run_matrix.sh
EXPECTED=/path/to/custom.tsv ./tools/tls-lab-repro/run_matrix.sh
```

To verify the Android 16 (API ≤ 36) TLS 1.2 wire-capture OCSP path on an Android 17+ device (debuggable `validator-test-app` builds only), pass the test-only `force_tls12_wire` extra together with `EXPECTED=api36`:

```bash
EXTRA_EXTRAS="-e force_tls12_wire true" EXPECTED=api36 ./tools/tls-lab-repro/run_matrix.sh
```

The selected profile and device API level are recorded at the top of `out/matrix_report.md`. The script exits `0` only if every case across both `http` and `okhttp3` matches the selected expected table.

---

## Environment Variables

| Variable | Default | Description |
|---|---|---|
| `OPENSSL` | `/opt/homebrew/bin/openssl` (or `openssl`) | OpenSSL binary path |
| `ADB` | `adb` | `adb` binary path |
| `SERIAL` | *(unset)* | Target device serial (`adb -s "$SERIAL"`) |
| `PORT` | `9443` | TCP port for `s_server` and `adb reverse` |
| `PKG` | `com.example.niap.cert.ext.testapp` | Installed test app package name |
| `OUT` | `tools/tls-lab-repro/out` | Root output directory for PKI, logs, and reports |
| `OCSP_DAYS` | `30` | OCSP staple validity in days (`gen_pki.sh`) |
| `P12_PASS` | `changeit` | Password for `client.p12` (`gen_pki.sh`, `run_matrix.sh`) |
| `EXTRA_EXTRAS` | *(empty)* | Additional `am start` flags forwarded by `run_case.sh` / `run_resumption.sh` |
| `REPEAT` | *(unset)* | In-app repeat count (`-e repeat N`) for `run_resumption.sh` |
| `LAUNCHES` | `2` (or `1` if `REPEAT` is set) | Sequential app launches for `run_resumption.sh` |
| `TYPES` | `http okhttp3` | Client stacks tested by `run_matrix.sh` |
| `EXPECTED` | *(auto-detected from `ro.build.version.sdk`)* | Override expected profile (`api36`, `api37`) or TSV path (`EXPECTED_FILE` is also supported as an alias) |

---

## Reading Results

- **One-line summary (`run_case.sh`)**: Tab-separated `key=value` fields:
  ```text
  case=baseline-good-staple	type=http	result=200	protocol=TLSv1.3	cipher=TLS_AES_128_GCM_SHA256	staple=yes	detail=HTTP 200
  ```
- **Per-connection resumption output (`run_resumption.sh`)**: One `conn=N` line per `ClientHello` showing `client_psk`, `client_ticket`, `client_sid`, `server_reused`, `protocol`, and `cipher`, followed by a final `case=...` summary line (`result=RESUMED` when all HTTP requests return `200` and at least one connection reused the session).
- **Raw logs**: Saved in `out/logs/<case>.<type>.server.txt` (full OpenSSL `-trace`) and `out/logs/<case>.<type>.client.txt` (PID-scoped `logcat -b main -b crash`).
- **Matrix report**: Written to `out/matrix_report.md`, listing expected vs. actual outcomes and `PASS`/`MISMATCH` status for every `(case, type)` pair.

---

## Evaluation Lab Reuse Guide

An independent NIAP evaluation lab can reuse this harness directly without modifying the Android platform or rebuilding the test app:

1. **Install the submitted `validator-test-app` APK** on the target Android device and verify its SHA-256 hash.
2. **Establish `adb reverse tcp:9443 tcp:9443`** so the device reaches the lab's host OpenSSL server over USB without external network dependencies.
3. **Generate fresh PKI material** with `./tools/tls-lab-repro/gen_pki.sh` (or place lab-issued certificates and OCSP responses in `PKI_DIR` using the same filenames: `ca.b64`, `server.crt`, `server.key`, `good.der`, `revoked.der`, `badsigner.der`, `corrupt.der`, `good-sha256.der`, `client-ca.crt`, `client.p12.b64`).
4. **Execute `./tools/tls-lab-repro/run_matrix.sh`** to test all five evaluation areas across both `HttpsURLConnection` (`http`) and `OkHttp` (`okhttp3`):
   - **TLS 1.3 / 1.2 cipher suite enforcement** (`tls13-chacha-only`, `tls13-aes128-only`, `tls12-chacha-only`, `tls12-approved`)
   - **Stapled OCSP validation** (`baseline-good-staple`, `staple-revoked`, `staple-badsigner`, `staple-corrupt`, `staple-sha256`, `no-staple`)
   - **Mutual TLS client authentication** (`mtls-required-no-cert`, `mtls-required-with-cert`)
   - **Session resumption** (`resumption-repeat`)
5. **Archive `out/matrix_report.md` and `out/logs/`** as objective test evidence (both full TLS wire traces and device-side `NetworkWorker` logs are retained per test case).
