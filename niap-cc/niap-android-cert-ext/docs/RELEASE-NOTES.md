# Release Notes — NIAP Android TLS/X.509 Library (`cert-lib`) Resubmission

**Baseline compared against:** `2026-11-19` submission (`submission/2026-11-19`, commit `3ee0ecc`)  
**Target track:** App-level library (`cert-lib`, `validator-test-app`, `cert-manager`, `cert-test-app`)  
**Audience:** NIAP evaluation laboratory and internal security reviewer

---

## 1. Summary

This resubmission resolves all five TLS and X.509 findings reported by the evaluation laboratory against the `2026-11-19` package (`validator-test-app` v1.0 / `cert-lib`):

1. Unapproved TLS 1.3 cipher suite (`TLS_CHACHA20_POLY1305_SHA256`) can no longer be negotiated.
2. Stapled OCSP responses are now unconditionally parsed and verified for revocation status, responder authorization, signature validity, and `FIA_X509_EXT.1.1` cryptographic constraints (SHA-384/SHA-512; EC P-384/P-521 or RSA ≥ 3072).
3. Missing stapled OCSP responses are hard-rejected (fail-closed, no override).
4. Mutual TLS (client-certificate authentication) is supported in `NiapCertHelper` and `validator-test-app`.
5. TLS session resumption is enabled via cached `SSLContext` reuse and testable in `validator-test-app`.

All app-level code uses **public Android SDK APIs only** (zero non-SDK / hidden platform API dependencies) and has been verified on stock-policy Android 17 (API 37) and Android 16 (API 36) devices with `26/26` matrix pass and `0` hidden-API denials on both.

---

## 2. Lab Findings, Fixes, and Verification Evidence

| Lab Finding (`2026-11-19`) | Root Cause & Fix | Verification Evidence (`http` & `okhttp3`) |
|---|---|---|
| **1. TLS 1.3 ChaCha20 advertised and negotiable** (`tls13-chacha-only` returned HTTP 200) | Added `NiapTlsPolicy` (single source of truth for allowed cipher suites and protocols). On **API 37+**, `VerifiableSSLSocketFactory` (`EmsVerifyingInputStream`) inspects the server's `ServerHello` on the wire and aborts with a fatal `handshake_failure` alert (40) and `SSLHandshakeException` if the server selects any non-allowlisted suite (e.g. `0x1303`). On **API ≤ 36**, TLS 1.3 is not offered at all (TLS 1.2 only; only the 4 allowlisted TLS 1.2 suites appear in `ClientHello`). | **API 37**: `tls13-chacha-only` rejected at `ServerHello` (`Server selected cipher suite 0x1303 (TLS_CHACHA20_POLY1305_SHA256), which is not in the NIAP allowlist`); `tls13-aes128-only` → HTTP 200; `tls12-chacha-only` → `no shared cipher`.<br>**API 36**: `tls13-chacha-only` & `tls13-aes128-only` rejected (`TLSV1_ALERT_PROTOCOL_VERSION`); `ClientHello` advertises only 4 TLS 1.2 suites; `tls12-chacha-only` → `no shared cipher`; `tls12-approved` → HTTP 200. |
| **2. Stapled OCSP not checked (revoked, unauthorized signer, corrupt, and SHA-256 staples accepted)** | Converted `NiapX509TrustManager` and `CombinedTrustManager` to session-aware `X509ExtendedTrustManager` so the platform `TrustManagerImpl` receives the `SSLSocket`/`SSLEngine` session. Added `OcspStapleValidator` to enforce offline-only (`ONLY_END_ENTITY`, `NO_FALLBACK`) revocation checks and `FIA_X509_EXT.1.1` OCSP signature algorithm (SHA-384/SHA-512) and signer key (P-384/P-521 or RSA ≥ 3072) rules. | **API 37 & API 36**: `baseline-good-staple` → HTTP 200; `staple-revoked` → `CertificateRevokedException`; `staple-badsigner` → `Responder's certificate is not authorized to sign OCSP responses`; `staple-corrupt` → `Error verifying OCSP Response's signature`; `staple-sha256` → `OCSP response signature algorithm OID 1.2.840.10045.4.3.2 is not permitted by FIA_X509_EXT.1.1`. |
| **3. Missing OCSP staple accepted** (`no-staple` returned HTTP 200) | `NiapX509TrustManager.verifyStapledOcsp()` unconditionally fails closed if no stapled OCSP response is present for the handshake (no developer override, no CRL/online-OCSP fallback). | **API 37 & API 36**: `no-staple` → `SSLHandshakeException: Revocation status unavailable: server did not staple an OCSP response (OCSP stapling is required)`. |
| **4. Mutual authentication (mTLS) not testable** | Added `X509KeyManager` overloads to `NiapCertHelper` (`openConnection`, `createSSLSocketFactory`, `configureOkHttp`), routed `NiapCertManager.getSslSocketFactory(...)` and `verifyMtls(...)` through `NiapCertHelper`, deprecated `NiapCertManager.getSslContext(...)`, and added `client_p12_b64` / `client_p12_pass` intent extras to `validator-test-app`. | **API 37 & API 36**: `mtls-required-with-cert` → HTTP 200 (server trace confirms `depth=1 CN=NIAP Lab Repro Client CA`, `depth=0 CN=niap-test-client`); `mtls-required-no-cert` → rejected (`TLSV1_ALERT_CERTIFICATE_REQUIRED` on TLS 1.3 / `SSLV3_ALERT_HANDSHAKE_FAILURE` on TLS 1.2). |
| **5. Session resumption not testable** (`Reused=0` across requests) | `NiapCertHelper` now caches `SSLContext`, `NiapX509TrustManager`, and `VerifiableSSLSocketFactory` per `(TrustAnchorOptions, SHA-256(anchors), keyManager identity, requireEms)`. `validator-test-app` preserves the singleton across sequential requests and adds the `repeat` extra (closing each TCP connection via `Connection: close` + `disconnect()` / `connectionPool.evictAll()` to force fresh TLS handshakes against the shared session cache). | **API 37**: `resumption-repeat` → `RESUMED` (TLS 1.3 `psk(41)`), `resumption-tls12` → `RESUMED` (TLS 1.2 ticket), `resumption-tls12-noticket` → `RESUMED` (TLS 1.2 session ID).<br>**API 36**: all three resumption modes → `RESUMED` over TLS 1.2 (tickets and session IDs, app `resumed=true`). |

