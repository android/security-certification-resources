# NIAP Android Certificate Extension & Lifecycle Validator

A comprehensive Android security framework and service designed to enforce strict **NIAP (National Information Assurance Partnership)** Common Criteria requirements for TLS transport security, X.509 certificate validation, and secure certificate lifecycle management.

For formal evaluated-configuration guidance (AGD), see [docs/AGD-TLS-guidance.md](docs/AGD-TLS-guidance.md).

---

## 📖 Background & Problem

By default, Android's core TLS/security provider (**Conscrypt**) is optimized for general web traffic and does not enforce the stringent constraints defined in the [NIAP X.509 Functional Package (FIA_X509_EXT.1 / FIA_XCU_EXT.1)](https://www.niap-ccevs.org/static_html/protection-profile/511/Functional%20Package%20for%20X.509_v1.0.html) and TLS client requirements (`FCS_TLSC_EXT.1`). For example:
* It permits signature algorithms and key lengths weaker than SHA-384 / 3072-bit RSA.
* It does not mandate essential extensions like Authority Key Identifier (AKID), Subject Key Identifier (SKID), or specific Key Usages.
* It does not strictly restrict wildcard SAN alignments on critical Top-Level Domains (TLDs).
* It advertises and negotiates unapproved TLS 1.3 cipher suites (such as `TLS_CHACHA20_POLY1305_SHA256`) and does not hard-fail on missing or invalid stapled OCSP responses.

This framework addresses these gaps by providing:
1. **A strict validation and TLS enforcement layer** (`cert-lib`) that enforces protocol versions, cipher suite allowlists, Extended Master Secret (EMS), X.509 profile checks, and hard-fail offline stapled OCSP revocation checking.
2. **A secure, hardware-backed certificate manager service** (`cert-manager`) supporting standardized protocols like **EST (Enrollment over Secure Transport)** for acquiring and managing enterprise/government-issued credentials while keeping private key material safely isolated in secure hardware.

---

## 🏛️ System Architecture & Module Layout

The project is structured into modular units, separating core validator logic, stateful lifecycle services, interactive test applications, automated device-level test runners, and evaluation tooling.

```
niap-android-cert-ext/
├── cert-lib/             # Core Android library (TLS/X.509 Validator & Client Manager API)
├── cert-manager/         # Foreground Service & signing oracle (EST client & KeyStore engine)
├── validator-test-app/   # WorkManager-based network testing application (strict/relaxed flavors)
├── cert-test-app/        # Interactive Jetpack Compose application for manual verification
├── agent-test/           # JUnit automated test suites designed for TestBed Core
├── est-server/           # Pre-configured local EST test environment (Cisco libest & NGINX)
├── tools/
│   ├── tls-lab-repro/    # Host-side OpenSSL + adb TLS/OCSP/mTLS/resumption test harness
│   └── package-submission.sh # Reproducible NIAP submission packaging script
└── docs/
    └── AGD-TLS-guidance.md   # Administrator / Developer Guidance (AGD) for evaluated TLS use
```

### 1. Core Validation & TLS Enforcement (`cert-lib`)
The foundation of the project, providing strict TLS and X.509 enforcement:
* **`NiapTlsPolicy`**: Single source of truth for the built-in NIAP-approved cipher suite allowlist (`APPROVED_SUITES`), protocol version selection, and XML allowlist validation.
* **`VerifiableSSLSocketFactory`**: Wraps the platform Conscrypt `SSLSocketFactory` to enforce protocol versions, cipher suite allowlists (including wire-level `ServerHello` validation for TLS 1.3), and mandatory Extended Master Secret (EMS) on TLS 1.2.
* **`NiapCertValidator`**: Processes certificate chains and verifies signature algorithms, key strengths, basic constraints, required EKUs, mandatory extensions, and wildcard SAN constraints.
* **`NiapX509TrustManager` & `OcspStapleValidator`**: A session-aware `X509ExtendedTrustManager` that wraps platform/custom trust managers, runs `NiapCertValidator` checks, and enforces hard-fail offline stapled OCSP verification (RFC 6066 / `FIA_X509_EXT.1.1`).
* **`NiapCertHelper`**: High-level orchestrator that parses policy configuration from XML resources, caches `SSLContext` / `SSLSocketFactory` stacks for session resumption, and configures `OkHttpClient` and `HttpsURLConnection` (including mutual TLS via `X509KeyManager`).
* **`NiapCertManager` & `NiapKeyManager`**: Client-side integration API that enables consumer applications to use hardware-backed cryptographic identities from the `cert-manager` service via standard JCA interfaces without handling raw private keys.

