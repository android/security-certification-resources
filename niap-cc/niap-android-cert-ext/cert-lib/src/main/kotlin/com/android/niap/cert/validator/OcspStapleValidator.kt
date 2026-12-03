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

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.cert.CertPathValidator
import java.security.cert.CertPathValidatorException
import java.security.cert.CertPathValidatorException.BasicReason
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.PKIXReason
import java.security.cert.PKIXRevocationChecker
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.util.EnumSet

/**
 * Verifies a server-stapled OCSP response offline (no network access, hard fail)
 * using PKIX [PKIXRevocationChecker] and enforces FIA_X509_EXT.1.1 OCSP signature
 * and signer key constraints.
 */
internal object OcspStapleValidator {

    private const val OID_ID_PKIX_OCSP_BASIC = "1.3.6.1.5.5.7.48.1.1"

    private val ALLOWED_OCSP_SIG_OIDS: Set<String> = setOf(
        "1.2.840.10045.4.3.3",   // ecdsa-with-SHA384
        "1.2.840.10045.4.3.4",   // ecdsa-with-SHA512
        "1.2.840.113549.1.1.12", // sha384WithRSAEncryption
        "1.2.840.113549.1.1.13"  // sha512WithRSAEncryption
    )

    private val ALLOWED_EC_FIELD_SIZES: Set<Int> = setOf(384, 521)
    private const val MIN_RSA_KEY_BITS = 3072

    /**
     * Verifies [stapledResponse] for the leaf certificate (`chain[0]`) with no network access.
     *
     * @throws CertificateException whose cause is a [CertPathValidatorException] on any failure.
     */
    fun verify(
        chain: Array<out X509Certificate>,
        stapledResponse: ByteArray,
        acceptedIssuers: Array<X509Certificate> = emptyArray()
    ) {
        if (chain.isEmpty()) {
            val cpve = CertPathValidatorException(
                "Certificate chain is empty",
                null,
                null,
                -1,
                BasicReason.UNDETERMINED_REVOCATION_STATUS
            )
            throw CertificateException(cpve.message, cpve)
        }

        val leaf = chain[0]
        val (pathCerts, anchor, issuerCert) = resolvePathAndAnchor(chain, acceptedIssuers)

        val cf = CertificateFactory.getInstance("X.509")
        val certPath = try {
            cf.generateCertPath(pathCerts)
        } catch (e: GeneralSecurityException) {
            val cpve = CertPathValidatorException(
                "Failed to build CertPath for OCSP verification: ${e.message}",
                e,
                null,
                -1,
                BasicReason.UNDETERMINED_REVOCATION_STATUS
            )
            throw CertificateException(cpve.message, cpve)
        }

        try {
            val cpv = CertPathValidator.getInstance("PKIX")
            val revChecker = cpv.revocationChecker as PKIXRevocationChecker
            revChecker.options = EnumSet.of(
                PKIXRevocationChecker.Option.ONLY_END_ENTITY,
                PKIXRevocationChecker.Option.NO_FALLBACK
            )
            revChecker.ocspResponses = mapOf(leaf to stapledResponse)

            val params = PKIXParameters(setOf(anchor)).apply {
                isRevocationEnabled = false
                addCertPathChecker(revChecker)
            }
            cpv.validate(certPath, params)
        } catch (e: CertPathValidatorException) {
            throw CertificateException(
                "Stapled OCSP verification failed (${e.reason}): ${e.message}",
                e
            )
        } catch (e: GeneralSecurityException) {
            val cpve = CertPathValidatorException(
                "Stapled OCSP verification failed: ${e.message}",
                e,
                certPath,
                0,
                BasicReason.UNDETERMINED_REVOCATION_STATUS
            )
            throw CertificateException(cpve.message, cpve)
        }

        enforceOcspSignaturePolicy(stapledResponse, issuerCert, certPath)
    }

    private data class ResolvedChain(
        val pathCerts: List<X509Certificate>,
        val anchor: TrustAnchor,
        val issuerCert: X509Certificate
    )

