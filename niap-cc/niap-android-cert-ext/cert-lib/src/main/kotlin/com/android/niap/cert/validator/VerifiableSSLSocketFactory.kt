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

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.nio.channels.SocketChannel
import java.util.Collections
import java.util.WeakHashMap
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Holds TLS 1.2 wire-captured OCSP staple state for a single [SSLSocket] handshake.
 */
internal class WireOcspCapture {
    @Volatile var ocspResponse: ByteArray? = null
    @Volatile var negotiatedTls13: Boolean = false
}

/**
 * Synchronized weak-key registry correlating each [SSLSocket] created by
 * [VerifiableSSLSocketFactory] with its underlying [WireOcspCapture].
 */
internal object WireOcspRegistry {
    private val captures = Collections.synchronizedMap(WeakHashMap<SSLSocket, WireOcspCapture>())

    fun register(socket: SSLSocket, capture: WireOcspCapture) {
        captures[socket] = capture
    }

    fun lookup(socket: SSLSocket?): WireOcspCapture? =
        if (socket == null) null else captures[socket]
}

/**
 * [SSLSocketFactory] wrapper that enforces protocol versions, cipher suite allowlists
 * (for both TLS 1.2 and TLS 1.3), mandatory TLS handshake extensions such as
 * Extended Master Secret (EMS, RFC 7627 / FCS_TLSC_EXT.1), and TLS 1.2 wire-level
 * `CertificateStatus` (OCSP staple) capture on the underlying socket stream while
 * keeping platform Conscrypt [SSLSocket] instances intact.
 */
class VerifiableSSLSocketFactory(
    private val delegate: SSLSocketFactory,
    private val allowedCipherSuites: Array<String>? = NiapTlsPolicy.DEFAULT_SUITE_NAMES,
    private val requireExtendedMasterSecret: Boolean = true,
    private val enabledProtocols: Array<String> = NiapTlsPolicy.allowedProtocols(enforceTls12 = false)
) : SSLSocketFactory() {

    private val allowTls13: Boolean = enabledProtocols.any { it == "TLSv1.3" }

    private val allowedCipherCodePoints: Set<Int>? =
        allowedCipherSuites?.let { NiapTlsPolicy.codePointsForNames(it, allowTls13) }

    private val needsInterposition: Boolean =
        requireExtendedMasterSecret || allowedCipherCodePoints != null || !NiapTlsPolicy.isPublicStapleApiAvailable

    override fun getDefaultCipherSuites(): Array<String> =
        allowedCipherSuites ?: delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> =
        allowedCipherSuites ?: delegate.supportedCipherSuites

    override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
        requireNotNull(s) { "Underlying socket must not be null" }
        val raw = if (needsInterposition && s !is VerifiableRawSocket) {
            VerifiableRawSocket(s, requireExtendedMasterSecret, allowedCipherCodePoints)
        } else {
            s
        }
        val sslSocket = (delegate.createSocket(raw, host, port, autoClose) as SSLSocket)
            .also(::applySocketPolicy)
        if (raw is VerifiableRawSocket) {
            WireOcspRegistry.register(sslSocket, raw.ocspCapture)
        }
        return sslSocket
    }

    override fun createSocket(host: String?, port: Int): Socket =
        createFromRawSocket({ Socket(host, port) }, host, port) { delegate.createSocket(host, port) }

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        createFromRawSocket({ Socket(host, port, localHost, localPort) }, host, port) {
            delegate.createSocket(host, port, localHost, localPort)
        }

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        createFromRawSocket({ Socket(host, port) }, host?.hostAddress, port) {
            delegate.createSocket(host, port)
        }

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        createFromRawSocket({ Socket(address, port, localAddress, localPort) }, address?.hostAddress, port) {
            delegate.createSocket(address, port, localAddress, localPort)
        }

    private inline fun createFromRawSocket(
        rawFactory: () -> Socket,
        host: String?,
        port: Int,
        fallback: () -> Socket
    ): Socket {
        if (!needsInterposition) {
            return (fallback() as SSLSocket).also(::applySocketPolicy)
        }
        val raw = rawFactory()
        return try {
            createSocket(raw, host, port, true)
        } catch (t: Throwable) {
            runCatching { raw.close() }
            throw t
        }
    }

    private fun applySocketPolicy(sslSocket: SSLSocket) {
        val supportedProtos = sslSocket.supportedProtocols.toSet()
        val targetProtos = enabledProtocols.filter { it in supportedProtos }.toTypedArray()
        if (targetProtos.isNotEmpty()) {
            sslSocket.enabledProtocols = targetProtos
        }
        if (allowedCipherSuites != null) {
            val supportedCiphers = sslSocket.supportedCipherSuites.toSet()
            val targetCiphers = allowedCipherSuites.filter { it in supportedCiphers }.toTypedArray()
            if (targetCiphers.isNotEmpty()) {
                sslSocket.enabledCipherSuites = targetCiphers
            }
        }
    }
}

