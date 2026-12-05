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
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val gitShortSha: String = run {
    val gitMarker = File(rootDir, ".git")
    if (!gitMarker.exists()) {
        "unknown"
    } else {
        try {
            val proc = ProcessBuilder("git", "rev-parse", "--short", "HEAD")
                .directory(rootDir)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            if (proc.waitFor() == 0 && out.isNotEmpty()) out else "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }
}

val buildTimestamp: String = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'")
    .withZone(ZoneOffset.UTC)
    .format(Instant.now())

android {
    namespace = "com.example.niap.cert.ext.testapp"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.niap.cert.ext.testapp"
        minSdk = 32
        targetSdk = 34
        versionCode = 2
        versionName = "1.1.0"

        buildConfigField("String", "BUILD_TIME", "\"$buildTimestamp\"")
        buildConfigField("String", "GIT_SHA", "\"$gitShortSha\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    flavorDimensions.add("mode")
    productFlavors {
        create("strict") {
            dimension = "mode"
        }
        create("relaxed") {
            dimension = "mode"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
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
    implementation(project(":cert-lib"))
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}

val testbedRoot = gradle.extra["testbedRoot"] as File
val skipTestbedCopy = providers.gradleProperty("skipTestbedCopy")
    .map { it.isEmpty() || it.equals("true", ignoreCase = true) }
    .getOrElse(false)

tasks.register<Copy>("copyApkToCore") {
    description = "Copies the generated APKs to the TestBed Core resources directory."
    enabled = !skipTestbedCopy
    onlyIf { !skipTestbedCopy }

    from(layout.buildDirectory.dir("outputs/apk"))
    include("**/*-debug.apk")
    val coreResourcesDir = File(testbedRoot, "testbed-core/composeApp/resources")
    into(coreResourcesDir)
    eachFile {
        path = name
    }
    includeEmptyDirs = false
    doFirst {
        coreResourcesDir.mkdirs()
    }
    doLast {
        println("✅ APKs copied to: ${coreResourcesDir.absolutePath}")
    }
}

if (!skipTestbedCopy) {
    tasks.configureEach {
        if (name == "assemble" || name == "assembleDebug" || name.startsWith("assemble")) {
            finalizedBy("copyApkToCore")
        }
    }
}