    private fun resolvePathAndAnchor(
        chain: Array<out X509Certificate>,
        acceptedIssuers: Array<X509Certificate>
    ): ResolvedChain {
        val topCert = chain.last()
        val isTopSelfSigned = topCert.subjectX500Principal == topCert.issuerX500Principal

        if (isTopSelfSigned && chain.size >= 2) {
            return ResolvedChain(
                pathCerts = chain.dropLast(1),
                anchor = TrustAnchor(topCert, null),
                issuerCert = chain[1]
            )
        }

        // Server omitted the root CA from the TLS chain — locate the anchor in acceptedIssuers.
        val anchorCert = findIssuerCert(topCert, acceptedIssuers)
            ?: if (isTopSelfSigned) topCert else null

        if (anchorCert == null) {
            val cpve = CertPathValidatorException(
                "Unable to locate trust anchor for OCSP verification (issuer=${topCert.issuerX500Principal.name})",
                null,
                null,
                -1,
                PKIXReason.NO_TRUST_ANCHOR
            )
            throw CertificateException(cpve.message, cpve)
        }

        val issuerCert = if (chain.size >= 2) chain[1] else anchorCert
        return ResolvedChain(
            pathCerts = chain.toList(),
            anchor = TrustAnchor(anchorCert, null),
            issuerCert = issuerCert
        )
    }

    private fun findIssuerCert(
        cert: X509Certificate,
        candidates: Array<X509Certificate>
    ): X509Certificate? {
        val matching = candidates.filter { it.subjectX500Principal == cert.issuerX500Principal }
        if (matching.isEmpty()) return null
        for (candidate in matching) {
            try {
                cert.verify(candidate.publicKey)
                return candidate
            } catch (_: GeneralSecurityException) {
                // Try next candidate with the same subject DN
            }
        }
        return matching.first()
    }

    private fun enforceOcspSignaturePolicy(
        stapledResponse: ByteArray,
        issuerCert: X509Certificate,
        certPath: java.security.cert.CertPath
    ) {
        val parsed = try {
            parseBasicOcspResponse(stapledResponse)
        } catch (e: IllegalArgumentException) {
            val cpve = CertPathValidatorException(
                "Malformed DER in stapled OCSP response: ${e.message}",
                e,
                certPath,
                0,
                BasicReason.UNDETERMINED_REVOCATION_STATUS
            )
            throw CertificateException(cpve.message, cpve)
        }

        if (parsed.signatureAlgOid !in ALLOWED_OCSP_SIG_OIDS) {
            val cpve = CertPathValidatorException(
                "OCSP response signature algorithm OID ${parsed.signatureAlgOid} is not permitted " +
                    "by FIA_X509_EXT.1.1 (allowed: $ALLOWED_OCSP_SIG_OIDS)",
                null,
                certPath,
                0,
                BasicReason.ALGORITHM_CONSTRAINED
            )
            throw CertificateException(cpve.message, cpve)
        }

        val signerCert = parsed.embeddedCerts.firstOrNull() ?: issuerCert
        val pubKey = signerCert.publicKey
        when (pubKey) {
            is ECPublicKey -> {
                val fieldSize = pubKey.params?.curve?.field?.fieldSize ?: 0
                if (fieldSize !in ALLOWED_EC_FIELD_SIZES) {
                    val cpve = CertPathValidatorException(
                        "OCSP signer EC key field size $fieldSize bits is not permitted " +
                            "by FIA_X509_EXT.1.1 (must be P-384 or P-521)",
                        null,
                        certPath,
                        0,
                        BasicReason.ALGORITHM_CONSTRAINED
                    )
                    throw CertificateException(cpve.message, cpve)
                }
            }
            is RSAPublicKey -> {
                val bits = pubKey.modulus.bitLength()
                if (bits < MIN_RSA_KEY_BITS) {
                    val cpve = CertPathValidatorException(
                        "OCSP signer RSA key size $bits bits is less than minimum $MIN_RSA_KEY_BITS bits " +
                            "required by FIA_X509_EXT.1.1",
                        null,
                        certPath,
                        0,
                        BasicReason.ALGORITHM_CONSTRAINED
                    )
                    throw CertificateException(cpve.message, cpve)
                }
            }
            else -> {
                val cpve = CertPathValidatorException(
                    "Unsupported OCSP signer public key algorithm: ${pubKey.algorithm}",
                    null,
                    certPath,
                    0,
                    BasicReason.ALGORITHM_CONSTRAINED
                )
                throw CertificateException(cpve.message, cpve)
            }
        }
    }

    internal data class ParsedBasicOcsp(
        val signatureAlgOid: String,
        val embeddedCerts: List<X509Certificate>
    )