internal object ServerHelloValidator {
    internal const val MAX_PRE_HELLO_BYTES = 32768
    private const val MAX_RECORD_LEN = 18432
    private const val EXT_EMS = 0x0017
    private const val EXT_SUPPORTED_VERSIONS = 0x002B
    private const val TLS_1_3 = 0x0304

    // RFC 8446 SHA-256("HelloRetryRequest")
    private val HRR_RANDOM = byteArrayOf(
        0xCF.toByte(), 0x21, 0xAD.toByte(), 0x74, 0xE5.toByte(), 0x9A.toByte(), 0x61, 0x11,
        0xBE.toByte(), 0x1D, 0x8C.toByte(), 0x02, 0x1E, 0x65, 0xB8.toByte(), 0x91.toByte(),
        0xC2.toByte(), 0xA2.toByte(), 0x11, 0x16, 0x7A, 0xBB.toByte(), 0x8C.toByte(), 0x5E,
        0x07, 0x9E.toByte(), 0x09, 0xE2.toByte(), 0xC8.toByte(), 0xA8.toByte(), 0x33, 0x9C.toByte()
    )

    sealed interface Result {
        data object NeedMoreBytes : Result
        data class HelloRetryRequest(val consumedBytes: Int) : Result
        data class PassThrough(val isTls13: Boolean = false) : Result
        data class Reject(val reason: String) : Result
    }

    fun inspect(
        wire: ByteArray,
        allowCcs: Boolean = false,
        requireEms: Boolean = true,
        allowedCipherSuites: Set<Int>? = null
    ): Result {
        if (wire.size > MAX_PRE_HELLO_BYTES) {
            return Result.Reject("Pre-ServerHello data exceeded $MAX_PRE_HELLO_BYTES bytes")
        }
        val hsBuf = ByteArrayOutputStream()
        var off = 0
        while (off + 5 <= wire.size) {
            val type = wire[off].toInt() and 0xFF
            val len = u16(wire, off + 3)
            if (len !in 1..MAX_RECORD_LEN) return Result.Reject("Invalid TLS record length: $len")
            val avail = minOf(len, wire.size - (off + 5))
            when (type) {
                0x16 -> { // Handshake
                    if (avail > 0) hsBuf.write(wire, off + 5, avail)
                    if (hasCompleteFirstMessage(hsBuf) || avail < len) {
                        if (avail == len) off += 5 + len
                        break
                    }
                }
                0x15 -> { // Alert
                    if (avail < 2) return Result.NeedMoreBytes
                    if ((wire[off + 5].toInt() and 0xFF) == 2) return Result.PassThrough(isTls13 = false)
                    if (avail < len) return Result.NeedMoreBytes
                }
                0x14 -> { // ChangeCipherSpec (allowed after TLS 1.3 HRR)
                    if (!allowCcs || len != 1) return Result.Reject("Unexpected ChangeCipherSpec")
                    if (avail < 1) return Result.NeedMoreBytes
                }
                else -> return Result.Reject("Unexpected TLS record type 0x${type.toString(16)}")
            }
            off += 5 + len
        }

        val hs = hsBuf.toByteArray()
        if (hs.size < 4) return Result.NeedMoreBytes
        val hsType = hs[0].toInt() and 0xFF
        val hsLen = ((hs[1].toInt() and 0xFF) shl 16) or u16(hs, 2)
        if (hsType != 0x02) return Result.Reject("Expected ServerHello (0x02), got 0x${hsType.toString(16)}")
        if (hsLen > MAX_PRE_HELLO_BYTES) return Result.Reject("Excessive ServerHello length: $hsLen")
        if (hs.size < 4 + hsLen) return Result.NeedMoreBytes

        return checkServerHello(
            body = hs.copyOfRange(4, 4 + hsLen),
            consumedBytes = off,
            requireEms = requireEms,
            allowedCipherSuites = allowedCipherSuites
        )
    }

