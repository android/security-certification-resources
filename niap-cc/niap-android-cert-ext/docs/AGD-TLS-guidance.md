# Administrator and Developer Guidance (AGD): NIAP TLS & X.509 Enforcement (`cert-lib`)

This document provides operational and integration guidance for configuring, integrating, and verifying the `cert-lib` Android TLS/X.509 library in its **NIAP-evaluated configuration**. It is intended for application developers integrating `cert-lib` and for administrators or evaluation laboratories verifying compliance against NIAP TLS client (`FCS_TLSC_EXT.1`) and X.509 (`FIA_X509_EXT.1`) requirements.

---

## 1. Evaluated Configuration Requirements

### 1.1 Required `res/xml/niap_security_config.xml` Settings

Applications integrating `cert-lib` load their policy from `res/xml/niap_security_config.xml` via `NiapCertHelper.getInstance(context)` (if the application does not provide its own XML resource, the library default in `cert-lib/src/main/res/xml/niap_security_config.xml` is loaded).

In the evaluated configuration, the following settings are **required**:

| XML Element | Required Value (Evaluated) | Purpose |
|---|---|---|
| `<niap-rfc8603-strict-sigalg>` | `true` | Enforces SHA-384/SHA-512 signatures and EC P-384/P-521 or RSA ≥ 3072-bit keys on peer certificates. |
| `<allowed-cipher-suites>` | Built-in list or a strict subset of `NiapTlsPolicy.APPROVED_SUITES` | Restricts negotiated cipher suites to NIAP-approved suites (see Section 2). Omitting or leaving empty uses the full built-in allowlist. |
| `<enforce-tls-1-2>` | `false` (default) or `true` (TLS 1.2 only) | On **API 37+**, enables TLS 1.3 and TLS 1.2 when `false`, or pins to TLS 1.2 only when `true`. On **API ≤ 36**, `cert-lib` always runs TLS 1.2 only regardless of this flag (see Section 2.1). |
| `<require-extended-master-secret>` | `true` | Mandates RFC 7627 Extended Master Secret (EMS) on all TLS 1.2 handshakes (`FCS_TLSC_EXT.1`). |
| `<enforce-mandatory-extensions>` | `true` | Requires mandatory X.509 extensions (AKID, SKID, KeyUsage) per `FIA_X509_EXT.1.2`. |
| `<enforce-eku>` | `true` | Requires leaf certificate Extended Key Usage validation. |
| `<required-eku>` | `serverAuth` (or appropriate OID/alias) | Specifies required leaf EKU for TLS server authentication. |
| `<enforce-ca-constraints>` | `true` | Rejects end-entity certificates with `BasicConstraints CA=true`. |
| `<prohibited-tld-wildcards>` | At least `*.COM`, `*.NET`, `*.ORG`, `*.GOV`, `*.EDU` | Blocks overly broad top-level domain wildcard SANs. |
| `<trust-anchor-policy>` | `SYSTEM_CA_ONLY`, `USER_CA_ONLY`, or `BOTH_CA` | Controls which trust anchors are accepted. Use `USER_CA_ONLY` when pinning to a private/enterprise CA; avoid trusting untrusted user CAs in production. |

### 1.2 What the Developer MUST Do
1. **Route all TLS connections through `NiapCertHelper` or `NiapCertManager.getSslSocketFactory(...)`**:
   * Use `NiapCertHelper.getInstance(context).configureOkHttp(...)`, `openConnection(...)`, or `createSSLSocketFactory(...)`.
   * For hardware-backed client certificates managed by `cert-manager`, use `NiapCertManager.getSslSocketFactory(alias, trustedCaPem, requireExtendedMasterSecret = true)` or pass `NiapCertManager.getKeyManager(alias)` to `NiapCertHelper`.
2. **Preserve hostname verification**:
   * For `OkHttpClient`, rely on OkHttp's default RFC 2818/6125 hostname verifier (do not install a permissive `HostnameVerifier`).
   * For `HttpsURLConnection`, use the default verifier or delegate to `NiapCertHelper.checkHostname(hostname, session)`.
3. **Reuse the `NiapCertHelper` singleton**:
   * Keep the singleton alive across requests so the cached `SSLContext` and TLS session cache enable session resumption. Only call `NiapCertHelper.resetInstance()` when intentionally discarding cached TLS state or reloading configuration.
4. **Ensure server infrastructure supports stapled OCSP**:
   * Every TLS server contacted by the application must staple a valid, fresh OCSP response signed with an approved algorithm and key size (see Section 3).

