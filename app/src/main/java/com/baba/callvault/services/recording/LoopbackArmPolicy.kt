/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.ModeCapability
import com.baba.callvault.services.recording.callswitch.CallSwitchEnable

/**
 * Whether the recorder's loopback capture policy should be armed (G02-D3 r1.1 §2.4, D3-1). It has to be armed BEFORE a call's audio track exists, so this
 * is asked only where arming already happens (a setting change, a recorder bind, a mode switch), never at call time.
 *
 * Wanted when app calls are on (as before), OR when carrier recording is on, this build has the Wi-Fi-call switch, the phone can do app-call capture (the
 * capability check, not an SDK number) and the user has not opted out ("Record Wi-Fi calls with both sides"). Nothing is recorded by arming: while a
 * Wi-Fi or app call plays, Android copies its voice into a buffer nobody reads.
 */
object LoopbackArmPolicy {
    /** The closed list of reasons, logged as it is. */
    enum class Why { APP_CALLS, WIFI_BOTH_SIDES, GATE_OFF, CARRIER_OFF, UNSUPPORTED, USER_OFF, RECORDING_STOPPED, NOT_CONNECTED, CALL_UP, REPLACED, GONE }

    data class Answer(val wanted: Boolean, val why: Why)

    fun decide(appCalls: Boolean, carrierOn: Boolean, bothSidesOn: Boolean, gateOn: Boolean, capable: Boolean): Answer = when {
        appCalls -> Answer(true, Why.APP_CALLS)
        !gateOn -> Answer(false, Why.GATE_OFF)
        !carrierOn -> Answer(false, Why.CARRIER_OFF)
        !capable -> Answer(false, Why.UNSUPPORTED)
        !bothSidesOn -> Answer(false, Why.USER_OFF)
        else -> Answer(true, Why.WIFI_BOTH_SIDES)
    }

    /** Reads the real settings. A setting that cannot be read counts as off for the Wi-Fi reason only: arming for app calls is what it always was. */
    fun read(context: Context, gateOn: Boolean = CallSwitchEnable.isOn()): Answer {
        val prefs = AppPreferences(context)
        val appCalls = runCatching { prefs.isVoipRecordingEnabled() }.getOrDefault(false)
        val carrierOn = runCatching { prefs.isCarrierRecordingEnabled() }.getOrDefault(false)
        val bothSides = runCatching { prefs.isWifiBothSidesEnabled() }.getOrDefault(false)
        val capable = runCatching { ModeCapability.VOIP_RECORDING.isAvailable(prefs.getPrivilegedMode(), android.os.Build.VERSION.SDK_INT) }.getOrDefault(false)
        return decide(appCalls, carrierOn, bothSides, gateOn, capable)
    }
}
