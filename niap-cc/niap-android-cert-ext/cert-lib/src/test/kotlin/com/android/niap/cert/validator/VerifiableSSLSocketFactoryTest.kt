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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import javax.net.ssl.SSLHandshakeException

class VerifiableSSLSocketFactoryTest {

    private fun buildServerHelloBody(
        legacyVersion: Int = 0x0303,
        random: ByteArray = ByteArray(32) { (it + 1).toByte() },
        sessionId: ByteArray = ByteArray(32) { 0xAA.toByte() },
        cipherSuite: Int = 0xC02C,
        extensions: List<Pair<Int, ByteArray>>? = emptyList()
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((legacyVersion ushr 8) and 0xFF)
        out.write(legacyVersion and 0xFF)
        out.write(random)
        out.write(sessionId.size)
        out.write(sessionId)
        out.write((cipherSuite ushr 8) and 0xFF)
        out.write(cipherSuite and 0xFF)
        out.write(0x00)

        if (extensions != null) {
            val extBuf = ByteArrayOutputStream()
            for ((extType, extData) in extensions) {
                extBuf.write((extType ushr 8) and 0xFF)
                extBuf.write(extType and 0xFF)
                extBuf.write((extData.size ushr 8) and 0xFF)
                extBuf.write(extData.size and 0xFF)
                extBuf.write(extData)
            }
            val extBytes = extBuf.toByteArray()
            out.write((extBytes.size ushr 8) and 0xFF)
            out.write(extBytes.size and 0xFF)
            out.write(extBytes)
        }
        return out.toByteArray()
    }

    private fun wrapHandshake(hsType: Int, body: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            write(hsType and 0xFF)
            write((body.size ushr 16) and 0xFF)
            write((body.size ushr 8) and 0xFF)
            write(body.size and 0xFF)
            write(body)
        }.toByteArray()

    private fun wrapRecord(contentType: Int, payload: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            write(contentType and 0xFF)
            write(0x03); write(0x03)
            write((payload.size ushr 8) and 0xFF)
            write(payload.size and 0xFF)
            write(payload)
        }.toByteArray()

    @Test
    fun tls12WithEms_isAcceptedAndReplayedIntact() {
        val sh = buildServerHelloBody(
            extensions = listOf(0xFF01 to byteArrayOf(0x00), 0x0017 to ByteArray(0))
        )
        val wire = wrapRecord(0x16, wrapHandshake(0x02, sh)) +
            byteArrayOf(0x17, 0x03, 0x03, 0x00, 0x02, 0x11, 0x22)

        var rejected = false
        val readBack = EmsVerifyingInputStream(ByteArrayInputStream(wire)) { rejected = true }.readBytes()

        assertFalse(rejected)
        assertArrayEquals(wire, readBack)
    }

    @Test
    fun tls12OmittingEms_isRejectedWithSSLHandshakeException() {
        val sh = buildServerHelloBody(
            extensions = listOf(0xFF01 to byteArrayOf(0x00), 0x000B to byteArrayOf(0x01, 0x00))
        )
        val wire = wrapRecord(0x16, wrapHandshake(0x02, sh))

        var rejectedCount = 0
        val stream = EmsVerifyingInputStream(ByteArrayInputStream(wire)) { rejectedCount++ }

        try {
            stream.read(ByteArray(256))
            fail("Expected SSLHandshakeException when TLS 1.2 ServerHello omits EMS")
        } catch (e: SSLHandshakeException) {
            assertTrue(e.message!!.contains("extended_master_secret"))
        }
        assertEquals(1, rejectedCount)
    }

    @Test
    fun tls12WithNoExtensionsBlock_isRejected() {
        val wire = wrapRecord(0x16, wrapHandshake(0x02, buildServerHelloBody(extensions = null)))
        assertTrue(ServerHelloValidator.inspect(wire) is ServerHelloValidator.Result.Reject)
    }

    @Test
    fun tls12WithNonEmptyEms_isRejected() {
        val sh = buildServerHelloBody(extensions = listOf(0x0017 to byteArrayOf(0x01)))
        val wire = wrapRecord(0x16, wrapHandshake(0x02, sh))
        assertTrue(ServerHelloValidator.inspect(wire) is ServerHelloValidator.Result.Reject)
    }