---

## 3. Platform-Version-Dependent Behavior (API ≤ 36 vs. API 37+)

Stock-policy Android 16 (API 36) devices do not expose `javax.net.ssl.ExtendedSSLSession.getStatusResponses()` at runtime, and reflecting on Conscrypt's internal session class is denied by hidden-API enforcement. Because TLS 1.3 encrypts the server `Certificate` and `status_request` extensions, an app-level library cannot read TLS 1.3 OCSP staples without public platform API support. In TLS 1.2, however, the server's `CertificateStatus` message is sent in plaintext before `ChangeCipherSpec`.

`cert-lib` probes `ExtendedSSLSession.getStatusResponses()` once at runtime (`NiapTlsPolicy.isPublicStapleApiAvailable`) and adapts automatically:

| Behavior | Android 16 and below (API ≤ 36) | Android 17 and above (API 37+) |
|---|---|---|
| **Protocols offered** | **TLS 1.2 only**, regardless of `<enforce-tls-1-2>`. TLS 1.3 is omitted from `ClientHello`. | **TLS 1.2 + TLS 1.3** by default (`<enforce-tls-1-2>false</enforce-tls-1-2>`), or **TLS 1.2 only** if `<enforce-tls-1-2>true</enforce-tls-1-2>`. |
| **OCSP staple source** | Plaintext TLS 1.2 `CertificateStatus` handshake message captured on the wire (`Tls12HandshakeTap` + `WireOcspRegistry` for `SSLSocket`). | Public `javax.net.ssl.ExtendedSSLSession.getStatusResponses()` API. |
| **TLS 1.3-only servers** | **Unsupported** — fails with `TLSV1_ALERT_PROTOCOL_VERSION`. | **Supported** (subject to NIAP cipher allowlist and valid OCSP staple). |
| **`SSLEngine` connections** | **Fail closed** (wire capture requires `SSLSocket`). | **Supported** via `ExtendedSSLSession.getStatusResponses()`. |
| **TLS 1.3 cipher advertisement** | No TLS 1.3 suites are advertised in `ClientHello`. | Platform Conscrypt always advertises all 3 TLS 1.3 suites (including ChaCha20) when TLS 1.3 is enabled; `VerifiableSSLSocketFactory` rejects any unapproved suite at `ServerHello` before handshake completion, so ChaCha20 is never negotiated. |