### 1.3 What the Developer MUST NOT Do
1. **Do NOT weaken XML policy flags** (`niap-rfc8603-strict-sigalg`, `require-extended-master-secret`, `enforce-mandatory-extensions`, `enforce-eku`, `enforce-ca-constraints`) to `false` in production or evaluated builds.
2. **Do NOT use `NiapCertManager.getSslContext(...)`**: It is `@Deprecated` because a raw `SSLContext` bypasses `VerifiableSSLSocketFactory` and cannot enforce cipher suite allowlists, protocol pinning, or Extended Master Secret.
3. **Do NOT disable hostname verification** (e.g. `hostnameVerifier { _, _ -> true }`).
4. **Do NOT add non-approved cipher suites to `<allowed-cipher-suites>`**: Any cipher suite name outside `NiapTlsPolicy.APPROVED_SUITES` causes `NiapCertHelper.fromConfig()` to throw `IllegalArgumentException` at startup.
5. **Do NOT replace the `SSLSocketFactory` or `X509TrustManager` configured by `NiapCertHelper`** with platform defaults.

---

## 2. Supported TLS Protocols, Cipher Suites & Platform-Version-Dependent Behavior

### 2.1 Platform-Version-Dependent Behavior (API ≤ 36 vs. API 37+)

Device verification on stock-policy Android 16 (API 36) proved that on **API 36 and below** there is no public SDK API for applications to read stapled OCSP responses from an `SSLSession`: the concrete Conscrypt session method is a blocked hidden API, and `javax.net.ssl.ExtendedSSLSession.getStatusResponses()` does not exist at runtime (it is public API only starting in **API 37** per the Android SDK API-version metadata).

Because TLS 1.3 encrypts the server `Certificate` and `status_request` extensions, an app-level library cannot read TLS 1.3 staples off the wire without platform API support. In TLS 1.2, by contrast, the server's `CertificateStatus` handshake message is transmitted in plaintext prior to `ChangeCipherSpec`, allowing `cert-lib` to read and validate the stapled OCSP response on `SSLSocket` connections without calling any hidden platform API.

Accordingly, `cert-lib` selects its protocol behavior dynamically based on whether the public `ExtendedSSLSession.getStatusResponses()` API is available at runtime:

| Aspect | Android 16 and below (API ≤ 36) | Android 17 and above (API 37+)* |
|---|---|---|
| **Protocols offered** | **TLS 1.2 only**, regardless of `<enforce-tls-1-2>`. TLS 1.3 is not offered. | **TLS 1.2 + TLS 1.3** when `<enforce-tls-1-2>false</enforce-tls-1-2>` (default), or **TLS 1.2 only** when `<enforce-tls-1-2>true</enforce-tls-1-2>`. |
| **How the OCSP staple is read** | Extracted from the plaintext TLS 1.2 `CertificateStatus` handshake message on the wire (`SSLSocket`). | Read from the session via the public `javax.net.ssl.ExtendedSSLSession.getStatusResponses()` API. |
| **TLS 1.3-only servers** | **Unreachable** — handshake fails with a `protocol_version` alert because TLS 1.3 is not offered. | **Reachable** (subject to NIAP cipher allowlist and valid stapled OCSP response). |
| **Cipher suite advertisement** | Only allowlisted TLS 1.2 suites are advertised; TLS 1.3 suites (including `TLS_CHACHA20_POLY1305_SHA256`) are not advertised at all. | When TLS 1.3 is enabled, platform Conscrypt always advertises `TLS_AES_128_GCM_SHA256`, `TLS_AES_256_GCM_SHA384`, and `TLS_CHACHA20_POLY1305_SHA256`; `cert-lib` rejects any non-allowlisted suite selected by the server (see Section 2.4). |
| **`SSLEngine`-based connections** | **Fail closed** — cannot access staples without the public platform API. | Supported via `ExtendedSSLSession.getStatusResponses()`. |
| **Revocation enforcement** | OCSP stapling only, hard-fail (no CRL or online OCSP fallback). | OCSP stapling only, hard-fail (no CRL or online OCSP fallback). |

*\*API 37+ behavior still has to be verified on an Android 17 device.*

> **Requirement for TLS 1.3 with Mandatory OCSP Stapling on API ≤ 36:**
> To enforce mandatory OCSP stapling with **TLS 1.3** on Android 16 (API 36) and below, the **OS-integrated (platform) version** is required, because only platform code has access to the encrypted TLS 1.3 stapled OCSP response inside the TLS stack.