    private fun checkServerHello(
        body: ByteArray,
        consumedBytes: Int,
        requireEms: Boolean,
        allowedCipherSuites: Set<Int>?
    ): Result {
        if (body.size < 38) return Result.Reject("Malformed ServerHello: length=${body.size}")
        val legacyVer = u16(body, 0)
        val isHrr = body.copyOfRange(2, 34).contentEquals(HRR_RANDOM)
        val sidLen = body[34].toInt() and 0xFF
        val cipherOff = 35 + sidLen
        var pos = cipherOff + 3
        if (sidLen > 32 || pos > body.size) return Result.Reject("Malformed ServerHello session_id")

        val cipherSuite = u16(body, cipherOff)

        var hasEms = false
        var supportedVer: Int? = null
        if (pos < body.size) {
            if (pos + 2 > body.size) return Result.Reject("Truncated ServerHello extensions length")
            val extTotal = u16(body, pos)
            pos += 2
            if (pos + extTotal != body.size) return Result.Reject("ServerHello extensions length mismatch")
            val seen = HashSet<Int>()
            while (pos < body.size) {
                if (pos + 4 > body.size) return Result.Reject("Truncated ServerHello extension header")
                val extType = u16(body, pos)
                val extLen = u16(body, pos + 2)
                pos += 4
                if (pos + extLen > body.size || !seen.add(extType)) {
                    return Result.Reject("Invalid or duplicate extension 0x${extType.toString(16)}")
                }
                when (extType) {
                    EXT_EMS -> {
                        if (extLen != 0) return Result.Reject("Non-empty EMS extension")
                        hasEms = true
                    }
                    EXT_SUPPORTED_VERSIONS -> {
                        if (extLen != 2) return Result.Reject("Invalid supported_versions length")
                        supportedVer = u16(body, pos)
                    }
                }
                pos += extLen
            }
        }

        if (allowedCipherSuites != null && cipherSuite !in allowedCipherSuites) {
            return Result.Reject(
                "Server selected cipher suite ${NiapTlsPolicy.describeCipherSuite(cipherSuite)}, " +
                    "which is not in the NIAP allowlist"
            )
        }

        val negotiatedVer = supportedVer ?: legacyVer
        if (negotiatedVer >= TLS_1_3) {
            return if (isHrr) Result.HelloRetryRequest(consumedBytes) else Result.PassThrough(isTls13 = true)
        }
        return if (!requireEms || hasEms) {
            Result.PassThrough(isTls13 = false)
        } else {
            Result.Reject(
                "TLS ServerHello (0x${negotiatedVer.toString(16)}) omitted mandatory extended_master_secret (EMS) extension"
            )
        }
    }

    private fun hasCompleteFirstMessage(buf: ByteArrayOutputStream): Boolean {
        if (buf.size() < 4) return false
        val b = buf.toByteArray()
        val len = ((b[1].toInt() and 0xFF) shl 16) or u16(b, 2)
        return b.size >= 4 + len
    }

    private fun u16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)
}