> **Requirement for TLS 1.3 with mandatory OCSP stapling on API ≤ 36:** The **OS-integrated (platform) version** is required on Android 16 and below, because only platform code can access encrypted TLS 1.3 stapled OCSP responses inside the TLS stack.

---

## 4. Other Changes Since `2026-11-19`

* **Session-aware trust manager & fail-closed session-less path**: `NiapX509TrustManager` and `CombinedTrustManager` extend `X509ExtendedTrustManager`; the legacy 2-argument `checkServerTrusted(chain, authType)` fails closed because it lacks an `SSLSession` to verify OCSP stapling.
* **Extended Master Secret (EMS, RFC 7627)**: Enforced on all TLS 1.2 handshakes (`<require-extended-master-secret>true</require-extended-master-secret>`). Servers omitting extension `0x0017` are aborted with a fatal alert and `SSLHandshakeException`.
* **Cipher allowlist validation**: `NiapTlsPolicy.APPROVED_SUITES` (`0x1301`, `0x1302`, `0xC02B`, `0xC02F`, `0xC02C`, `0xC030`) is the AEAD subset of the NIST SP 800-52 Rev. 2 recommended cipher suites supported by the platform TLS stack (AES-CCM suites are also SP 800-52 Rev. 2-approved but are not offered by the platform TLS stack; ChaCha20-Poly1305 is not a FIPS-approved algorithm and is therefore refused). XML `<allowed-cipher-suites>` may only narrow this list further (e.g. AES-256-only if an evaluation requires it); any unknown or non-approved suite throws `IllegalArgumentException` at config load.
* **`SSLContext` caching & client certificates**: `NiapCertHelper` caches `SSLContext`/`TrustManager`/`SSLSocketFactory` tuples to preserve session caches and adds `X509KeyManager` overloads. `NiapCertManager.getSslContext(...)` is `@Deprecated`.
* **Hostname verification & `EstClient` fail-closed**: Removed permissive `hostnameVerifier { _, _ -> true }` bypasses from `EstClient` and `CertTestActivity`. `EstClient.acquireCertificate()` now fails closed on custom CA PEM parsing/configuration errors instead of falling back to system CAs.
* **Key-type validation restored**: `NiapCertValidator` explicitly rejects unsupported public key types (anything other than EC or RSA) rather than silently allowing them.
* **Hidden-API guards**: Added static scanner `tools/check-no-hidden-api.sh`, configured Android Lint (`PrivateApi`, `DiscouragedPrivateApi`, `SoonBlockedPrivateApi`, `BlockedPrivateApi`) as fatal errors across app-level modules, and added PID-scoped `hiddenapi` logcat auditing to `tools/tls-lab-repro`.
* **Build & packaging improvements**: Dynamic `testbedRoot` resolution in `settings.gradle.kts`, `-PskipTestbedCopy=true` opt-out to avoid writing outside the repository, and `tools/package-submission.sh` (runs hidden-API checks, Lint, unit tests, builds AAR/APKs, and emits `MANIFEST.txt` + `SHA256SUMS`).
* **`validator-test-app` testability & build identity**:
  * Added `client_p12_b64`, `client_p12_pass`, `repeat`, and debuggable-only `force_tls12_wire` intent extras.
  * Added `versionName = "1.1.0"` (`versionCode = 2`), `BuildConfig.BUILD_TIME`, and `BuildConfig.GIT_SHA`, logged (`I/TestApp : Build: ...`) and displayed on launch.
* **Documentation**: Updated `README.md`, added evaluated-configuration guidance in `docs/AGD-TLS-guidance.md`, and added the reusable host harness in `tools/tls-lab-repro/`.

---

## 5. Verification Summary

All device tests were run under **stock hidden-API policy** (`hidden_api_policy = null`, `hidden_api_policy_pre_p_apps = null`, `hidden_api_policy_p_apps = null`) against OpenSSL 4.1.0 via `adb reverse tcp:9443 tcp:9443`, testing both `HttpsURLConnection` (`http`) and `OkHttp` (`okhttp3`).