    internal fun parseBasicOcspResponse(der: ByteArray): ParsedBasicOcsp {
        val outer = DerReader(der).readTlv(expectedTag = 0x30)
        val outerReader = DerReader(outer.value)

        // responseStatus ENUMERATED
        val statusTlv = outerReader.readTlv(expectedTag = 0x0A)
        val status = if (statusTlv.value.size == 1) statusTlv.value[0].toInt() and 0xFF else -1
        require(status == 0) { "OCSPResponseStatus is not successful (status=$status)" }

        // responseBytes [0] EXPLICIT ResponseBytes
        require(outerReader.hasRemaining()) { "Missing responseBytes in OCSPResponse" }
        val respBytesTag = outerReader.readTlv(expectedTag = 0xA0)
        val respBytesSeq = DerReader(respBytesTag.value).readTlv(expectedTag = 0x30)
        val respBytesReader = DerReader(respBytesSeq.value)

        val responseTypeOid = decodeOid(respBytesReader.readTlv(expectedTag = 0x06).value)
        require(responseTypeOid == OID_ID_PKIX_OCSP_BASIC) {
            "Unsupported OCSP responseType OID: $responseTypeOid"
        }
        val responseOctets = respBytesReader.readTlv(expectedTag = 0x04).value

        // BasicOCSPResponse ::= SEQUENCE { tbsResponseData, signatureAlgorithm, signature, certs [0] OPTIONAL }
        val basicSeq = DerReader(responseOctets).readTlv(expectedTag = 0x30)
        val basicReader = DerReader(basicSeq.value)

        // 1. tbsResponseData SEQUENCE
        basicReader.readTlv(expectedTag = 0x30)

        // 2. signatureAlgorithm AlgorithmIdentifier ::= SEQUENCE { algorithm OID, parameters ANY OPTIONAL }
        val sigAlgSeq = basicReader.readTlv(expectedTag = 0x30)
        val sigAlgOid = decodeOid(DerReader(sigAlgSeq.value).readTlv(expectedTag = 0x06).value)

        // 3. signature BIT STRING
        basicReader.readTlv(expectedTag = 0x03)

        // 4. certs [0] EXPLICIT SEQUENCE OF Certificate OPTIONAL
        val certs = mutableListOf<X509Certificate>()
        if (basicReader.hasRemaining()) {
            val certsWrapper = basicReader.readTlv(expectedTag = 0xA0)
            val certsSeq = DerReader(certsWrapper.value).readTlv(expectedTag = 0x30)
            val certsReader = DerReader(certsSeq.value)
            val cf = CertificateFactory.getInstance("X.509")
            while (certsReader.hasRemaining()) {
                val certTlv = certsReader.readTlv(expectedTag = 0x30)
                val cert = cf.generateCertificate(ByteArrayInputStream(certTlv.fullEncoded)) as X509Certificate
                certs.add(cert)
            }
        }

        return ParsedBasicOcsp(sigAlgOid, certs)
    }

    private data class DerTlv(
        val tag: Int,
        val value: ByteArray,
        val fullEncoded: ByteArray
    )

    private class DerReader(private val data: ByteArray) {
        private var pos = 0

        fun hasRemaining(): Boolean = pos < data.size

        fun readTlv(expectedTag: Int? = null): DerTlv {
            val start = pos
            require(pos < data.size) { "Unexpected end of DER input" }
            val tag = data[pos++].toInt() and 0xFF
            if (expectedTag != null) {
                require(tag == expectedTag) {
                    "Expected DER tag 0x${expectedTag.toString(16)}, got 0x${tag.toString(16)}"
                }
            }
            require(pos < data.size) { "Truncated DER length" }
            val firstLen = data[pos++].toInt() and 0xFF
            val len = if ((firstLen and 0x80) == 0) {
                firstLen
            } else {
                val numBytes = firstLen and 0x7F
                require(numBytes in 1..4) { "Unsupported DER length encoding ($numBytes bytes)" }
                require(pos + numBytes <= data.size) { "Truncated DER multi-byte length" }
                var acc = 0
                for (i in 0 until numBytes) {
                    acc = (acc shl 8) or (data[pos++].toInt() and 0xFF)
                }
                acc
            }
            require(len >= 0 && pos + len <= data.size) { "DER value exceeds input bounds" }
            val value = data.copyOfRange(pos, pos + len)
            pos += len
            val fullEncoded = data.copyOfRange(start, pos)
            return DerTlv(tag, value, fullEncoded)
        }
    }

    private fun decodeOid(bytes: ByteArray): String {
        require(bytes.isNotEmpty()) { "Empty OID" }
        val first = bytes[0].toInt() and 0xFF
        val arc0 = minOf(first / 40, 2)
        val arc1 = first - arc0 * 40
        val sb = StringBuilder().append(arc0).append('.').append(arc1)
        var i = 1
        while (i < bytes.size) {
            var value = BigInteger.ZERO
            var b: Int
            do {
                require(i < bytes.size) { "Truncated OID subidentifier" }
                b = bytes[i++].toInt() and 0xFF
                value = value.shiftLeft(7).or(BigInteger.valueOf((b and 0x7F).toLong()))
            } while ((b and 0x80) != 0)
            sb.append('.').append(value)
        }
        return sb.toString()
    }
}
