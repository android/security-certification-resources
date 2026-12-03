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

import androidx.appcompat.app.AppCompatActivity
import android.os.Bundle
import android.util.Log
import androidx.work.Data
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import com.android.niap.cert.validator.NiapCertValidator

class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        setContentView(android.R.layout.simple_list_item_1)
        
        val textView = findViewById<android.widget.TextView>(android.R.id.text1)

        val url = intent.getStringExtra("openurl") ?: "https://www.google.com"
        val type = intent.getStringExtra("type") ?: "http"
        val caB64 = intent.getStringExtra("ca_b64")
        val clientP12B64 = intent.getStringExtra("client_p12_b64")
        val clientP12Pass = intent.getStringExtra("client_p12_pass") ?: "changeit"
        val repeat = (intent.getStringExtra("repeat")?.toIntOrNull()
            ?: intent.getIntExtra("repeat", 1)).coerceAtLeast(1)
        val forceTls12Wire = intent.getBooleanExtra("force_tls12_wire", false) ||
            intent.getStringExtra("force_tls12_wire")?.let {
                it.equals("true", ignoreCase = true) || it == "1"
            } == true
        val buildId = "v${BuildConfig.VERSION_NAME} (${BuildConfig.GIT_SHA}, ${BuildConfig.BUILD_TIME})"
        Log.i("TestApp", "Build: $buildId")
        Log.d("TestApp", "Build Time: ${BuildConfig.BUILD_TIME}")
        if (forceTls12Wire) {
            Log.w("TestApp", "TEST MODE: forcing TLS 1.2 wire-capture OCSP path")
        }
        Log.d(
            "TestApp",
            "URL to test: $url with type: $type repeat=$repeat " +
                "forceTls12Wire=$forceTls12Wire " +
                "hasCa=${!caB64.isNullOrEmpty()} hasClientCert=${!clientP12B64.isNullOrEmpty()}"
        )

        val modeBanner = if (forceTls12Wire) "\nTEST MODE: forcing TLS 1.2 wire-capture OCSP path" else ""
        textView.text = "Build: $buildId$modeBanner\nTesting $url using $type (repeat=$repeat)..."

        val dataBuilder = Data.Builder()
            .putString("url", url)
            .putString("type", type)
            .putInt("repeat", repeat)
            .putBoolean("force_tls12_wire", forceTls12Wire)
        if (!caB64.isNullOrEmpty()) {
            dataBuilder.putString("ca_b64", caB64)
        }
        if (!clientP12B64.isNullOrEmpty()) {
            dataBuilder.putString("client_p12_b64", clientP12B64)
            dataBuilder.putString("client_p12_pass", clientP12Pass)
        }
        val data = dataBuilder.build()

        val workRequest = OneTimeWorkRequest.Builder(NetworkWorker::class.java)
            .setInputData(data)
            .build()

        Log.d("TestApp", "Enqueuing NetworkWorker...")
        val workManager = WorkManager.getInstance(applicationContext)
        workManager.cancelAllWork()
        workManager.enqueue(workRequest)
        
        workManager.getWorkInfoByIdLiveData(workRequest.id)
            .observe(this) { workInfo ->
                if (workInfo != null) {
                    if (workInfo.state.isFinished) {
                        val status = workInfo.state.name
                        val error = workInfo.outputData.getString("error")
                        if (error != null) {
                            textView.text = "Build: $buildId$modeBanner\nResult: $status\nError: $error"
                        } else {
                            textView.text = "Build: $buildId$modeBanner\nResult: $status"
                        }
                    }
                }
            }
    }
}