| Target / Check | Environment / Build | Result |
|---|---|---|
| **Android 17 (API 37) device matrix** | Pixel 8 (`shiba`), `google/shiba/shiba:17/CP4A.261205.008.B2/16937301:userdebug/dev-keys`, auto-selected `api37+` profile (TLS 1.2 + 1.3, public `ExtendedSSLSession` API) | **26 / 26 PASS**; **6 / 6 resumption PASS** (TLS 1.3 PSK, TLS 1.2 ticket, TLS 1.2 SID); **0** hidden-API denials / **0** `niap` warnings |
| **Android 17 (API 37) forced TLS 1.2 wire-capture** | Same Pixel 8 (`shiba`) with debuggable-only `force_tls12_wire=true` (`api36` profile) + default-mode sanity check | **26 / 26 PASS** (+ 2 / 2 default TLS 1.3 sanity PASS); **6 / 6 resumption PASS**; **0** hidden-API denials / **0** `niap` warnings |
| **Android 16 (API 36) device matrix** | Pixel (`stallion`), `google/stallion/stallion:Baklava/BP2A.250805.062/eng.wkouki:userdebug/dev-keys`, auto-selected `api36` profile (automatic TLS 1.2 pinning + `CertificateStatus` wire capture, no test flags) | **26 / 26 PASS**; **6 / 6 resumption PASS** (TLS 1.2 ticket & SID); **0** hidden-API denials / **0** `niap` warnings |
| **Automated static & unit checks** | `tools/check-no-hidden-api.sh`, Android Lint (`PrivateApi` checks), `:cert-lib:testDebugUnitTest` | **PASS** (0 hidden-API violations, 0 lint errors, all JVM unit tests pass) |

---

## 6. Known Limitations

1. **Mandatory OCSP stapling**: Stapled OCSP is hard-enforced with no override and no CRL/online-OCSP fallback. Endpoints whose CA does not operate an OCSP responder (e.g., Let's Encrypt) or servers that do not staple a valid SHA-384/SHA-512 OCSP response cannot be used.
2. **Resumed sessions**: On resumed TLS handshakes, the platform TLS stack does not re-invoke `checkServerTrusted`; certificate chain and stapled OCSP checks run on full handshakes only.
3. **API ≤ 36 scope**: TLS 1.3-only servers and `SSLEngine`-based connections are unsupported on API ≤ 36 (fail closed). TLS 1.3 with mandatory OCSP stapling on API ≤ 36 requires the OS-integrated platform version.

---

## 7. How to Test

### 7.1 `validator-test-app` Intent Extras (`com.example.niap.cert.ext.testapp/.MainActivity`)

| Extra | Type / Values | Default | Purpose |
|---|---|---|---|
| `openurl` | `String` | `https://www.google.com` | Target HTTPS URL |
| `type` | `http` \| `okhttp3` | `http` | Client stack (`HttpsURLConnection` vs `OkHttpClient`) |
| `ca_b64` | `String` (base64) | *(none)* | Custom trust anchor (DER or PEM) |
| `client_p12_b64` | `String` (base64) | *(none)* | PKCS#12 client certificate + key for mTLS |
| `client_p12_pass` | `String` | `changeit` | Password for `client_p12_b64` |
| `repeat` | `Int` / `String` | `1` | Sequential fresh-connection requests sharing one session cache |
| `force_tls12_wire` | `Boolean` | `false` | **Debuggable test-only hook** (not part of evaluated configuration; throws `IllegalStateException` in release builds) to force the API ≤ 36 TLS 1.2 wire-capture OCSP path on API 37+ |

### 7.2 Automated Harness (`tools/tls-lab-repro`)

```bash
# 1. Install validator-test-app-strict-debug.apk and forward port 9443
adb install -r validator-test-app-strict-debug.apk
adb reverse tcp:9443 tcp:9443

# 2. Generate P-384 / ecdsa-with-SHA384 test PKI, OCSP staples, and client PKCS#12
./tools/tls-lab-repro/gen_pki.sh

# 3. Run the full 26-case matrix (auto-selects expected_fixed.tsv on API 37+ or expected_fixed_api36.tsv on API <= 36)
./tools/tls-lab-repro/run_matrix.sh

# Optional: exercise the API <= 36 TLS 1.2 wire-capture path on an API 37+ device (debuggable build only)
EXTRA_EXTRAS="-e force_tls12_wire true" EXPECTED=api36 ./tools/tls-lab-repro/run_matrix.sh
```

See [tools/tls-lab-repro/README.md](../tools/tls-lab-repro/README.md) and [docs/AGD-TLS-guidance.md](AGD-TLS-guidance.md) for single-case (`run_case.sh`), resumption (`run_resumption.sh`), and direct `adb shell am start` examples.