### 2. Lifecycle Service (`cert-manager`)
A background service package configured as a Foreground Service (`NiapCertService`) that acts as a secure certificate repository and remote signing oracle:
* **Protocol-Agnostic Acquisition**: Implements key generation (ECDSA P-384 / RSA 3072) inside the secure **Android KeyStore** and requests certificates from external servers via **EST (RFC 7030)**.
* **Remote Signing Provider**: Exposes a custom `RemoteSigningProvider` and standard AIDL service interface (`INiapCertManager.aidl`). When a client app makes mTLS calls, cryptographic signatures are delegated to the service via a secure Binder IPC channel. **Private key material never leaves the secure service context.**
* **Validation & Storage**: Validates incoming certificates against local policies before writing them into the secure KeyStore engine.

### 3. Interactive Client (`cert-test-app`)
A Jetpack Compose-based user application created for developers and evaluators to:
* Configure connection settings (EST endpoints, target mTLS servers, CA credentials).
* Trigger interactive certificate enrollment, view real-time state machines, inspect cryptographic metadata (Subject, Issuer, Serial, Signature Algorithm, Validity).
* Test live mTLS endpoints and view detailed client logs immediately.

### 4. Automated Testbed (`agent-test`)
A JUnit test suite designed to register and execute device-level test cases in collaboration with the **TestBed Core** automation system:
* **`FiaX509ValidatorTest`** (`NiapValidatorTest` class): Installs strict/relaxed flavors of `validator-test-app` and tests endpoints to verify that non-compliant certificates are blocked in strict mode and accepted in relaxed mode.
* **`CertManagerTest`**: Automates full-cycle local EST enrollment, sets up ADB reverse tunnels, validates state transitions, and conducts mutual TLS authentications against local mock services.

---

## 🔒 TLS, Revocation, Mutual TLS & Session Resumption Policy

### Platform-Version-Dependent Behavior (API ≤ 36 vs. API 37+)

Device verification on Android 16 (API 36) proved that on **API 36 and below** there is no public SDK API for applications to read stapled OCSP responses from an `SSLSession`: the concrete Conscrypt session method is a blocked hidden API, and `javax.net.ssl.ExtendedSSLSession.getStatusResponses()` does not exist at runtime (it is public API only starting in **API 37** per the Android SDK API-version metadata).

Because TLS 1.3 encrypts the server certificate and `status_request` extensions, an app-level library cannot read a TLS 1.3 stapled OCSP response off the wire without platform API support. `cert-lib` therefore adapts its protocol posture based on whether `ExtendedSSLSession.getStatusResponses()` is available at runtime:

| Capability / Behavior | Android 16 and below (API ≤ 36) | Android 17 and above (API 37+)* |
|---|---|---|
| **Protocols offered** | **TLS 1.2 only**, regardless of `<enforce-tls-1-2>`. TLS 1.3 is not offered. | **TLS 1.2 + TLS 1.3** by default (`<enforce-tls-1-2>false</enforce-tls-1-2>`), or **TLS 1.2 only** when `<enforce-tls-1-2>true</enforce-tls-1-2>`. |
| **How the OCSP staple is read** | Parsed from the plaintext TLS 1.2 `CertificateStatus` handshake message on the wire (`SSLSocket`). | Read via the public `javax.net.ssl.ExtendedSSLSession.getStatusResponses()` API. |
| **TLS 1.3-only servers** | **Unreachable** — handshake fails (`protocol_version`) because TLS 1.3 is not offered. | **Reachable** (subject to NIAP cipher allowlist and valid stapled OCSP response). |
| **Cipher suite advertisement** | Only allowlisted TLS 1.2 suites are advertised; no TLS 1.3 suites (including `TLS_CHACHA20_POLY1305_SHA256`) are advertised at all. | When TLS 1.3 is enabled, platform Conscrypt always advertises `TLS_AES_128_GCM_SHA256`, `TLS_AES_256_GCM_SHA384`, and `TLS_CHACHA20_POLY1305_SHA256`; `cert-lib` rejects any non-allowlisted suite selected by the server. |
| **`SSLEngine`-based connections** | **Fail closed** — cannot read staples without the public platform API. | Supported via `ExtendedSSLSession.getStatusResponses()`. |
| **Revocation policy** | OCSP stapling only, hard-fail (no CRL / online OCSP fallback). | OCSP stapling only, hard-fail (no CRL / online OCSP fallback). |

