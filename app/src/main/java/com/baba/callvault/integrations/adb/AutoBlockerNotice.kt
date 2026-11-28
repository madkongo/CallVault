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
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines

/** What the Auto Blocker notification says, and what [AutoBlockerNotice] last told the user. */
/** What the 4740 notice says now. [ARMED]: told BEFORE the block lands (design W1-G04 §2.3), naming "Turn on automatically". */
enum class AutoBlockerTold { NONE, CONFIRMED, INFERRED, ARMED }

/**
 * Says once per state that Samsung Auto Blocker is stopping the recorder, and takes it down when it clears (BabApps #418).
 * Blocking (a commit): off the main thread. The shared "Calls are not being recorded" alert and the Home card carry the same
 * words; this one adds the button that opens Samsung's Auto Blocker screen.
 */
object AutoBlockerNotice {
    private const val KEY_TOLD = "told_state"
    private val lock = Any()

    /** True while the readiness notice says "allow wireless debugging on this network" (checked on the worker thread). */
    internal var promptActive: (Context) -> Boolean = {
        com.baba.callvault.services.recording.ReadinessNoticeText.current(it, ready = false) ==
            com.baba.callvault.services.recording.ReadinessNotice.WIFI_UP_ALLOW_PROMPT
    }

    fun evaluate(context: Context): AutoBlockerTold {
        val app = context.applicationContext
        val verdict = AutoBlocker.verdict(app)
        var now = when (verdict) {
            AutoBlockerVerdict.CONFIRMED -> AutoBlockerTold.CONFIRMED
            AutoBlockerVerdict.PAIRED_OFF, AutoBlockerVerdict.INFERRED -> AutoBlockerTold.INFERRED
            // Prevention (§2.3): armed while the recorder still lives, so the user can turn it off before it strikes.
            AutoBlockerVerdict.ARMED_WARN -> AutoBlockerTold.ARMED
            else -> AutoBlockerTold.NONE
        }
        // The network prompt's own notice says what to do and wins over a guess: both leave adbd stopped (BabApps #418, round 2).
        if (verdict == AutoBlockerVerdict.INFERRED && runCatching { promptActive(app) }.getOrDefault(false)) {
            runCatching { TransportTimeline.event(app, SafeLine.of(AdbLines.AB_NOTICE_GUESS_NOT_SHOWN)) }
            now = AutoBlockerTold.NONE
        }
        synchronized(lock) {
            val prefs = AutoBlockerStore.prefs(app)
            val told = runCatching { AutoBlockerTold.valueOf(prefs.getString(KEY_TOLD, null) ?: "NONE") }.getOrDefault(AutoBlockerTold.NONE)
            if (now == AutoBlockerTold.NONE) {
                // Down with no word either way (an inferred hold that ran out) is not "cleared": the notice stays until the key
                // says off or a recorder answers, so it does not flicker with every retest.
                val cleared = verdict == AutoBlockerVerdict.NOT_BLOCKING || RecorderConnection.isConnected ||
                    (verdict == AutoBlockerVerdict.INFERRED && now == AutoBlockerTold.NONE) // dropped for the prompt
                if (told != AutoBlockerTold.NONE && cleared) {
                    SilentFailureNotifier.clearAutoBlocker(app)
                    prefs.edit().remove(KEY_TOLD).commit()
                    runCatching { TransportTimeline.event(app, SafeLine.of(AdbLines.AB_NOTICE_CLEARED, AdbWords.verdict(verdict), AdbWords.upDown(RecorderConnection.isConnected))) }
                    return AutoBlockerTold.NONE
                }
                return if (told != AutoBlockerTold.NONE) told else AutoBlockerTold.NONE
            }
            if (told == now) return now
            val posted = if (now == AutoBlockerTold.ARMED) SilentFailureNotifier.warnAutoBlockerArmed(app)
            else SilentFailureNotifier.warnAutoBlocker(app, inferred = now == AutoBlockerTold.INFERRED)
            if (posted) prefs.edit().putString(KEY_TOLD, now.name).commit()
            runCatching {
                TransportTimeline.event(
                    app,
                    if (posted) SafeLine.of(AdbLines.AB_NOTICE_SHOWN, Arg.code(now), AdbWords.verdict(verdict))
                    else SafeLine.of(AdbLines.AB_NOTICE_NOT_SHOWN, Arg.code(now)),
                )
            }
            return now
        }
    }
}
