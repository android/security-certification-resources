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

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NiapTlsPolicyTest {

    @After
    fun tearDown() {
        NiapTlsPolicy.resetCapabilityStateForTesting()
    }

    @Test
    fun whenPublicStapleApiUnavailable_pinsToTls12OnlyRegardlessOfConfig() {
        NiapTlsPolicy.overridePublicStapleApiAvailable = false

        assertTrue(NiapTlsPolicy.effectiveEnforceTls12(enforceTls12 = false))
        assertTrue(NiapTlsPolicy.effectiveEnforceTls12(enforceTls12 = true))
        assertArrayEquals(arrayOf("TLSv1.2"), NiapTlsPolicy.allowedProtocols(enforceTls12 = false))
        assertArrayEquals(arrayOf("TLSv1.2"), NiapTlsPolicy.allowedProtocols(enforceTls12 = true))

        val suites = NiapTlsPolicy.suiteNamesForPolicy(NiapTlsPolicy.APPROVED_SUITES, enforceTls12 = false)
        assertTrue(suites.isNotEmpty())
        assertTrue(suites.none { it.startsWith("TLS_AES_") })
    }

    @Test
    fun whenPublicStapleApiAvailable_respectsEnforceTls12Config() {
        NiapTlsPolicy.overridePublicStapleApiAvailable = true

        assertFalse(NiapTlsPolicy.effectiveEnforceTls12(enforceTls12 = false))
        assertTrue(NiapTlsPolicy.effectiveEnforceTls12(enforceTls12 = true))
        assertArrayEquals(
            arrayOf("TLSv1.3", "TLSv1.2"),
            NiapTlsPolicy.allowedProtocols(enforceTls12 = false)
        )
        assertArrayEquals(
            arrayOf("TLSv1.2"),
            NiapTlsPolicy.allowedProtocols(enforceTls12 = true)
        )

        val bothSuites = NiapTlsPolicy.suiteNamesForPolicy(NiapTlsPolicy.APPROVED_SUITES, enforceTls12 = false)
        assertTrue(bothSuites.any { it == "TLS_AES_128_GCM_SHA256" })
        assertTrue(bothSuites.any { it == "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384" })

        val tls12Suites = NiapTlsPolicy.suiteNamesForPolicy(NiapTlsPolicy.APPROVED_SUITES, enforceTls12 = true)
        assertTrue(tls12Suites.none { it.startsWith("TLS_AES_") })
    }

    @Test
    fun jvmRuntime_detectsPublicStapleApiAvailable() {
        NiapTlsPolicy.resetCapabilityStateForTesting()
        // Desktop JDK 9+ provides ExtendedSSLSession.getStatusResponses()
        assertTrue(NiapTlsPolicy.isPublicStapleApiAvailable)
    }

    @Test
    fun forceTls12WireCapture_refusedWhenNotDebuggable() {
        NiapTlsPolicy.overridePublicStapleApiAvailable = true
        try {
            NiapTlsPolicy.setForceTls12WireCaptureForTesting(isDebuggable = false, enabled = true)
            fail("Expected IllegalStateException when app is not debuggable")
        } catch (e: IllegalStateException) {
            assertTrue(
                "Expected FLAG_DEBUGGABLE message, got: ${e.message}",
                e.message!!.contains("debuggable")
            )
        }
        assertFalse(NiapTlsPolicy.isForceTls12WireCaptureEnabled)
        assertTrue(NiapTlsPolicy.isPublicStapleApiAvailable)
    }

    @Test
    fun forceTls12WireCapture_whenDebuggableForcesApi36PathAndRestoresOnDisable() {
        NiapTlsPolicy.overridePublicStapleApiAvailable = true
        assertTrue(NiapTlsPolicy.isPublicStapleApiAvailable)
        assertArrayEquals(arrayOf("TLSv1.3", "TLSv1.2"), NiapTlsPolicy.allowedProtocols(enforceTls12 = false))

        NiapTlsPolicy.setForceTls12WireCaptureForTesting(isDebuggable = true, enabled = true)
        assertTrue(NiapTlsPolicy.isForceTls12WireCaptureEnabled)
        assertFalse(NiapTlsPolicy.isPublicStapleApiAvailable)
        assertTrue(NiapTlsPolicy.effectiveEnforceTls12(enforceTls12 = false))
        assertArrayEquals(arrayOf("TLSv1.2"), NiapTlsPolicy.allowedProtocols(enforceTls12 = false))
        val forcedSuites = NiapTlsPolicy.suiteNamesForPolicy(NiapTlsPolicy.APPROVED_SUITES, enforceTls12 = false)
        assertTrue(forcedSuites.isNotEmpty())
        assertTrue(forcedSuites.none { it.startsWith("TLS_AES_") })

        NiapTlsPolicy.setForceTls12WireCaptureForTesting(isDebuggable = true, enabled = false)
        assertFalse(NiapTlsPolicy.isForceTls12WireCaptureEnabled)
        assertTrue(NiapTlsPolicy.isPublicStapleApiAvailable)
        assertArrayEquals(arrayOf("TLSv1.3", "TLSv1.2"), NiapTlsPolicy.allowedProtocols(enforceTls12 = false))
    }
}
