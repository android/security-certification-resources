/*
 * Copyright 2026 The Android Open Source Project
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

import android.util.Log
import java.lang.reflect.InvocationTargetException
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/**
 * Session-aware [X509ExtendedTrustManager] that delegates chain building/verification to [delegate],
 * applies [NiapCertValidator] checks, and enforces hard-fail offline OCSP stapling verification
 * (RFC 6066 / FIA_X509_EXT.1.1) on server handshakes.
 *
 * Note on TLS session resumption: resumed TLS sessions do not re-invoke [checkServerTrusted],
 * so certificate and stapled OCSP revocation checks run only on full handshakes.
 */
class NiapX509TrustManager(
    private val delegate: X509TrustManager,
    private val validator: NiapCertValidator = NiapCertValidator()
) : X509ExtendedTrustManager() {

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        delegate.checkClientTrusted(chain, authType)
    }

    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        socket: Socket?
    ) {
        if (delegate is X509ExtendedTrustManager) {
            delegate.checkClientTrusted(chain, authType, socket)
        } else {
            delegate.checkClientTrusted(chain, authType)
        }
    }

    override fun checkClientTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        engine: SSLEngine?
    ) {
        if (delegate is X509ExtendedTrustManager) {
            delegate.checkClientTrusted(chain, authType, engine)
        } else {
            delegate.checkClientTrusted(chain, authType)
        }
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        delegate.checkServerTrusted(chain, authType)
        if (chain != null) {
            validator.validateCertificate(chain)
        }
        throw CertificateException(
            "Revocation status unavailable: no TLS session available to verify the stapled OCSP response " +
                "(use a session-aware X509ExtendedTrustManager call)"
        )
    }

    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        socket: Socket?
    ) {
        if (delegate is X509ExtendedTrustManager) {
            delegate.checkServerTrusted(chain, authType, socket)
        } else {
            delegate.checkServerTrusted(chain, authType)
        }
        if (chain != null) {
            validator.validateCertificate(chain)
            val sslSocket = socket as? SSLSocket
            verifyStapledOcsp(chain, sslSocket?.handshakeSession, sslSocket)
        }
    }

    override fun checkServerTrusted(
        chain: Array<out X509Certificate>?,
        authType: String?,
        engine: SSLEngine?
    ) {
        if (delegate is X509ExtendedTrustManager) {
            delegate.checkServerTrusted(chain, authType, engine)
        } else {
            delegate.checkServerTrusted(chain, authType)
        }
        if (chain != null) {
            validator.validateCertificate(chain)
            verifyStapledOcsp(chain, engine?.handshakeSession, sslSocket = null)
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> {
        return delegate.acceptedIssuers
    }

    private fun verifyStapledOcsp(
        chain: Array<out X509Certificate>,
        session: SSLSession?,
        sslSocket: SSLSocket?
    ) {
        val leafStaple = if (NiapTlsPolicy.isPublicStapleApiAvailable) {
            runCatching {
                Log.i(TAG, "OCSP staple source: public API (ExtendedSSLSession.getStatusResponses)")
            }
            val responses = when (val result = readStatusResponses(session)) {
                is StapleReadResult.Available -> result.responses
                is StapleReadResult.Unavailable -> throw CertificateException(result.reason, result.cause)
            }
            responses.firstOrNull { it.isNotEmpty() }
                ?: throw CertificateException(
                    "Revocation status unavailable: server did not staple an OCSP response (OCSP stapling is required)"
                )
        } else {
            val forcedNote = if (NiapTlsPolicy.isForceTls12WireCaptureEnabled) " [forced test mode]" else ""
            runCatching {
                Log.i(TAG, "OCSP staple source: TLS 1.2 wire capture (CertificateStatus)$forcedNote")
            }
            if (sslSocket == null) {
                throw CertificateException(
                    "Revocation status unavailable: stapled OCSP responses are not accessible on this platform version " +
                        "for SSLEngine connections"
                )
            }
            val capture = WireOcspRegistry.lookup(sslSocket)
                ?: throw CertificateException(
                    "Revocation status unavailable: stapled OCSP responses are not accessible on this platform version " +
                        "for this connection (untracked SSLSocket)"
                )
            if (capture.negotiatedTls13 || session?.protocol.equals("TLSv1.3", ignoreCase = true)) {
                throw CertificateException(
                    "Revocation status unavailable: stapled OCSP responses are not accessible on this platform version " +
                        "for TLSv1.3 connections"
                )
            }
            capture.ocspResponse?.takeIf { it.isNotEmpty() }
                ?: throw CertificateException(
                    "Revocation status unavailable: server did not staple an OCSP response (OCSP stapling is required)"
                )
        }
        OcspStapleValidator.verify(
            chain = chain,
            stapledResponse = leafStaple,
            acceptedIssuers = delegate.acceptedIssuers
        )
    }

    internal sealed interface StapleReadResult {
        data class Available(val responses: List<ByteArray>) : StapleReadResult
        data class Unavailable(val reason: String, val cause: Throwable? = null) : StapleReadResult
    }

    companion object {
        private const val TAG = "NiapX509TrustManager"

        internal fun readStatusResponses(session: SSLSession?): StapleReadResult {
            if (session == null) {
                return StapleReadResult.Unavailable(
                    "Revocation status unavailable: unable to read the stapled OCSP response from the TLS session " +
                        "(platform API unavailable: no handshake session)"
                )
            }
            if (session !is ExtendedSSLSession) {
                runCatching {
                    Log.e(
                        TAG,
                        "Handshake session ${session.javaClass.name} does not extend ExtendedSSLSession; " +
                            "cannot read stapled OCSP responses"
                    )
                }
                return StapleReadResult.Unavailable(
                    "Revocation status unavailable: unable to read the stapled OCSP response from the TLS session " +
                        "(platform API unavailable)"
                )
            }
            return try {
                StapleReadResult.Available(readViaPublicApi(session))
            } catch (e: InvocationTargetException) {
                val target = e.targetException ?: e
                runCatching {
                    Log.e(TAG, "ExtendedSSLSession.getStatusResponses() threw an error", target)
                }
                StapleReadResult.Unavailable(
                    "Revocation status unavailable: unable to read the stapled OCSP response from the TLS session " +
                        "(platform API unavailable)",
                    target
                )
            } catch (e: LinkageError) {
                runCatching {
                    Log.e(TAG, "Failed to read stapled OCSP responses from ExtendedSSLSession.getStatusResponses()", e)
                }
                StapleReadResult.Unavailable(
                    "Revocation status unavailable: unable to read the stapled OCSP response from the TLS session " +
                        "(platform API unavailable)",
                    e
                )
            } catch (e: Exception) {
                runCatching {
                    Log.e(TAG, "Failed to read stapled OCSP responses from ExtendedSSLSession.getStatusResponses()", e)
                }
                StapleReadResult.Unavailable(
                    "Revocation status unavailable: unable to read the stapled OCSP response from the TLS session " +
                        "(platform API unavailable)",
                    e
                )
            }
        }

        private fun readViaPublicApi(session: ExtendedSSLSession): List<ByteArray> {
            val method = ExtendedSSLSession::class.java.getMethod("getStatusResponses")
            val raw = method.invoke(session) as? List<*> ?: return emptyList()
            return raw.mapNotNull { it as? ByteArray }
        }
    }
}
