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

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "niap-android-cert-ext"

val testbedRoot: File = providers.gradleProperty("testbedRoot").orNull
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it).canonicalFile }
    ?: listOf("..", "../../..")
        .map { file(it).canonicalFile }
        .firstOrNull { File(it, "testbedui-plugins/common-utils").isDirectory }
    ?: file("..").canonicalFile

gradle.extra["testbedRoot"] = testbedRoot

include(":cert-lib")
include(":cert-manager")
include(":validator-test-app")
include(":agent-test")
include(":cert-test-app")

include(":common-utils")
project(":common-utils").projectDir = File(testbedRoot, "testbedui-plugins/common-utils")

