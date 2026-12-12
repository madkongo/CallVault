/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.WifiState
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines

/**
 * #116 (a), design W1-G04 §5: an in-app update installed OFF Wi-Fi in built-in mode replaces the app and ends its recorder, and
 * nothing can start it again without Wi-Fi (no armed off-Wi-Fi listener to dial), so calls are lost until the phone is on Wi-Fi.
 * The install is held then, once per release; the user's second tap installs anyway (the user can always override).
 *
 * Prevention, not a repair after the damage: the update is already downloaded and verified, so the install is one tap away once
 * Wi-Fi is back. Only a positive "no Wi-Fi" holds; an unreadable state never does (it is no evidence), and Shizuku mode is not asked:
 * that recorder's host is Shizuku's, not ours (G05-C).
 */
object OffWifiUpdateHold {

    enum class Verdict { INSTALL, HOLD, INSTALL_OVERRIDDEN }

    /** The pure rule. [toldForThisRelease]: the user already got the hold notice for this very release and tapped again. */
    fun decide(builtInMode: Boolean, wifi: WifiState, loopbackArmed: Boolean, toldForThisRelease: Boolean): Verdict = when {
        !builtInMode || wifi != WifiState.NOT_CONNECTED || loopbackArmed -> Verdict.INSTALL
        toldForThisRelease -> Verdict.INSTALL_OVERRIDDEN
        else -> Verdict.HOLD
    }

    /** Reads the live state (worker thread: the armed check probes a loopback port) and says it in the always-on timeline. */
    fun evaluate(context: Context, tag: String): Verdict {
        val store = OffWifiUpdateHoldStore(context)
        val builtIn = !AppPreferences(context).getPrivilegedMode().needsShizuku
        val wifi = WifiState.of(context)
        // Not asked at all when the answer cannot be HOLD: the armed probe is a socket look.
        val armed = builtIn && wifi == WifiState.NOT_CONNECTED && AdbShell.isLoopbackArmed(context)
        val verdict = decide(builtIn, wifi, armed, store.toldFor(tag))
        when (verdict) {
            Verdict.HOLD -> {
                store.markTold(tag)
                runCatching { TransportTimeline.event(context, SafeLine.of(AdbLines.UPD_HELD_OFF_WIFI)) }
            }
            Verdict.INSTALL_OVERRIDDEN -> runCatching { TransportTimeline.event(context, SafeLine.of(AdbLines.UPD_HOLD_OVERRIDDEN)) }
            Verdict.INSTALL -> Unit
        }
        return verdict
    }
}

/** The release the hold notice was shown for (a file of its own). Written after the notice's decision, with commit(), off the main thread. */
class OffWifiUpdateHoldStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun toldFor(tag: String): Boolean = prefs.getString(KEY, null) == tag

    fun markTold(tag: String) { prefs.edit().putString(KEY, tag).commit() }

    fun clear() { prefs.edit().remove(KEY).commit() }

    private companion object {
        const val FILE = "cv_update_off_wifi_hold"
        const val KEY = "told_tag"
    }
}