### 2.2 Supported Protocols
* **API 37+ with `<enforce-tls-1-2>false</enforce-tls-1-2>` (default)**: **TLS 1.3** (`TLSv1.3`) and **TLS 1.2** (`TLSv1.2`) are enabled. TLS 1.1 and earlier are disabled by the Android platform (`minSdk = 32+`).
* **API ≤ 36 (automatic) or API 37+ with `<enforce-tls-1-2>true</enforce-tls-1-2>`**: Only **TLS 1.2** (`TLSv1.2`) is enabled; TLS 1.3 is disabled and omitted from `ClientHello`.
* **Extended Master Secret (EMS)**: On every TLS 1.2 handshake (when `<require-extended-master-secret>true</require-extended-master-secret>`), `VerifiableSSLSocketFactory` inspects the `ServerHello` and rejects the connection with a fatal `handshake_failure` alert if the `extended_master_secret` extension (`0x0017`) is absent.

### 2.3 Approved Cipher Suites (`NiapTlsPolicy.APPROVED_SUITES`)

The built-in allowlist is the **AEAD subset of the NIST SP 800-52 Rev. 2 recommended cipher suites supported by the platform TLS stack**. (AES-CCM suites are also SP 800-52 Rev. 2-approved but are not offered by the platform TLS stack; ChaCha20-Poly1305 is not a FIPS-approved algorithm, which is why the library refuses it.)

| Protocol | Cipher Suite Name | IANA Code Point |
|---|---|---|
| TLS 1.3 *(API 37+ only)* | `TLS_AES_128_GCM_SHA256` | `0x1301` |
| TLS 1.3 *(API 37+ only)* | `TLS_AES_256_GCM_SHA384` | `0x1302` |
| TLS 1.2 | `TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256` | `0xC02B` |
| TLS 1.2 | `TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256` | `0xC02F` |
| TLS 1.2 | `TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384` | `0xC02C` |
| TLS 1.2 | `TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384` | `0xC030` |

XML `<allowed-cipher-suites>` may only narrow this table further (for example, AES-256-only if an evaluation requires it).

### 2.4 Platform TLS 1.3 Cipher Suite Advertisement Limitation (API 37+)
On **API 37+** when TLS 1.3 is enabled, the Android platform TLS provider (Conscrypt) hard-codes the set of TLS 1.3 cipher suites advertised in `ClientHello`: it **always** offers `TLS_AES_128_GCM_SHA256` (`0x1301`), `TLS_AES_256_GCM_SHA384` (`0x1302`), and `TLS_CHACHA20_POLY1305_SHA256` (`0x1303`), and ignores application calls to `SSLSocket.setEnabledCipherSuites(...)` for TLS 1.3 suites.

To guarantee that no unapproved TLS 1.3 suite can be negotiated:
1. For **TLS 1.2**, the allowlist is applied directly to the socket and OkHttp `ConnectionSpec`, so only approved TLS 1.2 suites appear in `ClientHello`.
2. For **TLS 1.3** (API 37+), `VerifiableSSLSocketFactory` (`ServerHelloValidator`) parses the server's `ServerHello` on the underlying socket stream before application data or handshake completion proceeds. If the server selects any cipher suite outside the configured allowlist (for example, `0x1303` / `TLS_CHACHA20_POLY1305_SHA256`), the library immediately transmits a fatal TLS `handshake_failure` alert (`0x02 0x28`), shuts down output, and throws `SSLHandshakeException`.
3. Consequently, on API 37+ when TLS 1.3 is enabled, `TLS_CHACHA20_POLY1305_SHA256` may appear in the `ClientHello` cipher list due to platform Conscrypt behavior, **but it is never negotiated**.
4. On **API ≤ 36** (where TLS 1.3 is not offered), or on **API 37+** with `<enforce-tls-1-2>true</enforce-tls-1-2>`, no TLS 1.3 cipher suites appear in `ClientHello` at all.

---

## 3. Certificate Revocation Behavior (OCSP Stapling Only)

