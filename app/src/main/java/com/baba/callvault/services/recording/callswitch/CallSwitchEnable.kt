/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

import com.baba.callvault.BuildConfig

/**
 * The enable gate of #393 (the Wi-Fi-call far-side switch; coordinator decision D3-6: the owner's V-checks gate enabling it).
 *
 * How it works:
 *  - `BuildConfig.WIFI_CALL_SWITCH` is set per build type in app/build.gradle.kts: RELEASE and DEBUG builds are both ON unless
 *    built with `-PwifiCallSwitch=false` (owner decision 2026-12-04: it ships ON in the 2.5.2 Telegram build).
 *  - Off means the feature does not exist at run time: the recorder answers REFUSED_DISABLED to every `switchCallSource`, the app sends
 *    none, arms nothing for it and keeps 2.5.1's shipped Samsung route (WifiCallRoute) exactly as it was.
 *  - Only the build property changes it. No setting, no remote switch, and no runtime override can turn it on or off in a
 *    shipped build (the user's "Record Wi-Fi calls with both sides" setting works inside an ON build only).
 */
object CallSwitchEnable {
    /** Pure, so a test can run every case. [buildFlag] is the build's compile-time value. */
    fun isOn(buildFlag: Boolean? = null): Boolean = buildFlag ?: testOverride ?: BuildConfig.WIFI_CALL_SWITCH

    /** A test's own answer; null (the default, and after [com.baba.callvault.testing.SharedStateReset]) means the build's value. Tests never depend on the build type's default. */
    @Volatile private var testOverride: Boolean? = null

    /** Does nothing in a build that is not a debug build (r6): a shipped build can never be switched by it. */
    internal fun overrideForTest(on: Boolean?) { if (BuildConfig.DEBUG) testOverride = on }
}
