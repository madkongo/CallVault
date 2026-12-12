/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

// G03-A (BabApps #433, #450): a DEBUG-ONLY test app that plays a VoIP call app on an emulator, for the coordinator's E0
// run. Never shipped: the module is only part of the build with -PwithCallSim=true (settings.gradle.kts), so the gate
// (checkTranslations lintDebug testDebugUnitTest assembleDebug) and every release build never see it.
//
// Two flavors = two apps with two uids, so #450 can be reproduced: "full" holds the mode, a VOICE_COMMUNICATION capture,
// a call-voice player and a self-managed Telecom call (Devyce's role); "modeonly" holds MODE_IN_COMMUNICATION only
// (Teams' role in #450). Which parts run is also selectable per start (see CallSimActivity).
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.baba.callvault.testapp.callsim"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.baba.callvault.testapp.callsim"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "1-test"
    }

    flavorDimensions += "role"
    productFlavors {
        create("full") { dimension = "role" }
        create("modeonly") {
            dimension = "role"
            applicationIdSuffix = ".modeonly"
        }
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