* **Offline Stapled OCSP Only**: `cert-lib` validates revocation exclusively via **TLS OCSP stapling** (RFC 6066 `status_request`). It performs **no CRL downloading or checking**, **no online OCSP HTTP queries**, and **no outbound network access** during revocation checking (`PKIXRevocationChecker` configured with `ONLY_END_ENTITY` and `NO_FALLBACK`).
* **Hard-Fail Enforcement (No Override)**: During every full server handshake, `NiapX509TrustManager` obtains the stapled OCSP response — via the plaintext TLS 1.2 `CertificateStatus` handshake message on **API ≤ 36** (`SSLSocket`), or via `ExtendedSSLSession.getStatusResponses()` on **API 37+** — and validates it with `OcspStapleValidator`. (`SSLEngine`-based connections fail closed when the public platform API is unavailable.) Connections are **unconditionally rejected** if the staple is:
  * Missing or empty
  * Revoked (`REVOKED`) or `UNKNOWN`
  * Stale/expired or not yet valid (`thisUpdate` / `nextUpdate`)
  * Malformed DER or non-successful `OCSPResponseStatus`
  * Signed by an untrusted or unauthorized responder, or failing signature verification
  * Signed with a non-compliant algorithm or key size
* **OCSP Cryptographic Constraints (`FIA_X509_EXT.1.1`)**:
  * **Allowed signature algorithms**:
    * `ecdsa-with-SHA384` (`1.2.840.10045.4.3.3`)
    * `ecdsa-with-SHA512` (`1.2.840.10045.4.3.4`)
    * `sha384WithRSAEncryption` (`1.2.840.113549.1.1.12`)
    * `sha512WithRSAEncryption` (`1.2.840.113549.1.1.13`)
  * **Allowed OCSP signer keys** (embedded responder certificate if present, otherwise the issuing CA certificate):
    * ECDSA on **P-384** or **P-521**
    * RSA with modulus **≥ 3072 bits**
