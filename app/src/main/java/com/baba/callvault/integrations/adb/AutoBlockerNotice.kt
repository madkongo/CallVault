/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.health.SilentFailureNotifier

/** What the Auto Blocker notification says, and what [AutoBlockerNotice] last told the user. */
enum class AutoBlockerTold { NONE, CONFIRMED, INFERRED }

/**
 * Says once per state that Samsung Auto Blocker is stopping the recorder, and takes it down when it clears (BabApps #418).
 * Blocking (a commit): off the main thread. The shared "Calls are not being recorded" alert and the Home card carry the same
 * words; this one adds the button that opens Samsung's Auto Blocker screen.
 */
object AutoBlockerNotice {
    private const val KEY_TOLD = "told_state"
    private val lock = Any()

    fun evaluate(context: Context): AutoBlockerTold {
        val app = context.applicationContext
        val verdict = AutoBlocker.verdict(app)
        val now = when (verdict) {
            AutoBlockerVerdict.CONFIRMED -> AutoBlockerTold.CONFIRMED
            AutoBlockerVerdict.INFERRED -> AutoBlockerTold.INFERRED
            else -> AutoBlockerTold.NONE
        }
        synchronized(lock) {
            val prefs = AutoBlockerStore.prefs(app)
            val told = runCatching { AutoBlockerTold.valueOf(prefs.getString(KEY_TOLD, null) ?: "NONE") }.getOrDefault(AutoBlockerTold.NONE)
            if (now == AutoBlockerTold.NONE) {
                // Down with no word either way (an inferred hold that ran out) is not "cleared": the notice stays until the key
                // says off or a recorder answers, so it does not flicker with every retest.
                val cleared = verdict == AutoBlockerVerdict.NOT_BLOCKING || RecorderConnection.isConnected
                if (told != AutoBlockerTold.NONE && cleared) {
                    SilentFailureNotifier.clearAutoBlocker(app)
                    prefs.edit().remove(KEY_TOLD).commit()
                    runCatching { TransportTimeline.event(app, "Auto Blocker notice cleared (${verdict.text}; recorder ${if (RecorderConnection.isConnected) "up" else "down"})") }
                    return AutoBlockerTold.NONE
                }
                return if (told != AutoBlockerTold.NONE) told else AutoBlockerTold.NONE
            }
            if (told == now) return now
            val posted = SilentFailureNotifier.warnAutoBlocker(app, inferred = now == AutoBlockerTold.INFERRED)
            if (posted) prefs.edit().putString(KEY_TOLD, now.name).commit()
            runCatching {
                TransportTimeline.event(app, if (posted) "Auto Blocker notice shown ($now): ${verdict.text}" else "Auto Blocker notice ($now) could not be shown (notifications are not allowed); will try again")
            }
            return now
        }
    }
}
