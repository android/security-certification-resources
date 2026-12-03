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

import android.content.Context
import android.util.Log
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.TlsVersion

/**
 * Helper class to create secure network objects using NiapCertValidator.
 *
 * Caches one [SSLContext] and wrapped [SSLSocketFactory] per unique configuration
 * (trust-anchor policy, anchor certificate encodings, key-manager identity, and EMS setting)
 * so repeated [openConnection] and [configureOkHttp] calls share the TLS client session cache
 * (enabling TLS session resumption) and connection pools.
 */
class NiapCertHelper private constructor(
    private val validator: NiapCertValidator = NiapCertValidator(),
    private val allowedCipherSuites: List<NiapTlsPolicy.CipherSuite> = NiapTlsPolicy.APPROVED_SUITES,
    private val trustAnchorPolicy: TrustAnchorOptions = TrustAnchorOptions.BOTH_CA,
    private val enforceTls12: Boolean = false,
    private val requireExtendedMasterSecret: Boolean = true
) {
    enum class TrustAnchorOptions {
        USER_CA_ONLY,
        BOTH_CA,
        SYSTEM_CA_ONLY
    }

    internal data class TlsStack(
        val sslContext: SSLContext,
        val trustManager: NiapX509TrustManager,
        val socketFactory: SSLSocketFactory
    )

    private class IdentityKey(val ref: Any?) {
        override fun equals(other: Any?): Boolean = other is IdentityKey && ref === other.ref
        override fun hashCode(): Int = System.identityHashCode(ref)
    }

    private data class StackCacheKey(
        val options: TrustAnchorOptions,
        val anchorDigestHex: String,
        val keyManagerIdentity: IdentityKey,
        val requireEms: Boolean
    )

    private val stackCache = ConcurrentHashMap<StackCacheKey, TlsStack>()

    internal fun clearCache() {
        stackCache.clear()
    }

    internal fun cacheSizeForTesting(): Int = stackCache.size
    
    /**
     * Validates that the URL uses HTTPS.
     */
    fun validateUrl(url: String) {
        validator.validateUrl(url)
    }

    companion object {
        @Volatile
        private var instance: NiapCertHelper? = null

        /**
         * Resets the singleton instance and clears cached SSLContexts / socket factories.
         */
        fun resetInstance() {
            synchronized(this) {
                instance?.clearCache()
                instance = null
            }
        }

        internal fun clearActiveCaches() {
            synchronized(this) {
                instance?.clearCache()
            }
        }

        internal fun createForTesting(
            validator: NiapCertValidator = NiapCertValidator(),
            allowedCipherSuites: List<NiapTlsPolicy.CipherSuite> = NiapTlsPolicy.APPROVED_SUITES,
            trustAnchorPolicy: TrustAnchorOptions = TrustAnchorOptions.BOTH_CA,
            enforceTls12: Boolean = false,
            requireExtendedMasterSecret: Boolean = true
        ): NiapCertHelper = NiapCertHelper(
            validator = validator,
            allowedCipherSuites = allowedCipherSuites,
            trustAnchorPolicy = trustAnchorPolicy,
            enforceTls12 = enforceTls12,
            requireExtendedMasterSecret = requireExtendedMasterSecret
        )

        /**
         * Gets the singleton instance of NiapCertHelper, initializing it from XML config if necessary.
         */
        fun getInstance(context: Context): NiapCertHelper {
            return instance ?: synchronized(this) {
                instance ?: fromConfig(context).also { instance = it }
            }
        }
        /**
         * Creates a NiapCertHelper by loading configuration from res/xml/niap_security_config.xml.
         */
        fun fromConfig(context: Context): NiapCertHelper {
            val resId = context.resources.getIdentifier("niap_security_config", "xml", context.packageName)
            val parser = if (resId != 0) {
                context.resources.getXml(resId)
            } else {
                val libResId = context.resources.getIdentifier("niap_security_config", "xml", "com.android.niap.cert.validator")
                if (libResId != 0) {
                    context.resources.getXml(libResId)
                } else {
                    throw IllegalStateException("niap_security_config.xml not found")
                }
            }
            
            var strictSigAlg = true
            val prohibitedTlds = mutableSetOf<String>()
            val allowedCiphers = mutableListOf<String>()
            var trustAnchorPolicy = TrustAnchorOptions.BOTH_CA
            var enforceMandatoryExtensions = true
            var enforceEku = true
            var enforceCaConstraints = true
            var enforceTls12 = false
            var requireExtendedMasterSecret = true
            var requiredEkus = listOf("serverAuth")
            
            var eventType = parser.eventType
            var currentTag = ""
            
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        currentTag = parser.name
                    }
                    XmlPullParser.TEXT -> {
                        val text = parser.text.trim()
                        if (text.isNotEmpty()) {
                            when (currentTag) {
                                "niap-rfc8603-strict-sigalg" -> {
                                    strictSigAlg = text.toBoolean()
                                }
                                "tld" -> {
                                    prohibitedTlds.add(text)
                                }
                                "cipher" -> {
                                    allowedCiphers.add(text)
                                }
                                "trust-anchor-policy" -> {
                                    trustAnchorPolicy = TrustAnchorOptions.valueOf(text.uppercase())
                                }
                                "enforce-mandatory-extensions" -> {
                                    enforceMandatoryExtensions = text.toBoolean()
                                }
                                "enforce-eku" -> {
                                    enforceEku = text.toBoolean()
                                }
                                "enforce-ca-constraints" -> {
                                    enforceCaConstraints = text.toBoolean()
                                }
                                "enforce-tls-1-2" -> {
                                    enforceTls12 = text.toBoolean()
                                }
                                "require-extended-master-secret" -> {
                                    requireExtendedMasterSecret = text.toBoolean()
                                }
                                "required-eku" -> {
                                    requiredEkus = text.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        currentTag = ""
                    }
                }
                eventType = parser.next()
            }
            
           
            val validator = NiapCertValidator(
                strictSigAlg = strictSigAlg,
                prohibitedTldWildcards = prohibitedTlds,
                enforceCaConstraints = enforceCaConstraints,
                enforceMandatoryExtensions = enforceMandatoryExtensions,
                enforceEku = enforceEku,
                requiredEkus = requiredEkus
            )
            val resolvedSuites = NiapTlsPolicy.resolveAllowedCipherSuites(allowedCiphers)
            return NiapCertHelper(
                validator,
                resolvedSuites,
                trustAnchorPolicy,
                enforceTls12,
                requireExtendedMasterSecret
            )
        }
    }

    private fun parseTrustAnchors(
        trustAnchors: Map<String, InputStream>?
    ): List<Pair<String, X509Certificate>> {
        if (trustAnchors.isNullOrEmpty()) return emptyList()
        val cf = CertificateFactory.getInstance("X.509")
        return trustAnchors.map { (alias, stream) ->
            alias to (cf.generateCertificate(stream) as X509Certificate)
        }
    }

    private fun computeAnchorsDigest(anchors: List<Pair<String, X509Certificate>>): String {
        if (anchors.isEmpty()) return ""
        val perCert = anchors.map { (_, cert) -> sha256Hex(cert.encoded) }.sorted()
        val md = MessageDigest.getInstance("SHA-256")
        perCert.forEach { md.update(it.toByteArray(Charsets.UTF_8)) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun createTrustManager(
        options: TrustAnchorOptions,
        parsedAnchors: List<Pair<String, X509Certificate>>
    ): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())

        return when (options) {
            TrustAnchorOptions.SYSTEM_CA_ONLY -> {
                tmf.init(null as KeyStore?)
                tmf.trustManagers.first { it is X509TrustManager } as X509TrustManager
            }
            TrustAnchorOptions.USER_CA_ONLY -> {
                val store = KeyStore.getInstance(KeyStore.getDefaultType())
                store.load(null, null)
                for ((alias, cert) in parsedAnchors) {
                    store.setCertificateEntry(alias, cert)
                }
                tmf.init(store)
                tmf.trustManagers.first { it is X509TrustManager } as X509TrustManager
            }
            TrustAnchorOptions.BOTH_CA -> {
                tmf.init(null as KeyStore?)
                val systemTm = tmf.trustManagers.first { it is X509TrustManager } as X509TrustManager
                if (parsedAnchors.isEmpty()) {
                    return systemTm
                }
                val store = KeyStore.getInstance(KeyStore.getDefaultType())
                store.load(null, null)
                for ((alias, cert) in parsedAnchors) {
                    store.setCertificateEntry(alias, cert)
                }
                val userTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                userTmf.init(store)
                val userTm = userTmf.trustManagers.first { it is X509TrustManager } as X509TrustManager

                CombinedTrustManager(systemTm, userTm)
            }
        }
    }

    internal fun getOrCreateTlsStack(
        options: TrustAnchorOptions = trustAnchorPolicy,
        trustAnchors: Map<String, InputStream>? = null,
        keyManager: X509KeyManager? = null,
        requireEmsOverride: Boolean? = null
    ): TlsStack {
        val parsedAnchors = parseTrustAnchors(trustAnchors)
        val effectiveOptions = if (options == TrustAnchorOptions.BOTH_CA && parsedAnchors.isEmpty()) {
            TrustAnchorOptions.SYSTEM_CA_ONLY
        } else {
            options
        }
        val effectiveRequireEms = requireEmsOverride ?: requireExtendedMasterSecret
        val key = StackCacheKey(
            options = effectiveOptions,
            anchorDigestHex = computeAnchorsDigest(parsedAnchors),
            keyManagerIdentity = IdentityKey(keyManager),
            requireEms = effectiveRequireEms
        )
        return stackCache.computeIfAbsent(key) {
            val effectiveTls12 = NiapTlsPolicy.effectiveEnforceTls12(enforceTls12)
            val baseTm = createTrustManager(effectiveOptions, parsedAnchors)
            val niapTrustManager = NiapX509TrustManager(baseTm, validator)
            val sslContext = if (effectiveTls12) {
                SSLContext.getInstance("TLSv1.2")
            } else {
                SSLContext.getInstance("TLS")
            }
            val kms = keyManager?.let { arrayOf<javax.net.ssl.KeyManager>(it) }
            sslContext.init(kms, arrayOf(niapTrustManager), null)

            val suiteNames = NiapTlsPolicy.suiteNamesForPolicy(allowedCipherSuites, effectiveTls12)
            val protocols = NiapTlsPolicy.allowedProtocols(effectiveTls12)
            val wrappedFactory = VerifiableSSLSocketFactory(
                delegate = sslContext.socketFactory,
                allowedCipherSuites = suiteNames,
                requireExtendedMasterSecret = effectiveRequireEms,
                enabledProtocols = protocols
            )
            TlsStack(sslContext, niapTrustManager, wrappedFactory)
        }
    }

    fun createSSLSocketFactory(): SSLSocketFactory =
        getOrCreateTlsStack(trustAnchorPolicy, null, null).socketFactory

    fun createSSLSocketFactory(keyManager: X509KeyManager?): SSLSocketFactory =
        getOrCreateTlsStack(trustAnchorPolicy, null, keyManager).socketFactory

    fun createSSLSocketFactory(
        trustAnchors: Map<String, InputStream>,
        options: TrustAnchorOptions = trustAnchorPolicy
    ): SSLSocketFactory =
        getOrCreateTlsStack(options, trustAnchors, null).socketFactory

    fun createSSLSocketFactory(
        trustAnchors: Map<String, InputStream>?,
        options: TrustAnchorOptions = trustAnchorPolicy,
        keyManager: X509KeyManager?
    ): SSLSocketFactory =
        getOrCreateTlsStack(options, trustAnchors, keyManager).socketFactory

    /**
     * Opens a [HttpsURLConnection] for the given URL and applies NIAP security settings,
     * reusing the cached [SSLContext] and [SSLSocketFactory] for session resumption and pooling.
     */
    fun openConnection(url: URL): HttpsURLConnection =
        openConnection(url, null, trustAnchorPolicy, null)

    /**
     * Opens a [HttpsURLConnection] using an optional client-certificate [X509KeyManager].
     */
    fun openConnection(url: URL, keyManager: X509KeyManager?): HttpsURLConnection =
        openConnection(url, null, trustAnchorPolicy, keyManager)

    /**
     * Opens a [HttpsURLConnection] with optional custom trust anchors and client-certificate
     * [X509KeyManager], reusing the cached [SSLContext] and [SSLSocketFactory].
     */
    fun openConnection(
        url: URL,
        trustAnchors: Map<String, InputStream>?,
        options: TrustAnchorOptions = trustAnchorPolicy,
        keyManager: X509KeyManager? = null
    ): HttpsURLConnection {
        val connection = url.openConnection() as HttpsURLConnection
        connection.sslSocketFactory = getOrCreateTlsStack(options, trustAnchors, keyManager).socketFactory
        return connection
    }

    /**
     * Verifies the hostname against the SSL session.
     */
    fun checkHostname(hostname: String, session: SSLSession) {
        validator.checkHostname(hostname, session)
    }

    fun configureOkHttp(builder: OkHttpClient.Builder): OkHttpClient.Builder =
        configureOkHttp(builder, getOrCreateTlsStack(trustAnchorPolicy, null, null))

    fun configureOkHttp(
        builder: OkHttpClient.Builder,
        keyManager: X509KeyManager?
    ): OkHttpClient.Builder =
        configureOkHttp(builder, getOrCreateTlsStack(trustAnchorPolicy, null, keyManager))

    fun configureOkHttp(
        builder: OkHttpClient.Builder,
        trustAnchors: Map<String, InputStream>,
        options: TrustAnchorOptions = trustAnchorPolicy
    ): OkHttpClient.Builder =
        configureOkHttp(builder, getOrCreateTlsStack(options, trustAnchors, null))

    fun configureOkHttp(
        builder: OkHttpClient.Builder,
        trustAnchors: Map<String, InputStream>?,
        options: TrustAnchorOptions = trustAnchorPolicy,
        keyManager: X509KeyManager?
    ): OkHttpClient.Builder =
        configureOkHttp(builder, getOrCreateTlsStack(options, trustAnchors, keyManager))

    internal fun configureOkHttp(builder: OkHttpClient.Builder, stack: TlsStack): OkHttpClient.Builder {
        val effectiveTls12 = NiapTlsPolicy.effectiveEnforceTls12(enforceTls12)
        val suiteNames = NiapTlsPolicy.suiteNamesForPolicy(allowedCipherSuites, effectiveTls12)
        val connectionSpecBuilder = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
        if (effectiveTls12) {
            connectionSpecBuilder.tlsVersions(TlsVersion.TLS_1_2)
        } else {
            connectionSpecBuilder.tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
        }
        connectionSpecBuilder.cipherSuites(*suiteNames)

        return builder
            .sslSocketFactory(stack.socketFactory, stack.trustManager)
            .connectionSpecs(listOf(connectionSpecBuilder.build()))
    }

    internal class CombinedTrustManager(
        private val systemTm: X509TrustManager,
        private val customTm: X509TrustManager
    ) : javax.net.ssl.X509ExtendedTrustManager() {

        override fun checkClientTrusted(
            chain: Array<out java.security.cert.X509Certificate>?,
            authType: String?
        ) {
            runWithFallback(
                primary = { customTm.checkClientTrusted(chain, authType) },
                fallback = { systemTm.checkClientTrusted(chain, authType) }
            )
        }

        override fun checkClientTrusted(
            chain: Array<out java.security.cert.X509Certificate>?,
            authType: String?,
            socket: java.net.Socket?
        ) {
            runWithFallback(
                primary = { delegateClient(customTm, chain, authType, socket) },
                fallback = { delegateClient(systemTm, chain, authType, socket) }
            )
        }

        override fun checkClientTrusted(
            chain: Array<out java.security.cert.X509Certificate>?,
            authType: String?,
            engine: javax.net.ssl.SSLEngine?
        ) {
            runWithFallback(
                primary = { delegateClient(customTm, chain, authType, engine) },
                fallback = { delegateClient(systemTm, chain, authType, engine) }
            )
        }

        override fun checkServerTrusted(
            chain: Array<out java.security.cert.X509Certificate>?,
            authType: String?
        ) {
            runWithFallback(
                primary = { customTm.checkServerTrusted(chain, authType) },
                fallback = { systemTm.checkServerTrusted(chain, authType) }
            )
        }

        override fun checkServerTrusted(
            chain: Array<out java.security.cert.X509Certificate>?,
            authType: String?,
            socket: java.net.Socket?
        ) {
            runWithFallback(
                primary = { delegateServer(customTm, chain, authType, socket) },
                fallback = { delegateServer(systemTm, chain, authType, socket) }
            )
        }

        override fun checkServerTrusted(
            chain: Array<out java.security.cert.X509Certificate>?,
            authType: String?,
            engine: javax.net.ssl.SSLEngine?
        ) {
            runWithFallback(
                primary = { delegateServer(customTm, chain, authType, engine) },
                fallback = { delegateServer(systemTm, chain, authType, engine) }
            )
        }

        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> {
            return systemTm.acceptedIssuers + customTm.acceptedIssuers
        }

        private inline fun runWithFallback(primary: () -> Unit, fallback: () -> Unit) {
            try {
                primary()
            } catch (e: java.security.cert.CertificateException) {
                if (isTrustAnchorNotFound(e)) {
                    fallback()
                } else {
                    throw e
                }
            }
        }

        private fun delegateClient(
            tm: X509TrustManager,
            chain: Array<out java.security.cert.X509Certificate>?,
            authType: String?,
            socket: java.net.Socket?
        ) {
            if (tm is javax.net.ssl.X509ExtendedTrustManager) {
                tm.checkClientTrusted(chain, authType, socket)
            } else {
                tm.checkClientTrusted(chain, authType)
            }
        }

        private fun delegateClient(
            tm: X509TrustManager,
            chain: Array<out java.security.cert.X509Certificate>?,
            authType: String?,
            engine: javax.net.ssl.SSLEngine?
        ) {
            if (tm is javax.net.ssl.X509ExtendedTrustManager) {
                tm.checkClientTrusted(chain, authType, engine)
            } else {
                tm.checkClientTrusted(chain, authType)
            }
        }

        private fun delegateServer(
            tm: X509TrustManager,
            chain: Array<out java.security.cert.X509Certificate>?,
            authType: String?,
            socket: java.net.Socket?
        ) {
            if (tm is javax.net.ssl.X509ExtendedTrustManager) {
                tm.checkServerTrusted(chain, authType, socket)
            } else {
                tm.checkServerTrusted(chain, authType)
            }
        }

        private fun delegateServer(
            tm: X509TrustManager,
            chain: Array<out java.security.cert.X509Certificate>?,
            authType: String?,
            engine: javax.net.ssl.SSLEngine?
        ) {
            if (tm is javax.net.ssl.X509ExtendedTrustManager) {
                tm.checkServerTrusted(chain, authType, engine)
            } else {
                tm.checkServerTrusted(chain, authType)
            }
        }

        companion object {
            internal fun isTrustAnchorNotFound(error: Throwable): Boolean {
                var sawAnchorNotFound = false
                var current: Throwable? = error
                var depth = 0
                while (current != null && depth < 16) {
                    when (current) {
                        is java.security.cert.CertificateExpiredException,
                        is java.security.cert.CertificateNotYetValidException,
                        is java.security.cert.CertificateRevokedException -> return false

                        is java.security.cert.CertPathValidatorException -> {
                            val reason = current.reason
                            if (reason == java.security.cert.PKIXReason.NO_TRUST_ANCHOR) {
                                sawAnchorNotFound = true
                            } else if (reason != java.security.cert.CertPathValidatorException.BasicReason.UNSPECIFIED) {
                                return false
                            }
                        }

                        is java.security.cert.CertPathBuilderException -> {
                            sawAnchorNotFound = true
                        }
                    }

                    val msg = current.message?.lowercase()
                    if (msg != null && (
                            msg.contains("trust anchor for certification path not found") ||
                                msg.contains("trust anchor not found") ||
                                msg.contains("unable to find valid certification path") ||
                                msg.contains("no trust anchor") ||
                                msg.contains("pkix path building failed")
                            )
                    ) {
                        sawAnchorNotFound = true
                    }

                    current = current.cause
                    depth++
                }
                return sawAnchorNotFound
            }
        }
    }
}