* **Resumed Sessions**: On resumed TLS handshakes, the platform TLS stack does not re-invoke `checkServerTrusted`; certificate chain and stapled OCSP checks therefore run on **full handshakes only**.
* **Operational Compatibility Note**: Because stapled OCSP is mandatory with no override, endpoints whose issuing CA does not operate an OCSP responder (for example, Let's Encrypt, which discontinued OCSP service in 2025) or servers that do not staple a compliant OCSP response cannot be used with `cert-lib`.

---

## 4. Mutual TLS (Client Certificate Authentication) Setup

`cert-lib` supports mutual TLS (mTLS) through two equivalent paths, both of which enforce the full NIAP TLS policy (cipher allowlist, protocol pinning, EMS, X.509 validation, and hard-fail OCSP stapling):

### 4.1 Application-Provided `X509KeyManager`
Load the client credential (for example from a PKCS#12 keystore or Android KeyStore) into a standard `X509KeyManager` and pass it to `NiapCertHelper`:

```kotlin
val helper = NiapCertHelper.getInstance(context)

// OkHttp
val client = helper.configureOkHttp(
    builder = OkHttpClient.Builder(),
    trustAnchors = customAnchors, // or null to use configured policy
    options = NiapCertHelper.TrustAnchorOptions.USER_CA_ONLY,
    keyManager = clientKeyManager
).build()

// HttpsURLConnection
val conn = helper.openConnection(
    url = URL("https://mtls.example.gov/"),
    trustAnchors = customAnchors,
    options = NiapCertHelper.TrustAnchorOptions.USER_CA_ONLY,
    keyManager = clientKeyManager
)
```

### 4.2 Hardware-Backed Credentials via `cert-manager`
When private keys are enrolled and isolated inside the `cert-manager` service:

```kotlin
val certManager = NiapCertManager(context)
val socketFactory = certManager.getSslSocketFactory(
    alias = "client_alias",
    trustedCaPem = serverCaPem,
    requireExtendedMasterSecret = true
)
```

Alternatively, pass `certManager.getKeyManager("client_alias")` into `NiapCertHelper.configureOkHttp(...)` or `NiapCertHelper.openConnection(...)`. Do **not** use the deprecated `NiapCertManager.getSslContext(...)`.

---

## 5. Session Resumption Behavior

* **Mechanism**: Session resumption is performed by the Android platform TLS stack — **TLS 1.2 session tickets / session IDs** (all supported API levels) and **TLS 1.3 pre-shared keys (`NewSessionTicket` / `pre_shared_key`)** on API 37+ when TLS 1.3 is enabled.
* **Caching Scope**: `NiapCertHelper` caches one `SSLContext` (and its `NiapX509TrustManager` and `VerifiableSSLSocketFactory`) per unique tuple:
  `(TrustAnchorOptions, SHA-256(anchor certificates), keyManager identity, requireExtendedMasterSecret)`.
* **Requirements for Resumption**:
  1. Reuse the same `NiapCertHelper` singleton across connections (do not call `NiapCertHelper.resetInstance()` between requests).
  2. When using mTLS, pass the same `X509KeyManager` object reference so the cache key matches.
  3. The peer server must issue session tickets (TLS 1.2/1.3) or support session ID caching (TLS 1.2).
* **Cache Invalidation**: Calling `NiapCertHelper.resetInstance()` clears all cached `SSLContext` instances and discards the client TLS session cache.
* **Security Note**: As noted in Section 3, resumed handshakes reuse the validated session state and do not re-run `checkServerTrusted` or stapled OCSP verification.

---

## 6. Error Messages and Troubleshooting

All TLS handshake and certificate/OCSP failures surface to callers as `javax.net.ssl.SSLHandshakeException` (with underlying `CertificateException` / `CertPathValidatorException` causes where applicable).

| Failure Condition | Representative Exception Message | Remediation |
|---|---|---|
| TLS 1.3-only server contacted from Android 16 or below (API ≤ 36) | `javax.net.ssl.SSLHandshakeException: ... TLSV1_ALERT_PROTOCOL_VERSION` | Expected on API ≤ 36 because `cert-lib` offers TLS 1.2 only when `ExtendedSSLSession.getStatusResponses()` is unavailable. Enable TLS 1.2 (with an approved cipher suite, EMS, and OCSP stapling) on the server, run on API 37+, or deploy the OS-integrated platform version. |
| Platform OCSP staple API unavailable (e.g., `SSLEngine` on API ≤ 36) | `Revocation status unavailable: platform API (ExtendedSSLSession.getStatusResponses) unavailable` | Expected fail-closed rejection when the public API is absent and wire-level TLS 1.2 `CertificateStatus` capture is not available (`SSLEngine`). Use `SSLSocket`-based stacks (`HttpsURLConnection` / `OkHttp` via `NiapCertHelper`), run on API 37+, or deploy the OS-integrated platform version. |
| Server selected unapproved cipher suite (API 37+ TLS 1.3, e.g. ChaCha20) | `javax.net.ssl.SSLHandshakeException: Server selected cipher suite 0x1303 (TLS_CHACHA20_POLY1305_SHA256), which is not in the NIAP allowlist` | Configure server to select an approved suite from `NiapTlsPolicy.APPROVED_SUITES`. |
| TLS 1.2 server omitted Extended Master Secret | `javax.net.ssl.SSLHandshakeException: TLS ServerHello (0x303) omitted mandatory extended_master_secret (EMS) extension` | Enable RFC 7627 Extended Master Secret on the TLS 1.2 server (or negotiate TLS 1.3 on API 37+). |
| Server did not staple an OCSP response | `Revocation status unavailable: server did not staple an OCSP response (OCSP stapling is required)` | Enable OCSP stapling (RFC 6066) on the server using a CA that supports OCSP. |
| Stapled OCSP response reports revoked certificate | `Stapled OCSP verification failed (REVOKED): ...` | Expected rejection for revoked certificates; replace the server certificate. |
| Stapled OCSP response expired, corrupt, or untrusted signer | `Stapled OCSP verification failed (UNDETERMINED_REVOCATION_STATUS): ...` or `Malformed DER in stapled OCSP response: ...` | Refresh the server's OCSP staple and verify responder certificate chain/delegation. |
| OCSP response signed with SHA-256 or weak algorithm | `OCSP response signature algorithm OID 1.2.840.10045.4.3.2 is not permitted by FIA_X509_EXT.1.1 (allowed: [1.2.840.10045.4.3.3, 1.2.840.10045.4.3.4, 1.2.840.113549.1.1.12, 1.2.840.113549.1.1.13])` | Reconfigure OCSP responder to sign responses with SHA-384 or SHA-512. |
| OCSP responder key too weak | `OCSP signer EC key field size 256 bits is not permitted by FIA_X509_EXT.1.1 (must be P-384 or P-521)` or `OCSP signer RSA key size 2048 bits is less than minimum 3072 bits required by FIA_X509_EXT.1.1` | Provision an OCSP responder key using EC P-384/P-521 or RSA ≥ 3072 bits. |
| Unapproved cipher suite in `niap_security_config.xml` | `IllegalArgumentException: Cipher suite '<name>' is not in the NIAP-approved allowlist. Approved suites: ...` | Remove non-approved suites from `<allowed-cipher-suites>`. |
| Server requires mTLS but client supplied no certificate | `javax.net.ssl.SSLProtocolException: ... TLSV1_ALERT_CERTIFICATE_REQUIRED` | Supply an `X509KeyManager` to `NiapCertHelper` or use `NiapCertManager.getSslSocketFactory(...)`. |

---

## 7. Verification with `validator-test-app` and `tools/tls-lab-repro`

Evaluators and developers can verify all TLS, OCSP stapling, mutual TLS, and session resumption requirements on a physical Android device using the packaged `validator-test-app-strict-debug.apk` and the host-side OpenSSL harness in `tools/tls-lab-repro/`.

### 7.1 Prerequisites & Setup
1. Install `validator-test-app-strict-debug.apk` on the Android device and verify its SHA-256 against `SHA256SUMS` (the app also displays and logs its `versionName`, build time, and git SHA at launch).
2. Forward device port `9443` to the host over USB:
   ```bash
   adb reverse tcp:9443 tcp:9443
   ```
3. Generate the NIAP-compliant P-384 / `ecdsa-with-SHA384` test PKI, OCSP staples (`good`, `revoked`, `badsigner`, `corrupt`, `good-sha256`), and client PKCS#12 keystore:
   ```bash
   ./tools/tls-lab-repro/gen_pki.sh
   ```

### 7.2 Full Automated Matrix
Run all test cases across both `HttpsURLConnection` (`http`) and `OkHttp` (`okhttp3`):
```bash
./tools/tls-lab-repro/run_matrix.sh
```
The harness queries `adb shell getprop ro.build.version.sdk` on the connected device and automatically selects the matching expected profile:
* **API ≤ 36**: `tools/tls-lab-repro/expected_fixed_api36.tsv` (TLS-1.2-only profile; `baseline-good-staple` negotiates TLS 1.2, `tls13-chacha-only` and `tls13-aes128-only` fail with `protocol_version`, `resumption-repeat` resumes TLS 1.2).
* **API 37+**: `tools/tls-lab-repro/expected_fixed.tsv` (TLS 1.2 + TLS 1.3 profile).

Override the profile explicitly with `EXPECTED=api36`, `EXPECTED=api37`, or `EXPECTED=/path/to/table.tsv` (`EXPECTED_FILE=` is also accepted). The harness records the detected device API level and expected profile used in `tools/tls-lab-repro/out/matrix_report.md`, along with full OpenSSL `-trace` logs and PID-scoped device `logcat` captures under `tools/tls-lab-repro/out/logs/`.

**Test-Only Wire-Capture Override (`force_tls12_wire`):** For cross-version verification (exercising the API ≤ 36 TLS 1.2 wire-capture OCSP path on an API 37+ device), `cert-lib` provides `NiapTlsPolicy.setForceTls12WireCaptureForTesting(context, enabled)` (exposed via the `force_tls12_wire` intent extra in `validator-test-app`). This hook is strictly test-only: it is honoured only when `ApplicationInfo.FLAG_DEBUGGABLE` is set, throws `IllegalStateException` in non-debuggable/release builds, and is **not** part of the evaluated configuration.

### 7.3 Manual Single-Case & Direct `adb` Testing
To exercise individual scenarios directly via `validator-test-app`:

```bash
CA_B64="$(tr -d '\r\n' < tools/tls-lab-repro/out/pki/ca.b64)"
CLIENT_P12_B64="$(tr -d '\r\n' < tools/tls-lab-repro/out/pki/client.p12.b64)"

# Single case via harness (example: reject TLS 1.3 ChaCha20)
./tools/tls-lab-repro/run_case.sh tls13-chacha-only http -- \
  -tls1_3 -ciphersuites TLS_CHACHA20_POLY1305_SHA256 \
  -status_file tools/tls-lab-repro/out/pki/good.der

# Session resumption via harness (2 sequential requests in one app process)
REPEAT=2 ./tools/tls-lab-repro/run_resumption.sh resumption-tls13 http -- \
  -status_file tools/tls-lab-repro/out/pki/good.der

# Direct adb launch with mTLS client certificate and repeat=2
adb shell am start -S -W -n com.example.niap.cert.ext.testapp/.MainActivity \
  -e openurl "https://localhost:9443/" \
  -e type okhttp3 \
  -e ca_b64 "$CA_B64" \
  -e client_p12_b64 "$CLIENT_P12_B64" \
  -e client_p12_pass changeit \
  -e repeat 2
```

For full harness options and lab reuse instructions, see [tools/tls-lab-repro/README.md](../tools/tls-lab-repro/README.md).
