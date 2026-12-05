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

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.security.Principal
import java.security.PublicKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date

class NiapCertValidatorTest {

    private class FakeUnsupportedKeyCert(private val keyAlgorithm: String) : X509Certificate() {
        override fun getSigAlgName(): String = "SHA384withDSA"
        override fun getPublicKey(): PublicKey = object : PublicKey {
            override fun getAlgorithm(): String = keyAlgorithm
            override fun getFormat(): String = "X.509"
            override fun getEncoded(): ByteArray = ByteArray(0)
        }
        override fun hasUnsupportedCriticalExtension(): Boolean = false
        override fun getCriticalExtensionOIDs(): MutableSet<String> = mutableSetOf()
        override fun getNonCriticalExtensionOIDs(): MutableSet<String> = mutableSetOf()
        override fun getExtensionValue(oid: String?): ByteArray? = null
        override fun getEncoded(): ByteArray = ByteArray(0)
        override fun verify(key: PublicKey?) = Unit
        override fun verify(key: PublicKey?, sigProvider: String?) = Unit
        override fun toString(): String = "FakeUnsupportedKeyCert($keyAlgorithm)"
        override fun checkValidity() = Unit
        override fun checkValidity(date: Date?) = Unit
        override fun getVersion(): Int = 3
        override fun getSerialNumber(): BigInteger = BigInteger.ONE
        override fun getIssuerDN(): Principal = Principal { "CN=TestCA" }
        override fun getSubjectDN(): Principal = Principal { "CN=TestLeaf" }
        override fun getNotBefore(): Date = Date(0)
        override fun getNotAfter(): Date = Date(Long.MAX_VALUE)
        override fun getTBSCertificate(): ByteArray = ByteArray(0)
        override fun getSignature(): ByteArray = ByteArray(0)
        override fun getSigAlgOID(): String = "2.16.840.1.101.3.4.3.3"
        override fun getSigAlgParams(): ByteArray? = null
        override fun getIssuerUniqueID(): BooleanArray? = null
        override fun getSubjectUniqueID(): BooleanArray? = null
        override fun getKeyUsage(): BooleanArray? = null
        override fun getBasicConstraints(): Int = -1
    }

    @Test
    fun checkAlgorithmConstraints_rejectsUnsupportedPublicKeyTypes() {
        val validator = NiapCertValidator(
            strictSigAlg = true,
            enforceMandatoryExtensions = false,
            enforceEku = false,
            enforceCaConstraints = false
        )
        try {
            validator.validateCertificate(arrayOf(FakeUnsupportedKeyCert("Ed25519")))
            fail("Expected CertificateException for unsupported public key type")
        } catch (e: CertificateException) {
            assertTrue(
                "Unexpected message: ${e.message}",
                e.message!!.contains("Unsupported public key type: Ed25519")
            )
        }
    }
}
