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
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import java.net.Socket
import java.net.URL
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.X509KeyManager

class NiapCertHelperCacheTest {

    private class DummyKeyManager : X509KeyManager {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?): Array<X509Certificate>? = null
        override fun getPrivateKey(alias: String?): PrivateKey? = null
    }

    @Test
    fun openConnectionAndCreateSocketFactory_reuseSameCachedStack() {
        val helper = NiapCertHelper.createForTesting(
            trustAnchorPolicy = NiapCertHelper.TrustAnchorOptions.SYSTEM_CA_ONLY
        )
        val factory1 = helper.createSSLSocketFactory()
        val factory2 = helper.createSSLSocketFactory()
        val conn1 = helper.openConnection(URL("https://example.com"))
        val conn2 = helper.openConnection(URL("https://example.com"))

        assertSame(factory1, factory2)
        assertSame(factory1, conn1.sslSocketFactory)
        assertSame(factory1, conn2.sslSocketFactory)
        assertEquals(1, helper.cacheSizeForTesting())
    }

    @Test
    fun keyManagerIdentity_partitionsCacheEntries() {
        val helper = NiapCertHelper.createForTesting(
            trustAnchorPolicy = NiapCertHelper.TrustAnchorOptions.SYSTEM_CA_ONLY
        )
        val km1 = DummyKeyManager()
        val km2 = DummyKeyManager()

        val fNoKm = helper.createSSLSocketFactory()
        val fKm1a = helper.createSSLSocketFactory(km1)
        val fKm1b = helper.createSSLSocketFactory(km1)
        val fKm2 = helper.createSSLSocketFactory(km2)

        assertSame(fKm1a, fKm1b)
        assertNotSame(fNoKm, fKm1a)
        assertNotSame(fKm1a, fKm2)
        assertEquals(3, helper.cacheSizeForTesting())
    }

    @Test
    fun clearCache_evictsCachedFactories() {
        val helper = NiapCertHelper.createForTesting(
            trustAnchorPolicy = NiapCertHelper.TrustAnchorOptions.SYSTEM_CA_ONLY
        )
        val before = helper.createSSLSocketFactory()
        assertEquals(1, helper.cacheSizeForTesting())

        helper.clearCache()
        assertEquals(0, helper.cacheSizeForTesting())

        val after = helper.createSSLSocketFactory()
        assertNotSame(before, after)
    }
}
