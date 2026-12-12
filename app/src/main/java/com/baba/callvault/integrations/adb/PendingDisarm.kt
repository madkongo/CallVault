/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.utils.DurablePrefs

/**
 * Whether a disarm of the off-Wi-Fi listener that had to wait for a call is now due (audit #15, UI-2).
 *
 * Closing the listener restarts adbd and would end the call being recorded (C35), so switching the setting off during
 * a call leaves the port open. It is closed here once the call is over, and only if no call is up then.
 */
object PendingDisarmPolicy {
    /** Closing restarts adbd, which drops the recorder; right after a call it could cost the next one, so wait this long unless the screen is off. */
    const val QUIET_AFTER_CALL_MS = 120_000L

    enum class Action {
        /** Nothing pending, or a call is still up: look again later. */
        NONE,

        /** Close the listener now. */
        DISARM,

        /** Forget the request without touching adbd: the opt-in is on again, or the listener is already closed. */
        DROP,
    }

    fun decide(
        pending: Boolean, callUp: Boolean, optInOn: Boolean, listenerOpen: Boolean,
        screenOff: Boolean = true, msSinceCallEnded: Long? = null, // null = unknown, counted as "just now"
        generationChanged: Boolean = false,
    ): Action = when {
        !pending -> Action.NONE
        // Switched on again meanwhile: the listener is wanted, and enabling cleared the request anyway.
        optInOn -> Action.DROP
        // A reboot or another path closed it: restarting adbd for nothing would stop a Shizuku server (C35).
        !listenerOpen -> Action.DROP
        // G04-D (§5): the recorder mode was switched after the close was asked for. It was asked in another mode, and `usb:` would
        // restart adbd under a Shizuku server, so it is forgotten, never run (even when no call is up and the screen is off).
        generationChanged -> Action.DROP
        callUp -> Action.NONE
        // Closing restarts adbd and drops the recorder: not in the seconds after a call with the screen on, when the next one may be starting.
        !screenOff && (msSinceCallEnded ?: 0L) < QUIET_AFTER_CALL_MS -> Action.NONE
        else -> Action.DISARM
    }
}

/** The pending-disarm request, kept across an app restart (written with commit(): it must survive a process kill; call off the main thread) (a file of its own, so it is not an exported setting). */
@DurablePrefs(offMain = "class contract (see the doc above): every caller runs off the main thread")
class PendingDisarmStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    val isPending: Boolean get() = prefs.getBoolean(KEY, false)

    /** Wall-clock time (not elapsed realtime: it must survive a restart) the last call ended; null when never recorded. */
    val callEndedAtWallMs: Long? get() = if (prefs.contains(CALL_ENDED_KEY)) prefs.getLong(CALL_ENDED_KEY, 0L) else null

    fun recordCallEnded(wallMs: Long) { prefs.edit().putLong(CALL_ENDED_KEY, wallMs).commit() }

    /** The call-end time becomes unknown again: the next built-in look records "now" and waits the full quiet period. */
    fun forgetCallEnded() { prefs.edit().remove(CALL_ENDED_KEY).commit() }

    /** The mode-switch count the close was asked under ([TransportGenerationStore]); null for a request written before it existed. */
    val generationAtSet: Long? get() = if (prefs.contains(GENERATION_KEY)) prefs.getLong(GENERATION_KEY, 0L) else null

    /** True only when the request carries a generation and the mode was switched since. A request without one is not judged. */
    fun isFromOlderGeneration(current: Long): Boolean = generationAtSet?.let { it != current } ?: false

    /**
     * Asked now. The generation it was asked under ([TransportGenerationStore]) is committed FIRST and the mark second, so a kill
     * between the two leaves a harmless generation with no request, never a request that carries no generation.
     */
    fun set() {
        prefs.edit().putLong(GENERATION_KEY, TransportGenerationStore(appContext).current()).commit()
        prefs.edit().putBoolean(KEY, true).commit()
    }

    fun clear() { prefs.edit().remove(KEY).remove(GENERATION_KEY).commit() }

    private companion object {
        const val FILE = "cv_pending_disarm"
        const val KEY = "pending"
        const val CALL_ENDED_KEY = "call_ended_at_wall_ms"
        const val GENERATION_KEY = "generation_at_set"
    }
}