*\*API 37+ behavior has yet to be verified on an Android 17 device.*

> **Need TLS 1.3 with mandatory OCSP stapling on API ≤ 36?**
> The **OS-integrated (platform) version** is required on Android 16 and below, because only platform code can access the encrypted TLS 1.3 stapled OCSP response inside the TLS stack.

### TLS Protocol & Cipher Suite Enforcement
* **Enabled Protocols**: On **API 37+**, **TLS 1.3** and **TLS 1.2** are enabled by default (`<enforce-tls-1-2>false</enforce-tls-1-2>`), and setting `<enforce-tls-1-2>true</enforce-tls-1-2>` pins connections strictly to **TLS 1.2**. On **API ≤ 36**, `cert-lib` automatically restricts connections to **TLS 1.2 only** regardless of `<enforce-tls-1-2>` so that stapled OCSP responses can be read from the plaintext TLS 1.2 `CertificateStatus` message. TLS 1.1 and earlier are disabled by the Android platform (`minSdk = 32+`).
* **Built-in Cipher Allowlist (`NiapTlsPolicy.APPROVED_SUITES`)**: The AEAD subset of the NIST SP 800-52 Rev. 2 recommended cipher suites supported by the platform TLS stack (AES-CCM suites are also SP 800-52 Rev. 2-approved but are not offered by the platform TLS stack; ChaCha20-Poly1305 is not a FIPS-approved algorithm and is therefore refused):
  * **TLS 1.3** *(API 37+ only)*: `TLS_AES_128_GCM_SHA256` (`0x1301`), `TLS_AES_256_GCM_SHA384` (`0x1302`)
  * **TLS 1.2**: `TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256` (`0xC02B`), `TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256` (`0xC02F`), `TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384` (`0xC02C`), `TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384` (`0xC030`)
* **XML Allowlist Narrowing**: `<allowed-cipher-suites>` may only narrow `NiapTlsPolicy.APPROVED_SUITES` further (for example, AES-256-only if an evaluation requires it). Omitting it or leaving it empty applies the full built-in allowlist. Specifying any unknown or non-approved cipher suite fails configuration loading (`NiapCertHelper.fromConfig()`) with `IllegalArgumentException`.
* **TLS 1.2 Enforcement**: The configured TLS 1.2 allowlist is applied directly to the socket and `ConnectionSpec`, so only approved TLS 1.2 suites are advertised in `ClientHello`.
* **TLS 1.3 Platform Limitation (API 37+)**: On API 37+ when TLS 1.3 is enabled, the platform TLS stack (Conscrypt) always advertises `TLS_AES_128_GCM_SHA256`, `TLS_AES_256_GCM_SHA384`, and `TLS_CHACHA20_POLY1305_SHA256` in `ClientHello`; applications cannot remove individual TLS 1.3 suites from `ClientHello`. To enforce the NIAP allowlist, `VerifiableSSLSocketFactory` inspects the `ServerHello` on the wire and immediately aborts the handshake (sending a fatal `handshake_failure` alert and throwing `SSLHandshakeException`) if the server selects any suite outside the allowlist. Thus, `TLS_CHACHA20_POLY1305_SHA256` may be advertised in `ClientHello` on API 37+ when TLS 1.3 is enabled, but it is **never negotiated**. On API ≤ 36 (or on API 37+ with `<enforce-tls-1-2>true</enforce-tls-1-2>`), TLS 1.3 is not offered and no TLS 1.3 suites appear in `ClientHello`.
* **Extended Master Secret (EMS, RFC 7627)**: Required on all TLS 1.2 connections by default (`<require-extended-master-secret>true</require-extended-master-secret>`). If a TLS 1.2 `ServerHello` omits the EMS extension (`0x0017`), the handshake is rejected with a fatal alert and `SSLHandshakeException`.