internal class Tls12HandshakeTap(
    private val capture: WireOcspCapture
) {
    companion object {
        private const val MAX_RECORD_LEN = 18432
        internal const val MAX_CERT_STATUS_BYTES = 65536
        private const val RECORD_HANDSHAKE = 0x16
        private const val HS_CERTIFICATE_STATUS = 0x16 // 22
        private const val HS_SERVER_HELLO_DONE = 0x0E  // 14
        private const val STATUS_TYPE_OCSP = 0x01
    }

    private val recHeader = ByteArray(5)
    private var recHeaderPos = 0
    private var recBytesRemaining = 0

    private val hsHeader = ByteArray(4)
    private var hsHeaderPos = 0
    private var hsType = 0
    private var hsBytesRemaining = 0
    private var certStatusBuf: ByteArrayOutputStream? = null

    var done: Boolean = false
        private set

    fun isIncompleteCertificateStatus(): Boolean = certStatusBuf != null

    /**
     * Inspects incoming TLS wire bytes without modifying them.
     * Stops automatically at `ServerHelloDone` or any non-handshake record (such as `ChangeCipherSpec`).
     *
     * @return null on success, or an error message if a `CertificateStatus` message or record is malformed.
     */
    fun feed(data: ByteArray, off: Int, len: Int): String? {
        var i = off
        val end = off + len
        while (i < end && !done) {
            if (recBytesRemaining == 0) {
                val take = minOf(5 - recHeaderPos, end - i)
                System.arraycopy(data, i, recHeader, recHeaderPos, take)
                recHeaderPos += take
                i += take
                if (recHeaderPos == 5) {
                    recHeaderPos = 0
                    val recType = recHeader[0].toInt() and 0xFF
                    val recLen = ((recHeader[3].toInt() and 0xFF) shl 8) or (recHeader[4].toInt() and 0xFF)
                    if (recType != RECORD_HANDSHAKE) {
                        if (certStatusBuf != null) {
                            return "Truncated TLS CertificateStatus message before non-handshake record 0x${recType.toString(16)}"
                        }
                        done = true
                        return null
                    }
                    if (recLen !in 1..MAX_RECORD_LEN) {
                        return "Invalid TLS handshake record length: $recLen"
                    }
                    recBytesRemaining = recLen
                }
            } else {
                val chunkLen = minOf(recBytesRemaining, end - i)
                val err = feedHandshakeBytes(data, i, chunkLen)
                if (err != null) return err
                i += chunkLen
                recBytesRemaining -= chunkLen
            }
        }
        return null
    }

    private fun feedHandshakeBytes(data: ByteArray, off: Int, len: Int): String? {
        var i = off
        val end = off + len
        while (i < end && !done) {
            if (hsBytesRemaining == 0 && hsHeaderPos < 4) {
                val take = minOf(4 - hsHeaderPos, end - i)
                System.arraycopy(data, i, hsHeader, hsHeaderPos, take)
                hsHeaderPos += take
                i += take
                if (hsHeaderPos == 4) {
                    hsType = hsHeader[0].toInt() and 0xFF
                    val hsLen = ((hsHeader[1].toInt() and 0xFF) shl 16) or
                        ((hsHeader[2].toInt() and 0xFF) shl 8) or
                        (hsHeader[3].toInt() and 0xFF)
                    hsHeaderPos = 0
                    hsBytesRemaining = hsLen

                    if (hsType == HS_CERTIFICATE_STATUS) {
                        if (hsLen == 0) {
                            return "Malformed TLS CertificateStatus message: empty body"
                        }
                        if (hsLen > MAX_CERT_STATUS_BYTES) {
                            return "TLS CertificateStatus message exceeded maximum size ($hsLen > $MAX_CERT_STATUS_BYTES bytes)"
                        }
                        certStatusBuf = ByteArrayOutputStream(minOf(hsLen, 4096))
                    } else if (hsType == HS_SERVER_HELLO_DONE && hsLen == 0) {
                        done = true
                        return null
                    }
                }
            } else {
                val take = minOf(hsBytesRemaining, end - i)
                certStatusBuf?.write(data, i, take)
                i += take
                hsBytesRemaining -= take
                if (hsBytesRemaining == 0) {
                    val buf = certStatusBuf
                    if (buf != null) {
                        certStatusBuf = null
                        val err = parseCertificateStatusBody(buf.toByteArray())
                        if (err != null) return err
                    } else if (hsType == HS_SERVER_HELLO_DONE) {
                        done = true
                        return null
                    }
                }
            }
        }
        return null
    }

    private fun parseCertificateStatusBody(body: ByteArray): String? {
        if (body.size < 4) {
            return "Malformed TLS CertificateStatus message: body too short (${body.size} bytes)"
        }
        val statusType = body[0].toInt() and 0xFF
        if (statusType != STATUS_TYPE_OCSP) {
            return "Unsupported TLS CertificateStatus status_type: $statusType (only status_type=1 ocsp is supported)"
        }
        val respLen = ((body[1].toInt() and 0xFF) shl 16) or
            ((body[2].toInt() and 0xFF) shl 8) or
            (body[3].toInt() and 0xFF)
        if (respLen == 0) {
            return "Malformed TLS CertificateStatus message: empty OCSPResponse"
        }
        if (4 + respLen != body.size) {
            return "Malformed TLS CertificateStatus message: OCSPResponse length $respLen does not match body size ${body.size - 4}"
        }
        capture.ocspResponse = body.copyOfRange(4, 4 + respLen)
        return null
    }
}

