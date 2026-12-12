/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "CallVault"
include(":app")
// Compile-only stubs of hidden framework types (the call watch, design 2026-12-10 §5.3).
include(":hiddenstubs")
// G03-A (BabApps #433): the debug-only test app for the emulator identity runs. Only with -PwithCallSim=true, so the gate
// and every release build never see it: ./gradlew -PwithCallSim=true :testapp-callsim:assembleFullDebug :testapp-callsim:assembleModeonlyDebug
if (providers.gradleProperty("withCallSim").orNull == "true") include(":testapp-callsim")
// G13-A (BabApps #443): the debug-only test app for PIN-3/PIN-3b/PIN-7; never part of the gate or a release.
if (providers.gradleProperty("withG13aTestApp").orNull == "true") include(":testapp-g13a")