### Certificate Revocation (Hard-Fail OCSP Stapling Only)
* **Mechanism**: Offline **OCSP stapling only** (RFC 6066 `status_request`). `cert-lib` performs **no CRL checks**, **no active OCSP network fetching**, and **no outbound network access** for revocation (`PKIXRevocationChecker.Option.ONLY_END_ENTITY` and `NO_FALLBACK`).
* **Hard-Fail Default (No Override)**: `NiapX509TrustManager` + `OcspStapleValidator` unconditionally reject connections if a stapled OCSP response is missing, revoked, unknown, stale/expired, malformed, or fails signature/chain verification. On API ≤ 36, staples are read from the plaintext TLS 1.2 `CertificateStatus` message for `SSLSocket` connections (and `SSLEngine` connections fail closed); on API 37+, staples are read via `ExtendedSSLSession.getStatusResponses()`. There is no developer flag to disable or soft-fail stapled OCSP checking.
* **OCSP Signature & Signer Key Rules (`FIA_X509_EXT.1.1`)**:
  * Permitted OCSP response signature algorithms: `ecdsa-with-SHA384` (`1.2.840.10045.4.3.3`), `ecdsa-with-SHA512` (`1.2.840.10045.4.3.4`), `sha384WithRSAEncryption` (`1.2.840.113549.1.1.12`), `sha512WithRSAEncryption` (`1.2.840.113549.1.1.13`).
  * Permitted OCSP signer keys (embedded responder certificate or issuing CA): **EC P-384 / P-521** or **RSA ≥ 3072 bits**.