internal class VerifiableRawSocket(
    private val delegate: Socket,
    private val requireExtendedMasterSecret: Boolean = true,
    private val allowedCipherCodePoints: Set<Int>? = null
) : Socket() {
    @Volatile private var rejected = false
    internal val ocspCapture = WireOcspCapture()

    private val verifiedIn: InputStream by lazy {
        EmsVerifyingInputStream(
            delegateIn = delegate.getInputStream(),
            requireEms = requireExtendedMasterSecret,
            allowedCipherSuites = allowedCipherCodePoints,
            ocspCapture = ocspCapture,
            onReject = ::sendFatalAlertAndAbort
        )
    }
    private val guardedOut: OutputStream by lazy {
        object : FilterOutputStream(delegate.getOutputStream()) {
            override fun write(b: Int) { if (!rejected) out.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { if (!rejected) out.write(b, off, len) }
            override fun flush() { if (!rejected) out.flush() }
        }
    }

    private fun sendFatalAlertAndAbort() {
        if (rejected) return
        rejected = true
        runCatching {
            delegate.getOutputStream().apply {
                write(byteArrayOf(0x15, 0x03, 0x03, 0x00, 0x02, 0x02, 0x28)) // fatal handshake_failure
                flush()
            }
        }
        runCatching { delegate.shutdownOutput() }
    }

    override fun getInputStream(): InputStream = verifiedIn
    override fun getOutputStream(): OutputStream = guardedOut
    override fun getChannel(): SocketChannel? = null

    override fun connect(endpoint: SocketAddress?) = delegate.connect(endpoint)
    override fun connect(endpoint: SocketAddress?, timeout: Int) = delegate.connect(endpoint, timeout)
    override fun bind(bindpoint: SocketAddress?) = delegate.bind(bindpoint)
    override fun getInetAddress(): InetAddress? = delegate.inetAddress
    override fun getLocalAddress(): InetAddress = delegate.localAddress
    override fun getPort(): Int = delegate.port
    override fun getLocalPort(): Int = delegate.localPort
    override fun getRemoteSocketAddress(): SocketAddress? = delegate.remoteSocketAddress
    override fun getLocalSocketAddress(): SocketAddress? = delegate.localSocketAddress
    override fun setTcpNoDelay(on: Boolean) { delegate.tcpNoDelay = on }
    override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay
    override fun setSoLinger(on: Boolean, linger: Int) = delegate.setSoLinger(on, linger)
    override fun getSoLinger(): Int = delegate.soLinger
    override fun sendUrgentData(data: Int) = delegate.sendUrgentData(data)
    override fun setOOBInline(on: Boolean) { delegate.oobInline = on }
    override fun getOOBInline(): Boolean = delegate.oobInline
    override fun setSoTimeout(timeout: Int) { delegate.soTimeout = timeout }
    override fun getSoTimeout(): Int = delegate.soTimeout
    override fun setSendBufferSize(size: Int) { delegate.sendBufferSize = size }
    override fun getSendBufferSize(): Int = delegate.sendBufferSize
    override fun setReceiveBufferSize(size: Int) { delegate.receiveBufferSize = size }
    override fun getReceiveBufferSize(): Int = delegate.receiveBufferSize
    override fun setKeepAlive(on: Boolean) { delegate.keepAlive = on }
    override fun getKeepAlive(): Boolean = delegate.keepAlive
    override fun setTrafficClass(tc: Int) { delegate.trafficClass = tc }
    override fun getTrafficClass(): Int = delegate.trafficClass
    override fun setReuseAddress(on: Boolean) { delegate.reuseAddress = on }
    override fun getReuseAddress(): Boolean = delegate.reuseAddress
    @Synchronized override fun close() = delegate.close()
    override fun shutdownInput() = delegate.shutdownInput()
    override fun shutdownOutput() = delegate.shutdownOutput()
    override fun isConnected(): Boolean = delegate.isConnected
    override fun isBound(): Boolean = delegate.isBound
    override fun isClosed(): Boolean = delegate.isClosed
    override fun isInputShutdown(): Boolean = delegate.isInputShutdown
    override fun isOutputShutdown(): Boolean = delegate.isOutputShutdown
    override fun setPerformancePreferences(c: Int, l: Int, b: Int) = delegate.setPerformancePreferences(c, l, b)
}

internal class EmsVerifyingInputStream(
    delegateIn: InputStream,
    private val requireEms: Boolean = true,
    private val allowedCipherSuites: Set<Int>? = null,
    private val ocspCapture: WireOcspCapture? = null,
    private val onReject: () -> Unit
) : FilterInputStream(delegateIn) {
    private val pending = ByteArrayOutputStream()
    private var replay: ByteArray? = null
    private var replayPos = 0
    private var verified = false
    private var seenHrr = false
    private var tls12Tap: Tls12HandshakeTap? = null
    private var failure: String? = null

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == -1) -1 else (one[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException()
        if (len == 0) return 0
        failure?.let { throw SSLHandshakeException(it) }

        replay?.let { buf ->
            val n = minOf(len, buf.size - replayPos)
            System.arraycopy(buf, replayPos, b, off, n)
            replayPos += n
            if (replayPos >= buf.size) { replay = null; replayPos = 0 }
            return n
        }
        if (verified) {
            val n = `in`.read(b, off, len)
            val tap = tls12Tap
            if (tap != null) {
                if (n == -1) {
                    if (tap.isIncompleteCertificateStatus()) {
                        failHandshake("TLS connection closed before CertificateStatus completed")
                    }
                    tls12Tap = null
                    return -1
                }
                val err = tap.feed(b, off, n)
                if (err != null) failHandshake(err)
                if (tap.done) tls12Tap = null
            }
            return n
        }

        val chunk = ByteArray(4096)
        while (true) {
            if (pending.size() > 0) {
                val wire = pending.toByteArray()
                val res = ServerHelloValidator.inspect(
                    wire = wire,
                    allowCcs = seenHrr,
                    requireEms = requireEms,
                    allowedCipherSuites = allowedCipherSuites
                )
                when (res) {
                    is ServerHelloValidator.Result.PassThrough -> {
                        verified = true
                        pending.reset()
                        if (res.isTls13) {
                            ocspCapture?.negotiatedTls13 = true
                        } else if (ocspCapture != null) {
                            val tap = Tls12HandshakeTap(ocspCapture)
                            val err = tap.feed(wire, 0, wire.size)
                            if (err != null) failHandshake(err)
                            if (!tap.done) {
                                tls12Tap = tap
                            }
                        }
                        replay = wire
                        return read(b, off, len)
                    }
                    is ServerHelloValidator.Result.HelloRetryRequest -> {
                        seenHrr = true
                        pending.reset()
                        val consumed = minOf(res.consumedBytes, wire.size)
                        replay = wire.copyOfRange(0, consumed)
                        if (consumed < wire.size) {
                            pending.write(wire, consumed, wire.size - consumed)
                        }
                        return read(b, off, len)
                    }
                    is ServerHelloValidator.Result.Reject -> failHandshake(res.reason)
                    ServerHelloValidator.Result.NeedMoreBytes -> Unit
                }
            }
            val n = `in`.read(chunk)
            if (n == -1) {
                if (pending.size() == 0) { verified = true; return -1 }
                failHandshake("TLS connection closed before ServerHello completed")
            }
            if (pending.size() + n > ServerHelloValidator.MAX_PRE_HELLO_BYTES) {
                failHandshake("TLS pre-ServerHello buffer limit exceeded")
            }
            pending.write(chunk, 0, n)
        }
    }

    override fun available(): Int = (replay?.let { it.size - replayPos } ?: 0) + `in`.available()

    private fun failHandshake(reason: String): Nothing {
        runCatching { Log.e("VerifiableSSLSocket", reason) }
        failure = reason
        onReject()
        throw SSLHandshakeException(reason)
    }
}
