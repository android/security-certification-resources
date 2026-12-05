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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.Socket
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.PKIXReason
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

class NiapX509TrustManagerTest {

    private class RecordingExtendedTrustManager(
        private val onServer: () -> Unit = {},
        private val onClient: () -> Unit = {}
    ) : X509ExtendedTrustManager() {
        val calls = mutableListOf<String>()
        var lastSocket: Socket? = null
        var lastEngine: SSLEngine? = null

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            calls.add("client-2arg")
            onClient()
        }

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            socket: Socket?
        ) {
            calls.add("client-socket")
            lastSocket = socket
            onClient()
        }

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            engine: SSLEngine?
        ) {
            calls.add("client-engine")
            lastEngine = engine
            onClient()
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            calls.add("server-2arg")
            onServer()
        }

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            socket: Socket?
        ) {
            calls.add("server-socket")
            lastSocket = socket
            onServer()
        }

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            engine: SSLEngine?
        ) {
            calls.add("server-engine")
            lastEngine = engine
            onServer()
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private class RecordingPlainTrustManager : X509TrustManager {
        val calls = mutableListOf<String>()

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            calls.add("client-2arg")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            calls.add("server-2arg")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    @Test
    fun niapTrustManager_delegatesToExtendedSocketAndEngineVariants() {
        val delegate = RecordingExtendedTrustManager()
        val tm = NiapX509TrustManager(delegate, NiapCertValidator())
        val socket = Socket()
        val engine = SSLContext.getDefault().createSSLEngine()

        tm.checkServerTrusted(null, "ECDHE_ECDSA", socket)
        tm.checkServerTrusted(null, "ECDHE_ECDSA", engine)
        tm.checkClientTrusted(null, "ECDHE_ECDSA", socket)
        tm.checkClientTrusted(null, "ECDHE_ECDSA", engine)

        assertEquals(
            listOf("server-socket", "server-engine", "client-socket", "client-engine"),
            delegate.calls
        )
        assertSame(socket, delegate.lastSocket)
        assertSame(engine, delegate.lastEngine)
    }

    @Test
    fun niapTrustManager_fallsBackToTwoArgWhenDelegateIsPlainTrustManager() {
        val delegate = RecordingPlainTrustManager()
        val tm = NiapX509TrustManager(delegate, NiapCertValidator())
        val socket = Socket()
        val engine = SSLContext.getDefault().createSSLEngine()

        tm.checkServerTrusted(null, "ECDHE_ECDSA", socket)
        tm.checkServerTrusted(null, "ECDHE_ECDSA", engine)
        tm.checkClientTrusted(null, "ECDHE_ECDSA", socket)
        tm.checkClientTrusted(null, "ECDHE_ECDSA", engine)

        assertEquals(
            listOf("server-2arg", "server-2arg", "client-2arg", "client-2arg"),
            delegate.calls
        )
    }

    @Test
    fun niapTrustManager_twoArgCheckServerTrustedFailsClosed() {
        val delegate = RecordingExtendedTrustManager()
        val tm = NiapX509TrustManager(delegate, NiapCertValidator())

        try {
            tm.checkServerTrusted(null, "ECDHE_ECDSA")
            fail("Expected session-less checkServerTrusted to fail closed")
        } catch (e: CertificateException) {
            assertEquals(
                "Revocation status unavailable: no TLS session available to verify the stapled OCSP response " +
                    "(use a session-aware X509ExtendedTrustManager call)",
                e.message
            )
        }
        assertEquals(listOf("server-2arg"), delegate.calls)
    }

    @Test
    fun niapTrustManager_twoArgCheckServerTrustedPropagatesDelegateFailure() {
        val expected = CertificateExpiredException("Certificate expired")
        val delegate = RecordingExtendedTrustManager(onServer = { throw expected })
        val tm = NiapX509TrustManager(delegate, NiapCertValidator())

        try {
            tm.checkServerTrusted(null, "ECDHE_ECDSA")
            fail("Expected delegate failure to propagate")
        } catch (e: CertificateException) {
            assertSame(expected, e)
        }
        assertEquals(listOf("server-2arg"), delegate.calls)
    }

    @Test
    fun combinedTrustManager_fallsBackToSystemOnConscryptTrustAnchorNotFound() {
        val custom = RecordingExtendedTrustManager(
            onServer = {
                throw CertificateException(
                    CertPathValidatorException("Trust anchor for certification path not found.")
                )
            }
        )
        val system = RecordingExtendedTrustManager()
        val combined = NiapCertHelper.CombinedTrustManager(system, custom)
        val socket = Socket()

        combined.checkServerTrusted(null, "ECDHE_ECDSA", socket)

        assertEquals(listOf("server-socket"), custom.calls)
        assertEquals(listOf("server-socket"), system.calls)
        assertSame(socket, custom.lastSocket)
        assertSame(socket, system.lastSocket)
    }

    @Test
    fun combinedTrustManager_fallsBackToSystemOnCertPathBuilderException() {
        val custom = RecordingExtendedTrustManager(
            onServer = {
                throw CertificateException(
                    "PKIX path building failed",
                    CertPathBuilderException("unable to find valid certification path to requested target")
                )
            }
        )
        val system = RecordingExtendedTrustManager()
        val combined = NiapCertHelper.CombinedTrustManager(system, custom)
        val engine = SSLContext.getDefault().createSSLEngine()

        combined.checkServerTrusted(null, "ECDHE_ECDSA", engine)

        assertEquals(listOf("server-engine"), custom.calls)
        assertEquals(listOf("server-engine"), system.calls)
        assertSame(engine, system.lastEngine)
    }

    @Test
    fun combinedTrustManager_fallsBackToSystemOnPkixNoTrustAnchorReason() {
        val custom = RecordingExtendedTrustManager(
            onServer = {
                throw CertificateException(
                    CertPathValidatorException("no anchor", null, null, -1, PKIXReason.NO_TRUST_ANCHOR)
                )
            }
        )
        val system = RecordingExtendedTrustManager()
        val combined = NiapCertHelper.CombinedTrustManager(system, custom)

        combined.checkServerTrusted(null, "ECDHE_ECDSA")

        assertEquals(listOf("server-2arg"), custom.calls)
        assertEquals(listOf("server-2arg"), system.calls)
    }

    @Test
    fun combinedTrustManager_doesNotFallBackOnRevocationFailure() {
        val expected = CertificateException(
            CertPathValidatorException(
                "Certificate has been revoked",
                null,
                null,
                -1,
                CertPathValidatorException.BasicReason.REVOKED
            )
        )
        val custom = RecordingExtendedTrustManager(onServer = { throw expected })
        val system = RecordingExtendedTrustManager()
        val combined = NiapCertHelper.CombinedTrustManager(system, custom)

        try {
            combined.checkServerTrusted(null, "ECDHE_ECDSA", Socket())
            fail("Expected revocation failure to be rethrown without falling back")
        } catch (e: CertificateException) {
            assertSame(expected, e)
        }
        assertTrue(system.calls.isEmpty())
    }

    @Test
    fun combinedTrustManager_doesNotFallBackOnExpiredCertificate() {
        val expected = CertificateExpiredException("Certificate expired")
        val custom = RecordingExtendedTrustManager(onServer = { throw expected })
        val system = RecordingExtendedTrustManager()
        val combined = NiapCertHelper.CombinedTrustManager(system, custom)

        try {
            combined.checkServerTrusted(null, "ECDHE_ECDSA", Socket())
            fail("Expected expiry failure to be rethrown without falling back")
        } catch (e: CertificateException) {
            assertSame(expected, e)
        }
        assertTrue(system.calls.isEmpty())
    }

    @Test
    fun combinedTrustManager_doesNotFallBackOnNotYetValidCertificate() {
        val expected = CertificateNotYetValidException("Certificate not yet valid")
        val custom = RecordingExtendedTrustManager(onServer = { throw expected })
        val system = RecordingExtendedTrustManager()
        val combined = NiapCertHelper.CombinedTrustManager(system, custom)

        try {
            combined.checkServerTrusted(null, "ECDHE_ECDSA")
            fail("Expected not-yet-valid failure to be rethrown without falling back")
        } catch (e: CertificateException) {
            assertSame(expected, e)
        }
        assertTrue(system.calls.isEmpty())
    }

    @Test
    fun combinedTrustManager_doesNotFallBackOnConstraintViolation() {
        val expected = CertificateException(
            CertPathValidatorException(
                "Not a CA certificate",
                null,
                null,
                -1,
                PKIXReason.NOT_CA_CERT
            )
        )
        val custom = RecordingExtendedTrustManager(onServer = { throw expected })
        val system = RecordingExtendedTrustManager()
        val combined = NiapCertHelper.CombinedTrustManager(system, custom)

        try {
            combined.checkServerTrusted(null, "ECDHE_ECDSA")
            fail("Expected constraint failure to be rethrown without falling back")
        } catch (e: CertificateException) {
            assertSame(expected, e)
        }
        assertTrue(system.calls.isEmpty())
    }

    @Test
    fun combinedTrustManager_doesNotFallBackOnUnknownCertificateException() {
        val expected = CertificateException("Invalid signature")
        val custom = RecordingExtendedTrustManager(onServer = { throw expected })
        val system = RecordingExtendedTrustManager()
        val combined = NiapCertHelper.CombinedTrustManager(system, custom)

        try {
            combined.checkServerTrusted(null, "ECDHE_ECDSA")
            fail("Expected generic certificate failure to be rethrown without falling back")
        } catch (e: CertificateException) {
            assertSame(expected, e)
        }
        assertTrue(system.calls.isEmpty())
        assertFalse(NiapCertHelper.CombinedTrustManager.isTrustAnchorNotFound(expected))
    }
}