* **Resumed Sessions**: Resumed TLS sessions do not re-invoke `checkServerTrusted`, so certificate and stapled OCSP checks execute on full handshakes only.
* **Operational Note**: Servers whose CA does not provide OCSP (for example, Let's Encrypt discontinued OCSP service in 2025) or servers that do not staple a compliant OCSP response cannot be used with `cert-lib`.

### Mutual TLS (Client Certificate Authentication)
* **Direct `X509KeyManager` Support**: Pass an `X509KeyManager` to the `NiapCertHelper` overloads (`openConnection`, `createSSLSocketFactory`, or `configureOkHttp`).
* **Hardware-Backed Service Credentials**: Use `NiapCertManager.getSslSocketFactory(alias, trustedCaPem, requireExtendedMasterSecret)` (or pass `certManager.getKeyManager(alias)` to `NiapCertHelper`) for keys held by `cert-manager`. Both paths enforce the full NIAP TLS, cipher, EMS, and OCSP stapling policy.
* **Deprecation**: `NiapCertManager.getSslContext()` is `@Deprecated` because a raw `SSLContext` cannot enforce socket-level cipher allowlists, protocol pinning, or EMS.

### TLS Session Resumption
* Handled by the platform TLS stack (TLS 1.2 session tickets / session IDs on all supported API levels; TLS 1.3 PSK / `NewSessionTicket` on API 37+ when TLS 1.3 is enabled) whenever the same `NiapCertHelper` instance is reused.
* `NiapCertHelper` caches one `SSLContext`, `NiapX509TrustManager`, and `VerifiableSSLSocketFactory` per `(TrustAnchorOptions, SHA-256(anchor certs), keyManager identity, requireEms)`.
* Calling `NiapCertHelper.resetInstance()` clears the cache and destroys the shared session cache; avoid calling it between requests when session resumption is expected.

### Error Reporting
Handshake and validation failures surface as `javax.net.ssl.SSLHandshakeException` (wrapping `CertificateException` / `CertPathValidatorException` for certificate and OCSP failures) with diagnostic messages such as:
* TLS 1.3-only server on API ≤ 36:
  `javax.net.ssl.SSLHandshakeException: ... TLSV1_ALERT_PROTOCOL_VERSION` (TLS 1.2 only is offered when `ExtendedSSLSession.getStatusResponses()` is unavailable)
* Platform OCSP staple API unavailable (e.g. `SSLEngine` on API ≤ 36):
  `Revocation status unavailable: platform API (ExtendedSSLSession.getStatusResponses) unavailable` (fail-closed)
* Cipher suite rejected (API 37+ TLS 1.3):
  `javax.net.ssl.SSLHandshakeException: Server selected cipher suite 0x1303 (TLS_CHACHA20_POLY1305_SHA256), which is not in the NIAP allowlist`
* Missing TLS 1.2 Extended Master Secret:
  `javax.net.ssl.SSLHandshakeException: TLS ServerHello (0x303) omitted mandatory extended_master_secret (EMS) extension`
* Missing OCSP staple:
  `Revocation status unavailable: server did not staple an OCSP response (OCSP stapling is required)`
* Revoked or invalid OCSP staple:
  `Stapled OCSP verification failed (REVOKED): ...`
* Non-compliant OCSP signature algorithm:
  `OCSP response signature algorithm OID 1.2.840.10045.4.3.2 is not permitted by FIA_X509_EXT.1.1 (allowed: [1.2.840.10045.4.3.3, 1.2.840.10045.4.3.4, 1.2.840.113549.1.1.12, 1.2.840.113549.1.1.13])`

---

## ⚙️ Declarative Security Policy Configuration

Validation and TLS rules are loaded declaratively from `res/xml/niap_security_config.xml` (application resources override the library default in `cert-lib/src/main/res/xml/niap_security_config.xml`).

```xml
<?xml version="1.0" encoding="utf-8"?>
<niap-security-config>
    <!-- Enforce strict signature algorithm constraints (SHA-384 or stronger) as per RFC 8603 (CNSA). -->
    <niap-rfc8603-strict-sigalg>true</niap-rfc8603-strict-sigalg>

    <!-- List of TLDs for which wildcard SANs are prohibited. -->
    <prohibited-tld-wildcards>
        <tld>*.COM</tld>
        <tld>*.NET</tld>
        <tld>*.ORG</tld>
        <tld>*.GOV</tld>
        <tld>*.EDU</tld>
    </prohibited-tld-wildcards>

    <!-- List of allowed cipher suites (may only narrow NiapTlsPolicy.APPROVED_SUITES,
         the AEAD subset of NIST SP 800-52 Rev. 2 recommended suites supported by the platform TLS stack).
         If empty or omitted, the full built-in allowlist is used.
         Unknown or non-approved suite names throw IllegalArgumentException at config load. -->
    <allowed-cipher-suites>
        <cipher>TLS_AES_128_GCM_SHA256</cipher>
        <cipher>TLS_AES_256_GCM_SHA384</cipher>
        <cipher>TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256</cipher>
        <cipher>TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256</cipher>
        <cipher>TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384</cipher>
        <cipher>TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384</cipher>
    </allowed-cipher-suites>

    <!-- Trust anchor policy (SYSTEM_CA_ONLY, USER_CA_ONLY, BOTH_CA). -->
    <trust-anchor-policy>BOTH_CA</trust-anchor-policy>

    <!-- Pin connections strictly to TLS 1.2 only (disables TLS 1.3).
         Default is false (allows TLS 1.3 + TLS 1.2 on API 37+; API <= 36 always uses TLS 1.2 only). -->
    <enforce-tls-1-2>false</enforce-tls-1-2>

    <!-- Require TLS Extended Master Secret (EMS, RFC 7627) on TLS 1.2 connections (FCS_TLSC_EXT.1).
         Default is true. -->
    <require-extended-master-secret>true</require-extended-master-secret>

    <!-- Enforce checks for mandatory extensions (AKID, SKID, KeyUsage). Required by FIA_X509_EXT.1.2. -->
    <enforce-mandatory-extensions>true</enforce-mandatory-extensions>

    <!-- Enforce check for Extended Key Usage (EKU) in the leaf. -->
    <enforce-eku>true</enforce-eku>

    <!-- Required Extended Key Usage (EKU) aliases ('serverAuth', 'clientAuth') or raw OIDs. -->
    <required-eku>serverAuth</required-eku>

    <!-- Enforce CA constraints (End-entity must not be a CA). -->
    <enforce-ca-constraints>true</enforce-ca-constraints>
</niap-security-config>
```

> **Note on `<enforce-tls-1-2>` and `<require-extended-master-secret>`:**
> * On **API 37+**, `<enforce-tls-1-2>false</enforce-tls-1-2>` enables both **TLS 1.3** and **TLS 1.2**; set it to `true` to pin connections to **TLS 1.2 only** and prevent TLS 1.3 suites from being advertised in `ClientHello`. On **API ≤ 36**, `cert-lib` always runs **TLS 1.2 only** regardless of `<enforce-tls-1-2>` (see *Platform-Version-Dependent Behavior* above).
> * `<require-extended-master-secret>` defaults to `true` and must remain `true` in evaluated configurations to enforce RFC 7627 EMS on TLS 1.2 handshakes.

---

## 🚀 Getting Started

### Prerequisites
* **JDK 17** configured in your development environment.
* **Android SDK** with Platform-34 tools.
* **OpenSSL 3.x / 4.x**, `adb`, `perl`, and `python3` (if running `tools/tls-lab-repro`).
* **Docker** & **Docker Compose** (if running the local mock EST server).

### 🛠️ 1. Building the Modules

To run `cert-lib` unit tests and build the release AAR:
```bash
./gradlew :cert-lib:testDebugUnitTest :cert-lib:assembleRelease
```

To build the background service and test applications:
```bash
# Background lifecycle service
./gradlew :cert-manager:assembleDebug

# Validator test app (strict & relaxed flavors)
./gradlew :validator-test-app:assembleStrictDebug :validator-test-app:assembleRelaxedDebug

# Interactive EST/mTLS test app
./gradlew :cert-test-app:assembleDebug

# Automated JUnit test plugin for TestBed Core
./gradlew :agent-test:jar
```

#### Gradle Properties for TestBed Core Integration
By default, `settings.gradle.kts` auto-detects a sibling `testbedui-plugins/common-utils` directory (`..` or `../../..`) as `testbedRoot`, and the `assembleDebug` tasks for `cert-manager`, `validator-test-app`, and `cert-test-app` copy their debug APKs to `<testbedRoot>/testbed-core/composeApp/resources/`.

Two Gradle properties control this behavior for standalone or CI builds:
* **`-PskipTestbedCopy=true`**: Disables the `copyApkToCore` task so builds do not write outside the repository.
* **`-PtestbedRoot=/path/to/workspace`**: Explicitly sets the root directory containing `testbedui-plugins/common-utils` and `testbed-core`.

```bash
# Example: standalone build without copying APKs to TestBed Core
./gradlew -PskipTestbedCopy=true :cert-lib:assembleRelease :validator-test-app:assembleStrictDebug
```

---

## 💻 Integration Guide

### 1. HTTPS Client Connections (using `NiapCertHelper`)

Reuse the singleton `NiapCertHelper` instance across requests so the cached `SSLContext` and TLS session cache are preserved for session resumption.

#### For OkHttp Clients:
```kotlin
val helper = NiapCertHelper.getInstance(context)
val okHttpClient = helper.configureOkHttp(OkHttpClient.Builder()).build()

// With custom trust anchors and/or client certificate (mTLS):
val mtlsClient = helper.configureOkHttp(
    builder = OkHttpClient.Builder(),
    trustAnchors = mapOf("ca" to caInputStream),
    options = NiapCertHelper.TrustAnchorOptions.USER_CA_ONLY,
    keyManager = clientKeyManager // X509KeyManager, or null for server-auth only
).build()
```

#### For Standard `HttpsURLConnection`:
```kotlin
val url = URL("https://example.gov")
val helper = NiapCertHelper.getInstance(context)

// Server-auth only, or pass keyManager for mTLS:
val connection = helper.openConnection(url, keyManager = clientKeyManager)
connection.hostnameVerifier = HostnameVerifier { hostname, session ->
    helper.checkHostname(hostname, session)
    true
}
connection.connect()
```

### 2. Hardware-Backed Credentials & mTLS (using `NiapCertManager`)

Connect to the background lifecycle service to use enrolled certificates without exposing private keys to the application process. Always use `getSslSocketFactory(...)` or pass `getKeyManager(alias)` into `NiapCertHelper` so full NIAP TLS policy is enforced (do **not** use the deprecated `getSslContext(...)`).

```kotlin
val certManager = NiapCertManager(context)

if (certManager.hasEnrollment("my_secure_identity")) {
    // Option A: Obtain a policy-enforcing SSLSocketFactory directly
    val socketFactory = certManager.getSslSocketFactory(
        alias = "my_secure_identity",
        trustedCaPem = serverRootPem,
        requireExtendedMasterSecret = true
    )

    // Option B: Pass the service-backed X509KeyManager into NiapCertHelper (OkHttp)
    val helper = NiapCertHelper.getInstance(context)
    val keyManager = certManager.getKeyManager("my_secure_identity")
    val client = helper.configureOkHttp(
        builder = OkHttpClient.Builder(),
        trustAnchors = mapOf("ca" to serverRootPem.byteInputStream()),
        options = NiapCertHelper.TrustAnchorOptions.USER_CA_ONLY,
        keyManager = keyManager
    ).build()
}
```

---

## 📱 Using `validator-test-app`

`validator-test-app` (`com.example.niap.cert.ext.testapp`, built in `strict` and `relaxed` flavors) exercises `cert-lib` over both `HttpsURLConnection` and `OkHttp`. On launch it displays and logs a build identifier (`versionName`, build time, and git SHA) to confirm which build is installed on the device.

### Supported Intent Extras (`com.example.niap.cert.ext.testapp/.MainActivity`)

| Extra | Type / Values | Default | Description |
|---|---|---|---|
| `openurl` | `String` | *(required)* | Target HTTPS URL (e.g. `https://localhost:9443/`). |
| `type` | `http` \| `okhttp3` | `http` | Client stack: `HttpsURLConnection` (`http`) or `OkHttp` (`okhttp3`). |
| `ca_b64` | `String` (base64) | *(optional)* | Base64-encoded X.509 trust anchor certificate. |
| `client_p12_b64` | `String` (base64) | *(optional)* | Base64-encoded PKCS#12 keystore containing a client certificate and private key for mTLS. |
| `client_p12_pass` | `String` | `changeit` | Password for the `client_p12_b64` PKCS#12 keystore. |
| `repeat` | `Int` (`N`) | `1` | Sends `N` sequential requests on fresh connections sharing one session cache; logs a per-request line with protocol, cipher, session ID, and `resumed=`. |

### Example `adb` Invocations

```bash
# 1. Baseline HTTPS request with a custom trust anchor (HttpsURLConnection)
CA_B64="$(tr -d '\r\n' < tools/tls-lab-repro/out/pki/ca.b64)"
adb shell am start -S -W -n com.example.niap.cert.ext.testapp/.MainActivity \
  -e openurl "https://localhost:9443/" \
  -e type http \
  -e ca_b64 "$CA_B64"

# 2. Mutual TLS request with a PKCS#12 client certificate (OkHttp)
CLIENT_P12_B64="$(tr -d '\r\n' < tools/tls-lab-repro/out/pki/client.p12.b64)"
adb shell am start -S -W -n com.example.niap.cert.ext.testapp/.MainActivity \
  -e openurl "https://localhost:9443/" \
  -e type okhttp3 \
  -e ca_b64 "$CA_B64" \
  -e client_p12_b64 "$CLIENT_P12_B64" \
  -e client_p12_pass changeit

# 3. Session resumption test (2 sequential requests sharing one session cache)
adb shell am start -S -W -n com.example.niap.cert.ext.testapp/.MainActivity \
  -e openurl "https://localhost:9443/" \
  -e type http \
  -e ca_b64 "$CA_B64" \
  -e repeat 2
```

---

## 🧪 TLS Lab Reproduction Tooling (`tools/tls-lab-repro`)

The repository includes a reusable host-side OpenSSL + `adb` harness under [`tools/tls-lab-repro/`](tools/tls-lab-repro/README.md) for reproducing and verifying TLS cipher suite enforcement, stapled OCSP validation, mutual TLS, and session resumption on a connected Android device without external network dependencies.

```bash
# 1. Forward device localhost:9443 to host OpenSSL s_server
adb reverse tcp:9443 tcp:9443

# 2. Generate P-384 / ecdsa-with-SHA384 test PKI, OCSP staples, and client PKCS#12
./tools/tls-lab-repro/gen_pki.sh

# 3. Run the full verification matrix across http and okhttp3
./tools/tls-lab-repro/run_matrix.sh
```

`run_matrix.sh` automatically queries `adb shell getprop ro.build.version.sdk` and selects `expected_fixed_api36.tsv` on API ≤ 36 devices or `expected_fixed.tsv` on API 37+ devices (overridable via `EXPECTED=api36|api37|<path>`). Results and raw server/client traces are written to `tools/tls-lab-repro/out/` (including `out/matrix_report.md`, which records the detected API level and expected profile used). See [tools/tls-lab-repro/README.md](tools/tls-lab-repro/README.md) for single-case (`run_case.sh`), resumption (`run_resumption.sh`), and evaluation-lab reuse instructions.

---

## 📦 Packaging a NIAP Submission

Use `tools/package-submission.sh` to build, unit-test, and package the app-level library and test APKs into a reproducible submission directory (default `dist/<yyyyMMdd>`):

```bash
# Requires a clean git working tree (pass --allow-dirty to override during local drafts)
./tools/package-submission.sh [outdir]
```

The script invokes Gradle with `-PskipTestbedCopy=true`, runs `:cert-lib:testDebugUnitTest`, builds `:cert-lib:assembleRelease`, `:validator-test-app:assembleStrictDebug`, `:validator-test-app:assembleRelaxedDebug`, `:cert-manager:assembleDebug`, and `:cert-test-app:assembleDebug`, and outputs:
* `cert-lib-release.aar`
* `validator-test-app-strict-debug.apk` & `validator-test-app-relaxed-debug.apk`
* `cert-manager-debug.apk` & `cert-test-app-debug.apk`
* `niap-android-cert-ext.zip` (app-level repository source archive)
* `niap-cert-lib-release.zip` (`cert-lib` source + `cert-lib-release.aar` + `LICENSE` + `README.md`)
* `MANIFEST.txt` (UTC timestamp, git commit/branch, tool versions, byte sizes)
* `SHA256SUMS` (SHA-256 digests of all packaged files and `MANIFEST.txt`)

To update the submission copy in `security-certification-resources/niap-cc/niap-android-cert-ext` (a separate repository), follow [docs/SUBMISSION.md](docs/SUBMISSION.md). Always package from this repository and copy the result there; never edit or package inside the copy.

---

## 🔬 Mock EST & Testbed Verification

For full EST enrollment and TestBed Core automation:

### 1. Start the Local Compliance EST Server
The `est-server` directory contains a pre-packaged environment executing **Cisco libest** and **NGINX**. It generates compliant ECDSA P-384 certificates signed with SHA-384.

```bash
cd est-server
# Configure EST_CERT_PROFILE=niap in docker-compose.yml to enable full compliance mode
docker compose up -d
```

### 2. Configure Port Forwarding for Testing
```bash
adb reverse tcp:8443 tcp:8443   # EST HTTPS Endpoint (libest/NGINX)
adb reverse tcp:8081 tcp:8081   # Strict mTLS test endpoint
adb reverse tcp:8080 tcp:8080   # HTTP admin / CA cert download endpoint
```

### 3. Run Automated TestBed Suite
Ensure the **TestBed Core** desktop application and MCP server are launched on `localhost:11452`, then run the JUnit test plugins:
* Execute `NiapValidatorTest` in the `agent-test` module to verify strict vs. relaxed validation behavior on actual devices.
* Execute `CertManagerTest` to launch an automated flow: installing test apps, establishing ADB reversals, performing EST registrations, validating KeyStore operations, and testing mTLS endpoints.

---

## 📄 License

This project is licensed under the Apache License, Version 2.0 - see the [LICENSE](LICENSE) file for details.
