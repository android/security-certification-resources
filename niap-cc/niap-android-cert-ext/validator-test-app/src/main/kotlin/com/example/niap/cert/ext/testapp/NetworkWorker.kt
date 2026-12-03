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

package com.example.niap.cert.ext.testapp

import android.content.Context
import android.util.Base64
import android.util.Log
import androidx.work.Data
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.android.niap.cert.validator.NiapCertHelper
import com.android.niap.cert.validator.NiapTlsPolicy
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URL
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLSession
import javax.net.ssl.X509KeyManager
import okhttp3.OkHttpClient
import okhttp3.Request

class NetworkWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    private data class SessionSnapshot(
        val protocol: String,
        val cipher: String,
        val sessionIdHex: String,
        val creationTime: Long
    )

    override fun doWork(): Result {
        val urlString = inputData.getString("url") ?: return Result.failure()
        val type = inputData.getString("type") ?: "http"
        val caB64 = inputData.getString("ca_b64")
        val clientP12B64 = inputData.getString("client_p12_b64")
        val clientP12Pass = inputData.getString("client_p12_pass") ?: DEFAULT_P12_PASSWORD
        val repeat = inputData.getInt("repeat", 1).coerceAtLeast(1)
        val forceTls12Wire = inputData.getBoolean("force_tls12_wire", false)
        Log.d(
            "NetworkWorker",
            "Starting request to $urlString using $type (repeat=$repeat, forceTls12Wire=$forceTls12Wire)"
        )

        try {
            if (forceTls12Wire) {
                Log.w("NetworkWorker", "TEST MODE: forcing TLS 1.2 wire-capture OCSP path")
                NiapTlsPolicy.setForceTls12WireCaptureForTesting(applicationContext, true)
            } else if (NiapTlsPolicy.isForceTls12WireCaptureEnabled) {
                NiapTlsPolicy.setForceTls12WireCaptureForTesting(applicationContext, false)
            }
            val helper = NiapCertHelper.getInstance(applicationContext)
            Log.d("NetworkWorker", "Calling validateUrl")
            helper.validateUrl(urlString)
            Log.d("NetworkWorker", "validateUrl passed")

            val caBytes = if (!caB64.isNullOrEmpty()) {
                Base64.decode(caB64, Base64.DEFAULT)
            } else {
                null
            }
            val newTrustAnchors: () -> Map<String, InputStream>? = {
                caBytes?.let { mapOf("test_ca" to ByteArrayInputStream(it)) }
            }

            val clientKeyManager = if (!clientP12B64.isNullOrEmpty()) {
                loadClientKeyManager(clientP12B64, clientP12Pass)
            } else {
                null
            }

            var prevSnapshot: SessionSnapshot? = null
            var lastResponseCode = -1

            if (type == "okhttp3") {
                Log.d("NetworkWorker", "Configuring OkHttp")
                val capturedSession = AtomicReference<SSLSession?>(null)
                val client = helper.configureOkHttp(
                    builder = OkHttpClient.Builder(),
                    trustAnchors = newTrustAnchors(),
                    keyManager = clientKeyManager
                ).hostnameVerifier { hostname, session ->
                    Log.d("NetworkWorker", "Verifying hostname: $hostname")
                    helper.checkHostname(hostname, session)
                    capturedSession.set(session)
                    true
                }.build()
                Log.d("NetworkWorker", "OkHttp configured")

                for (i in 1..repeat) {
                    capturedSession.set(null)
                    val request = Request.Builder()
                        .url(urlString)
                        .header("Connection", "close")
                        .build()

                    Log.d("NetworkWorker", "Executing OkHttp call $i/$repeat")
                    client.newCall(request).execute().use { response ->
                        lastResponseCode = response.code
                        // Drain body so TLS 1.3 post-handshake NewSessionTicket records are processed.
                        response.body?.bytes()
                        prevSnapshot = logRequestResult(
                            index = i,
                            total = repeat,
                            responseCode = lastResponseCode,
                            session = capturedSession.get(),
                            prevSnapshot = prevSnapshot
                        )
                    }
                    client.connectionPool.evictAll()
                }
                Log.d("NetworkWorker", "OkHttp Response Code: $lastResponseCode")
                return Result.success()
            } else {
                val url = URL(urlString)
                for (i in 1..repeat) {
                    var capturedSession: SSLSession? = null
                    val connection = helper.openConnection(
                        url = url,
                        trustAnchors = newTrustAnchors(),
                        keyManager = clientKeyManager
                    )
                    connection.hostnameVerifier = HostnameVerifier { hostname, session ->
                        Log.d("NetworkWorker", "Verifying hostname: $hostname")
                        helper.checkHostname(hostname, session)
                        capturedSession = session
                        true
                    }
                    connection.setRequestProperty("Connection", "close")
                    connection.connectTimeout = 5000
                    connection.readTimeout = 5000

                    try {
                        connection.connect()
                        lastResponseCode = connection.responseCode
                        // Drain response stream so TLS 1.3 post-handshake NewSessionTicket records are processed.
                        val stream = if (lastResponseCode < 400) {
                            connection.inputStream
                        } else {
                            connection.errorStream
                        }
                        try {
                            stream?.use { it.readBytes() }
                        } catch (_: Exception) {
                            // Ignore body read errors once status code is obtained.
                        }
                        prevSnapshot = logRequestResult(
                            index = i,
                            total = repeat,
                            responseCode = lastResponseCode,
                            session = capturedSession,
                            prevSnapshot = prevSnapshot
                        )
                    } finally {
                        connection.disconnect()
                    }
                }
                Log.d("NetworkWorker", "Response Code: $lastResponseCode")
                return Result.success()
            }
        } catch (e: Exception) {
            Log.e("NetworkWorker", "Connection failed", e)
            val output = Data.Builder()
                .putString("error", e.message)
                .build()
            return Result.failure(output)
        }
    }

    private fun loadClientKeyManager(p12B64: String, password: String): X509KeyManager {
        val p12Bytes = Base64.decode(p12B64, Base64.DEFAULT)
        val passChars = password.toCharArray()
        val keyStore = KeyStore.getInstance("PKCS12")
        ByteArrayInputStream(p12Bytes).use { input ->
            keyStore.load(input, passChars)
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, passChars)
        val keyManager = kmf.keyManagers.filterIsInstance<X509KeyManager>().firstOrNull()
            ?: throw IllegalStateException("No X509KeyManager found in PKCS#12 keystore")

        val subjects = keyStore.aliases().toList()
            .filter { keyStore.isKeyEntry(it) }
            .mapNotNull { alias -> (keyStore.getCertificate(alias) as? X509Certificate)?.subjectX500Principal?.name }
        val subjectInfo = if (subjects.isNotEmpty()) subjects.joinToString("; ") else "unknown"
        Log.d("NetworkWorker", "Loaded client certificate from PKCS#12: subject=$subjectInfo")
        return keyManager
    }

    private fun logRequestResult(
        index: Int,
        total: Int,
        responseCode: Int,
        session: SSLSession?,
        prevSnapshot: SessionSnapshot?
    ): SessionSnapshot {
        val snapshot = captureSessionSnapshot(session)
        val resumed = prevSnapshot != null &&
            snapshot.sessionIdHex.isNotEmpty() &&
            snapshot.sessionIdHex == prevSnapshot.sessionIdHex &&
            snapshot.creationTime == prevSnapshot.creationTime
        Log.d(
            "NetworkWorker",
            "Request $index/$total: Response Code: $responseCode " +
                "protocol=${snapshot.protocol} cipher=${snapshot.cipher} " +
                "sessionId=${snapshot.sessionIdHex} created=${snapshot.creationTime} resumed=$resumed"
        )
        return snapshot
    }

    private fun captureSessionSnapshot(session: SSLSession?): SessionSnapshot {
        if (session == null) {
            return SessionSnapshot("unknown", "unknown", "", 0L)
        }
        val idHex = session.id?.joinToString("") { "%02x".format(it) } ?: ""
        return SessionSnapshot(
            protocol = session.protocol ?: "unknown",
            cipher = session.cipherSuite ?: "unknown",
            sessionIdHex = idHex,
            creationTime = session.creationTime
        )
    }

    companion object {
        private const val DEFAULT_P12_PASSWORD = "changeit"
    }
}
