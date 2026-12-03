/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.niap.cert.validator

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.ExtendedSSLSession

/**
 * Single source of truth for the NIAP TLS protocol and cipher suite policy.
 *
 * The built-in [APPROVED_SUITES] table is the AEAD subset of the NIST SP 800-52 Rev. 2
 * recommended cipher suites supported by the platform TLS stack (AES-CCM suites are also
 * SP 800-52 Rev. 2-approved but are not offered by the platform TLS stack; ChaCha20-Poly1305
 * is not a FIPS-approved algorithm and is therefore refused).
 *
 * XML `<allowed-cipher-suites>` configuration may only narrow this list further (for example,
 * AES-256-only if an evaluation requires it); unknown or non-approved cipher suite names are
 * rejected when loading configuration.
 */
object NiapTlsPolicy {

    private const val TAG = "NiapTlsPolicy"

    @Volatile
    internal var overridePublicStapleApiAvailable: Boolean? = null

    @Volatile
    private var forceTls12WireCapture: Boolean = false

    private val tls12FallbackWarningLogged = AtomicBoolean(false)

    private val detectedPublicStapleApi: Boolean by lazy {
        val available = try {
            ExtendedSSLSession::class.java.getMethod("getStatusResponses")
            true
        } catch (_: NoSuchMethodException) {
            false
        } catch (_: LinkageError) {
            false
        }
        runCatching {
            val sdkInt = try {
                Build.VERSION.SDK_INT
            } catch (_: Throwable) {
                -1
            }
            Log.i(
                TAG,
                "Platform OCSP staple capability: ExtendedSSLSession.getStatusResponses() " +
                    "available=$available (SDK_INT=$sdkInt)"
            )
        }
        available
    }

    /**
     * Whether the platform exposes the public [ExtendedSSLSession.getStatusResponses] API
     * (Android API 37+ / JDK 9+) and the test-only wire-capture override is not active.
     * Computed once per process; injectable for unit tests.
     */
    val isPublicStapleApiAvailable: Boolean
        get() = if (forceTls12WireCapture) {
            false
        } else {
            overridePublicStapleApiAvailable ?: detectedPublicStapleApi
        }

    /**
     * True when [setForceTls12WireCaptureForTesting] has been enabled in a debuggable build.
     */
    val isForceTls12WireCaptureEnabled: Boolean
        get() = forceTls12WireCapture

    /**
     * TEST-ONLY switch that forces the API <= 36 code path (TLS 1.2 only + plaintext
     * wire-captured `CertificateStatus` OCSP staple) even on platforms where the public
     * [ExtendedSSLSession.getStatusResponses] API exists (API 37+).
     *
     * Honoured ONLY when the calling application is debuggable (`ApplicationInfo.FLAG_DEBUGGABLE`);
     * throws [IllegalStateException] in non-debuggable builds. Invalidates cached
     * [NiapCertHelper] SSLContexts whenever the state changes.
     */
    fun setForceTls12WireCaptureForTesting(context: Context, enabled: Boolean) {
        val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        setForceTls12WireCaptureForTesting(isDebuggable, enabled)
    }

    internal fun setForceTls12WireCaptureForTesting(isDebuggable: Boolean, enabled: Boolean) {
        if (!isDebuggable) {
            throw IllegalStateException(
                "NiapTlsPolicy.setForceTls12WireCaptureForTesting() is only permitted in debuggable builds " +
                    "(ApplicationInfo.FLAG_DEBUGGABLE is not set)"
            )
        }
        val previous = forceTls12WireCapture
        forceTls12WireCapture = enabled
        if (enabled) {
            runCatching {
                Log.w(
                    TAG,
                    "TEST MODE WARNING: forcing TLS 1.2 wire-capture OCSP path " +
                        "(simulating API <= 36; debuggable test-only hook, not part of evaluated configuration)"
                )
            }
        }
        if (previous != enabled) {
            NiapCertHelper.clearActiveCaches()
        }
    }

    /**
     * Resets test-only overrides and one-time warning state.
     */
    internal fun resetCapabilityStateForTesting() {
        overridePublicStapleApiAvailable = null
        forceTls12WireCapture = false
        tls12FallbackWarningLogged.set(false)
    }

    data class CipherSuite(
        val name: String,
        val codePoint: Int,
        val isTls13: Boolean
    )

    /**
     * Built-in approved cipher suites with IANA code points: the AEAD subset of the
     * NIST SP 800-52 Rev. 2 recommended cipher suites supported by the platform TLS stack.
     */
    val APPROVED_SUITES: List<CipherSuite> = listOf(
        // TLS 1.3
        CipherSuite("TLS_AES_128_GCM_SHA256", 0x1301, isTls13 = true),
        CipherSuite("TLS_AES_256_GCM_SHA384", 0x1302, isTls13 = true),
        // TLS 1.2
        CipherSuite("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", 0xC02B, isTls13 = false),
        CipherSuite("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", 0xC02F, isTls13 = false),
        CipherSuite("TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384", 0xC02C, isTls13 = false),
        CipherSuite("TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384", 0xC030, isTls13 = false)
    )