    @Test
    fun tls13WithoutEms_isAccepted() {
        val sh = buildServerHelloBody(
            cipherSuite = 0x1302,
            extensions = listOf(0x002B to byteArrayOf(0x03, 0x04))
        )
        val wire = wrapRecord(0x16, wrapHandshake(0x02, sh))
        assertEquals(ServerHelloValidator.Result.PassThrough(isTls13 = true), ServerHelloValidator.inspect(wire))
    }

    @Test
    fun fragmentedRecords_reassemblesAndEnforcesEms() {
        val hs = wrapHandshake(0x02, buildServerHelloBody(extensions = listOf(0x0017 to ByteArray(0))))
        val fullWire = wrapRecord(0x16, hs.copyOfRange(0, 20)) + wrapRecord(0x16, hs.copyOfRange(20, hs.size))

        val drip = object : InputStream() {
            var pos = 0
            override fun read(): Int = if (pos < fullWire.size) fullWire[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= fullWire.size) return -1
                val n = minOf(3, len, fullWire.size - pos)
                System.arraycopy(fullWire, pos, b, off, n)
                pos += n
                return n
            }
        }

        val out = EmsVerifyingInputStream(drip) { fail("Unexpected rejection") }.readBytes()
        assertArrayEquals(fullWire, out)
    }

    private val defaultAllowedCodePoints = NiapTlsPolicy.codePointsForNames(NiapTlsPolicy.DEFAULT_SUITE_NAMES)

    private val hrrRandom = byteArrayOf(
        0xCF.toByte(), 0x21, 0xAD.toByte(), 0x74, 0xE5.toByte(), 0x9A.toByte(), 0x61, 0x11,
        0xBE.toByte(), 0x1D, 0x8C.toByte(), 0x02, 0x1E, 0x65, 0xB8.toByte(), 0x91.toByte(),
        0xC2.toByte(), 0xA2.toByte(), 0x11, 0x16, 0x7A, 0xBB.toByte(), 0x8C.toByte(), 0x5E,
        0x07, 0x9E.toByte(), 0x09, 0xE2.toByte(), 0xC8.toByte(), 0xA8.toByte(), 0x33, 0x9C.toByte()
    )

    @Test
    fun tls13ChaCha20_isRejectedWithSuiteNameAndFatalAlert() {
        val sh = buildServerHelloBody(
            cipherSuite = 0x1303,
            extensions = listOf(0x002B to byteArrayOf(0x03, 0x04))
        )
        val wire = wrapRecord(0x16, wrapHandshake(0x02, sh))

        var rejectedCount = 0
        val stream = EmsVerifyingInputStream(
            delegateIn = ByteArrayInputStream(wire),
            onReject = { rejectedCount++ },
            requireEms = true,
            allowedCipherSuites = defaultAllowedCodePoints
        )

        try {
            stream.read(ByteArray(256))
            fail("Expected SSLHandshakeException for TLS 1.3 ChaCha20 (0x1303)")
        } catch (e: SSLHandshakeException) {
            assertTrue(
                "Unexpected message: ${e.message}",
                e.message!!.contains("0x1303 (TLS_CHACHA20_POLY1305_SHA256)")
            )
            assertTrue(e.message!!.contains("NIAP allowlist"))
        }
        assertEquals(1, rejectedCount)
    }

    @Test
    fun tls12ChaCha20_isRejectedEvenWithEms() {
        val sh = buildServerHelloBody(
            cipherSuite = 0xCCA9,
            extensions = listOf(0x0017 to ByteArray(0))
        )
        val wire = wrapRecord(0x16, wrapHandshake(0x02, sh))

        val res = ServerHelloValidator.inspect(
            wire = wire,
            requireEms = true,
            allowedCipherSuites = defaultAllowedCodePoints
        )
        assertTrue(res is ServerHelloValidator.Result.Reject)
        val reason = (res as ServerHelloValidator.Result.Reject).reason
        assertTrue(
            "Unexpected reason: $reason",
            reason.contains("0xCCA9 (TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256)")
        )
    }

    @Test
    fun tls13Aes128Gcm_andTls12Aes256Gcm_areAccepted() {
        val tls13Wire = wrapRecord(
            0x16,
            wrapHandshake(
                0x02,
                buildServerHelloBody(
                    cipherSuite = 0x1301,
                    extensions = listOf(0x002B to byteArrayOf(0x03, 0x04))
                )
            )
        )
        assertEquals(
            ServerHelloValidator.Result.PassThrough(isTls13 = true),
            ServerHelloValidator.inspect(
                wire = tls13Wire,
                requireEms = true,
                allowedCipherSuites = defaultAllowedCodePoints
            )
        )

        val tls12Wire = wrapRecord(
            0x16,
            wrapHandshake(
                0x02,
                buildServerHelloBody(
                    cipherSuite = 0xC02C,
                    extensions = listOf(0x0017 to ByteArray(0))
                )
            )
        )
        assertEquals(
            ServerHelloValidator.Result.PassThrough(isTls13 = false),
            ServerHelloValidator.inspect(
                wire = tls12Wire,
                requireEms = true,
                allowedCipherSuites = defaultAllowedCodePoints
            )
        )
    }

    @Test
    fun hrrWithDisallowedCipherSuite_isRejectedImmediately() {
        val hrr = buildServerHelloBody(
            random = hrrRandom,
            cipherSuite = 0x1303,
            extensions = listOf(0x002B to byteArrayOf(0x03, 0x04))
        )
        val wire = wrapRecord(0x16, wrapHandshake(0x02, hrr))

        val res = ServerHelloValidator.inspect(
            wire = wire,
            requireEms = true,
            allowedCipherSuites = defaultAllowedCodePoints
        )
        assertTrue(res is ServerHelloValidator.Result.Reject)
        assertTrue((res as ServerHelloValidator.Result.Reject).reason.contains("0x1303"))
    }

    @Test
    fun hrrWithAllowedCipherSuite_followedByCcsAndAllowedServerHello_isAccepted() {
        val hrrWire = wrapRecord(
            0x16,
            wrapHandshake(
                0x02,
                buildServerHelloBody(
                    random = hrrRandom,
                    cipherSuite = 0x1301,
                    extensions = listOf(0x002B to byteArrayOf(0x03, 0x04))
                )
            )
        )
        val ccsWire = wrapRecord(0x14, byteArrayOf(0x01))
        val shWire = wrapRecord(
            0x16,
            wrapHandshake(
                0x02,
                buildServerHelloBody(
                    cipherSuite = 0x1301,
                    extensions = listOf(0x002B to byteArrayOf(0x03, 0x04))
                )
            )
        )
        val fullWire = hrrWire + ccsWire + shWire

        val readBack = EmsVerifyingInputStream(
            delegateIn = ByteArrayInputStream(fullWire),
            onReject = { fail("Unexpected rejection") },
            requireEms = true,
            allowedCipherSuites = defaultAllowedCodePoints
        ).readBytes()

        assertArrayEquals(fullWire, readBack)
    }

    @Test
    fun hrrWithAllowedCipherSuite_followedByDisallowedServerHello_isRejected() {
        val hrrWire = wrapRecord(
            0x16,
            wrapHandshake(
                0x02,
                buildServerHelloBody(
                    random = hrrRandom,
                    cipherSuite = 0x1301,
                    extensions = listOf(0x002B to byteArrayOf(0x03, 0x04))
                )
            )
        )
        val ccsWire = wrapRecord(0x14, byteArrayOf(0x01))
        val badShWire = wrapRecord(
            0x16,
            wrapHandshake(
                0x02,
                buildServerHelloBody(
                    cipherSuite = 0x1303,
                    extensions = listOf(0x002B to byteArrayOf(0x03, 0x04))
                )
            )
        )
        val fullWire = hrrWire + ccsWire + badShWire

        var rejectedCount = 0
        val stream = EmsVerifyingInputStream(
            delegateIn = ByteArrayInputStream(fullWire),
            onReject = { rejectedCount++ },
            requireEms = true,
            allowedCipherSuites = defaultAllowedCodePoints
        )

        try {
            stream.readBytes()
            fail("Expected SSLHandshakeException when post-HRR ServerHello selects 0x1303")
        } catch (e: SSLHandshakeException) {
            assertTrue(e.message!!.contains("0x1303"))
        }
        assertEquals(1, rejectedCount)
    }

    @Test
    fun xmlCipherSuiteResolution_emptyReturnsBuiltinAndNarrowingWorks() {
        assertEquals(NiapTlsPolicy.APPROVED_SUITES, NiapTlsPolicy.resolveAllowedCipherSuites(null))
        assertEquals(NiapTlsPolicy.APPROVED_SUITES, NiapTlsPolicy.resolveAllowedCipherSuites(emptyList()))

        val narrowed = NiapTlsPolicy.resolveAllowedCipherSuites(
            listOf("TLS_AES_256_GCM_SHA384", "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384")
        )
        assertEquals(2, narrowed.size)
        assertEquals(listOf(0x1302, 0xC02C), narrowed.map { it.codePoint })
    }

    @Test
    fun xmlCipherSuiteResolution_rejectsNonApprovedOrUnknownSuites() {
        try {
            NiapTlsPolicy.resolveAllowedCipherSuites(listOf("TLS_CHACHA20_POLY1305_SHA256"))
            fail("Expected IllegalArgumentException for non-approved suite")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("TLS_CHACHA20_POLY1305_SHA256"))
        }

        try {
            NiapTlsPolicy.resolveAllowedCipherSuites(listOf("TLS_NON_EXISTENT_SUITE"))
            fail("Expected IllegalArgumentException for unknown suite")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("TLS_NON_EXISTENT_SUITE"))
        }
    }

    private fun buildCertificateStatusBody(
        ocspDer: ByteArray,
        statusType: Int = 0x01,
        declaredLength: Int = ocspDer.size
    ): ByteArray = ByteArrayOutputStream().apply {
        write(statusType and 0xFF)
        write((declaredLength ushr 16) and 0xFF)
        write((declaredLength ushr 8) and 0xFF)
        write(declaredLength and 0xFF)
        write(ocspDer)
    }.toByteArray()

    @Test
    fun wireCapture_tls12SeparateRecords_capturesOcspAndReplaysIntact() {
        val fakeOcsp = byteArrayOf(0x30, 0x09, 0x0A, 0x01, 0x00, 0xA0.toByte(), 0x04, 0x01, 0x02, 0x03, 0x04)
        val sh = wrapRecord(0x16, wrapHandshake(0x02, buildServerHelloBody(extensions = listOf(0x0017 to ByteArray(0)))))
        val cert = wrapRecord(0x16, wrapHandshake(0x0B, ByteArray(128) { 0x42 }))
        val status = wrapRecord(0x16, wrapHandshake(0x16, buildCertificateStatusBody(fakeOcsp)))
        val done = wrapRecord(0x16, wrapHandshake(0x0E, ByteArray(0)))
        val appData = wrapRecord(0x17, byteArrayOf(0x55, 0x66, 0x77))
        val fullWire = sh + cert + status + done + appData

        val capture = WireOcspCapture()
        val readBack = EmsVerifyingInputStream(
            delegateIn = ByteArrayInputStream(fullWire),
            requireEms = true,
            allowedCipherSuites = defaultAllowedCodePoints,
            ocspCapture = capture
        ) { fail("Unexpected rejection") }.readBytes()

        assertArrayEquals(fullWire, readBack)
        assertFalse(capture.negotiatedTls13)
        assertArrayEquals(fakeOcsp, capture.ocspResponse)
    }

    @Test
    fun wireCapture_tls12MultipleMessagesInSingleRecord_capturesOcspAndReplaysIntact() {
        val fakeOcsp = ByteArray(64) { (it * 3 + 7).toByte() }
        val combinedHandshake =
            wrapHandshake(0x02, buildServerHelloBody(extensions = listOf(0x0017 to ByteArray(0)))) +
                wrapHandshake(0x0B, ByteArray(40) { 0x11 }) +
                wrapHandshake(0x16, buildCertificateStatusBody(fakeOcsp)) +
                wrapHandshake(0x0C, ByteArray(32) { 0x22 }) +
                wrapHandshake(0x0E, ByteArray(0))
        val fullWire = wrapRecord(0x16, combinedHandshake)

        val capture = WireOcspCapture()
        val readBack = EmsVerifyingInputStream(
            delegateIn = ByteArrayInputStream(fullWire),
            requireEms = true,
            allowedCipherSuites = defaultAllowedCodePoints,
            ocspCapture = capture
        ) { fail("Unexpected rejection") }.readBytes()

        assertArrayEquals(fullWire, readBack)
        assertArrayEquals(fakeOcsp, capture.ocspResponse)
    }

    @Test
    fun wireCapture_tls12FragmentedAcrossRecordsAndSmallReads_capturesOcsp() {
        val fakeOcsp = ByteArray(90) { (it + 0x10).toByte() }
        val sh = wrapRecord(0x16, wrapHandshake(0x02, buildServerHelloBody(extensions = listOf(0x0017 to ByteArray(0)))))
        val statusMsg = wrapHandshake(0x16, buildCertificateStatusBody(fakeOcsp))
        val statusFrag1 = wrapRecord(0x16, statusMsg.copyOfRange(0, 17))
        val statusFrag2 = wrapRecord(0x16, statusMsg.copyOfRange(17, 51))
        val statusFrag3 = wrapRecord(0x16, statusMsg.copyOfRange(51, statusMsg.size))
        val done = wrapRecord(0x16, wrapHandshake(0x0E, ByteArray(0)))
        val fullWire = sh + statusFrag1 + statusFrag2 + statusFrag3 + done

        val drip = object : InputStream() {
            var pos = 0
            override fun read(): Int = if (pos < fullWire.size) fullWire[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= fullWire.size) return -1
                val n = minOf(3, len, fullWire.size - pos)
                System.arraycopy(fullWire, pos, b, off, n)
                pos += n
                return n
            }
        }

        val capture = WireOcspCapture()
        val readBack = EmsVerifyingInputStream(
            delegateIn = drip,
            requireEms = true,
            allowedCipherSuites = defaultAllowedCodePoints,
            ocspCapture = capture
        ) { fail("Unexpected rejection") }.readBytes()

        assertArrayEquals(fullWire, readBack)
        assertArrayEquals(fakeOcsp, capture.ocspResponse)
    }

    @Test
    fun wireCapture_nonOcspStatusType_isRejected() {
        val sh = wrapRecord(0x16, wrapHandshake(0x02, buildServerHelloBody(extensions = listOf(0x0017 to ByteArray(0)))))
        val badStatus = wrapRecord(0x16, wrapHandshake(0x16, buildCertificateStatusBody(byteArrayOf(1, 2, 3), statusType = 2)))
        val fullWire = sh + badStatus

        var rejectedCount = 0
        val stream = EmsVerifyingInputStream(
            delegateIn = ByteArrayInputStream(fullWire),
            requireEms = true,
            allowedCipherSuites = defaultAllowedCodePoints,
            ocspCapture = WireOcspCapture()
        ) { rejectedCount++ }

        try {
            stream.readBytes()
            fail("Expected SSLHandshakeException for non-OCSP status_type")
        } catch (e: SSLHandshakeException) {
            assertTrue("Unexpected message: ${e.message}", e.message!!.contains("status_type"))
        }
        assertEquals(1, rejectedCount)
    }

    @Test
    fun wireCapture_malformedAndTruncatedCertificateStatus_isRejected() {
        val sh = wrapRecord(0x16, wrapHandshake(0x02, buildServerHelloBody(extensions = listOf(0x0017 to ByteArray(0)))))

        // Length mismatch inside CertificateStatus body
        val mismatchStatus = wrapRecord(
            0x16,
            wrapHandshake(0x16, buildCertificateStatusBody(byteArrayOf(1, 2, 3, 4), declaredLength = 10))
        )
        var rejected1 = 0
        try {
            EmsVerifyingInputStream(
                delegateIn = ByteArrayInputStream(sh + mismatchStatus),
                requireEms = true,
                allowedCipherSuites = defaultAllowedCodePoints,
                ocspCapture = WireOcspCapture()
            ) { rejected1++ }.readBytes()
            fail("Expected SSLHandshakeException for length mismatch")
        } catch (e: SSLHandshakeException) {
            assertTrue("Unexpected message: ${e.message}", e.message!!.contains("CertificateStatus"))
        }
        assertEquals(1, rejected1)

        // Truncated EOF mid-CertificateStatus
        val statusMsg = wrapHandshake(0x16, buildCertificateStatusBody(ByteArray(40) { 0x33 }))
        val truncatedRecord = wrapRecord(0x16, statusMsg.copyOfRange(0, 20))
        var rejected2 = 0
        try {
            EmsVerifyingInputStream(
                delegateIn = ByteArrayInputStream(sh + truncatedRecord),
                requireEms = true,
                allowedCipherSuites = defaultAllowedCodePoints,
                ocspCapture = WireOcspCapture()
            ) { rejected2++ }.readBytes()
            fail("Expected SSLHandshakeException for truncated CertificateStatus")
        } catch (e: SSLHandshakeException) {
            assertTrue("Unexpected message: ${e.message}", e.message!!.contains("CertificateStatus"))
        }
        assertEquals(1, rejected2)
    }

    @Test
    fun wireCapture_resumedTls12CcsAndTls13_stopTappingCleanly() {
        // Resumed TLS 1.2: ServerHello followed by ChangeCipherSpec + encrypted Finished
        val sh12 = wrapRecord(0x16, wrapHandshake(0x02, buildServerHelloBody(extensions = listOf(0x0017 to ByteArray(0)))))
        val ccs = wrapRecord(0x14, byteArrayOf(0x01))
        val encFin = wrapRecord(0x16, ByteArray(48) { 0x7E }) // encrypted bytes, not plaintext handshake
        val resumedWire = sh12 + ccs + encFin

        val capture12 = WireOcspCapture()
        val read12 = EmsVerifyingInputStream(
            delegateIn = ByteArrayInputStream(resumedWire),
            requireEms = true,
            allowedCipherSuites = defaultAllowedCodePoints,
            ocspCapture = capture12
        ) { fail("Unexpected rejection on resumed TLS 1.2") }.readBytes()
        assertArrayEquals(resumedWire, read12)
        assertFalse(capture12.negotiatedTls13)
        assertEquals(null, capture12.ocspResponse)

        // TLS 1.3: ServerHello followed by encrypted ApplicationData
        val sh13 = wrapRecord(
            0x16,
            wrapHandshake(
                0x02,
                buildServerHelloBody(
                    cipherSuite = 0x1301,
                    extensions = listOf(0x002B to byteArrayOf(0x03, 0x04))
                )
            )
        )
        val app13 = wrapRecord(0x17, ByteArray(64) { 0x5A })
        val tls13Wire = sh13 + app13

        val capture13 = WireOcspCapture()
        val read13 = EmsVerifyingInputStream(
            delegateIn = ByteArrayInputStream(tls13Wire),
            requireEms = true,
            allowedCipherSuites = defaultAllowedCodePoints,
            ocspCapture = capture13
        ) { fail("Unexpected rejection on TLS 1.3") }.readBytes()
        assertArrayEquals(tls13Wire, read13)
        assertTrue(capture13.negotiatedTls13)
        assertEquals(null, capture13.ocspResponse)
    }

    @Test
    fun wireOcspRegistry_correlatesRegisteredSocket() {
        val sslSocket = javax.net.ssl.SSLContext.getDefault().socketFactory.createSocket() as javax.net.ssl.SSLSocket
        val capture = WireOcspCapture().apply { ocspResponse = byteArrayOf(0x30, 0x03, 0x0A, 0x01, 0x00) }
        WireOcspRegistry.register(sslSocket, capture)

        val lookedUp = WireOcspRegistry.lookup(sslSocket)
        assertEquals(capture, lookedUp)
        assertArrayEquals(capture.ocspResponse, lookedUp?.ocspResponse)
        assertEquals(null, WireOcspRegistry.lookup(null))
        sslSocket.close()
    }
}
