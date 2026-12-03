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

import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.0"
}

android {
    namespace = "com.example.niap.cert.ext.manager"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.niap.cert.ext.manager"
        minSdk = 32
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
    buildFeatures {
        compose = true
    }
    lint {
        error += setOf(
            "PrivateApi",
            "DiscouragedPrivateApi",
            "SoonBlockedPrivateApi",
            "BlockedPrivateApi"
        )
        abortOnError = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    
    // Bouncy Castle for CSR generation
    implementation("org.bouncycastle:bcpkix-jdk18on:1.77")
    
    // OkHttp for EST communication
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    
    // NIAP Validator Core Library
    implementation(project(":cert-lib"))

    // Jetpack Compose UI
    val composeBom = platform("androidx.compose:compose-bom:2024.02.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
}

// --- Auto-Copy APK to TestBed Core Resources ---
val testbedRoot = gradle.extra["testbedRoot"] as File
val skipTestbedCopy = providers.gradleProperty("skipTestbedCopy")
    .map { it.isEmpty() || it.equals("true", ignoreCase = true) }
    .getOrElse(false)

tasks.register<Copy>("copyApkToCore") {
    description = "Copies the generated APK to the TestBed Core resources directory."
    enabled = !skipTestbedCopy
    onlyIf { !skipTestbedCopy }

    // Source: The output of the assembleDebug task
    from(layout.buildDirectory.dir("outputs/apk/debug"))
    include("*-debug.apk")

    // Destination: <testbedRoot>/testbed-core/composeApp/resources/
    val coreResourcesDir = File(testbedRoot, "testbed-core/composeApp/resources")
    into(coreResourcesDir)

    rename { "cert-manager-debug.apk" }

    doFirst {
        coreResourcesDir.mkdirs()
    }
    doLast {
        println("✅ APK copied to: ${coreResourcesDir.absolutePath}")
    }
}

if (!skipTestbedCopy) {
    tasks.configureEach {
        if (name == "assemble" || name == "assembleDebug") {
            finalizedBy("copyApkToCore")
        }
    }
}