    private val APPROVED_BY_NAME: Map<String, CipherSuite> =
        APPROVED_SUITES.associateBy { it.name }

    private val KNOWN_SUITE_NAMES: Map<Int, String> = buildMap {
        APPROVED_SUITES.forEach { put(it.codePoint, it.name) }
        // Common non-approved suites for clear diagnostic messages
        put(0x1303, "TLS_CHACHA20_POLY1305_SHA256")
        put(0x1304, "TLS_AES_128_CCM_SHA256")
        put(0x1305, "TLS_AES_128_CCM_8_SHA256")
        put(0xCCA8, "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256")
        put(0xCCA9, "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256")
        put(0xC013, "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA")
        put(0xC014, "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA")
        put(0xC009, "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA")
        put(0xC00A, "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA")
        put(0x002F, "TLS_RSA_WITH_AES_128_CBC_SHA")
        put(0x0035, "TLS_RSA_WITH_AES_256_CBC_SHA")
        put(0x009C, "TLS_RSA_WITH_AES_128_GCM_SHA256")
        put(0x009D, "TLS_RSA_WITH_AES_256_GCM_SHA384")
    }

    val DEFAULT_SUITE_NAMES: Array<String> = APPROVED_SUITES.map { it.name }.toTypedArray()

    val DEFAULT_PROTOCOLS: Array<String> = arrayOf("TLSv1.3", "TLSv1.2")

    /**
     * Returns whether connections must be pinned to TLS 1.2 only.
     *
     * When [publicStapleApiAvailable] is false (Android API <= 36), TLS 1.3 stapled OCSP
     * responses are encrypted and inaccessible to apps via public APIs, so TLS 1.2 is
     * enforced unconditionally (with wire-level `CertificateStatus` capture).
     */
    fun effectiveEnforceTls12(
        enforceTls12: Boolean,
        publicStapleApiAvailable: Boolean = isPublicStapleApiAvailable
    ): Boolean {
        if (!publicStapleApiAvailable) {
            if (!enforceTls12 && tls12FallbackWarningLogged.compareAndSet(false, true)) {
                runCatching {
                    Log.w(
                        TAG,
                        "Pinning TLS to TLSv1.2 only: TLS 1.3 stapled OCSP responses are not " +
                            "accessible to apps through a public API before API 37. " +
                            "Using TLS 1.2 plaintext CertificateStatus wire capture."
                    )
                }
            }
            return true
        }
        return enforceTls12
    }

    fun allowedProtocols(
        enforceTls12: Boolean,
        publicStapleApiAvailable: Boolean = isPublicStapleApiAvailable
    ): Array<String> =
        if (effectiveEnforceTls12(enforceTls12, publicStapleApiAvailable)) {
            arrayOf("TLSv1.2")
        } else {
            arrayOf("TLSv1.3", "TLSv1.2")
        }

    /**
     * Validates and resolves configured `<allowed-cipher-suites>` entries against [APPROVED_SUITES].
     *
     * - Empty or null list returns [APPROVED_SUITES].
     * - Any unknown or non-approved cipher suite name throws [IllegalArgumentException].
     */
    fun resolveAllowedCipherSuites(configuredNames: List<String>?): List<CipherSuite> {
        if (configuredNames.isNullOrEmpty()) {
            return APPROVED_SUITES
        }
        val resolved = ArrayList<CipherSuite>(configuredNames.size)
        val seen = HashSet<String>()
        for (raw in configuredNames) {
            val name = raw.trim()
            if (name.isEmpty()) continue
            val suite = APPROVED_BY_NAME[name]
                ?: throw IllegalArgumentException(
                    "Cipher suite '$name' is not in the NIAP-approved allowlist. " +
                        "Approved suites: ${APPROVED_SUITES.joinToString(", ") { it.name }}"
                )
            if (seen.add(suite.name)) {
                resolved.add(suite)
            }
        }
        return if (resolved.isEmpty()) APPROVED_SUITES else resolved
    }

    fun suiteNamesForPolicy(
        suites: List<CipherSuite>,
        enforceTls12: Boolean,
        publicStapleApiAvailable: Boolean = isPublicStapleApiAvailable
    ): Array<String> {
        val tls12Only = effectiveEnforceTls12(enforceTls12, publicStapleApiAvailable)
        val filtered = if (tls12Only) suites.filter { !it.isTls13 } else suites
        return filtered.map { it.name }.toTypedArray()
    }

    fun tls12SuiteNames(suites: List<CipherSuite>): Array<String> =
        suites.filter { !it.isTls13 }.map { it.name }.toTypedArray()

    fun codePointsForNames(
        suiteNames: Array<String>,
        allowTls13: Boolean = true
    ): Set<Int> {
        val resolved = resolveAllowedCipherSuites(suiteNames.toList())
        return resolved
            .filter { allowTls13 || !it.isTls13 }
            .map { it.codePoint }
            .toSet()
    }

    fun describeCipherSuite(codePoint: Int): String {
        val hex = String.format(Locale.US, "0x%04X", codePoint and 0xFFFF)
        val name = KNOWN_SUITE_NAMES[codePoint and 0xFFFF]
        return if (name != null) "$hex ($name)" else hex
    }
}
