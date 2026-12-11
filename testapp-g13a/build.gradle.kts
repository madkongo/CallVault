/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

// G13-A (BabApps #443, W3-G13 §8.1 PIN-3, PIN-3b, PIN-7 and run A1): a DEBUG-ONLY test app for the coordinator's emulator
// runs. Never shipped: the module is only part of the build with -PwithG13aTestApp=true (settings.gradle.kts), so the gate
// and every release build never see it. No CallVault code or dependency: it is "another app" in every sense.
// How to build, install and run it: tools/device-checks/g13a/README.md.
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.baba.callvault.testapp.g13a"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.baba.callvault.testapp.g13a"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "1-test"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // Not a product: never part of any lint gate.
        checkReleaseBuilds = false
        abortOnError = false
    }
}

// Debug only: there is no release variant to build, sign or publish by mistake.
androidComponents {
    beforeVariants { variant -> if (variant.buildType == "release") variant.enable = false }
}
