/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context

/**
 * Written (with commit(), off the main thread) BEFORE the Wi-Fi-join toggle writes `adb_wifi_enabled=0`, and cleared once the
 * switch is back on and the ownership flags are restored (BabApps item 143 review H2).
 *
 * If the process dies between the two writes, Wireless debugging stays off by our hand and "who turned it on" is wrong
 * (a later "we turned it on" could then turn the user's switch off: the #30 regression). A marker that is still there at the
 * next start says exactly that, and [JoinToggleRecovery] says what to do about it.
 */
class JoinToggleMarker(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** True while a toggle is in flight (or was cut short). */
    fun isPending(): Boolean = prefs.getBoolean(KEY_PENDING, false)

    /** Whether the switch was "enabled by us" before the toggle began; put back exactly when the toggle is undone. */
    fun priorEnabledByUs(): Boolean = prefs.getBoolean(KEY_PRIOR_OURS, false)

    /**
     * When the toggle began, wall clock. Chosen over elapsedRealtime because the marker must outlive a reboot (elapsedRealtime
     * restarts at 0 and could not tell a stale marker from a fresh one); a clock that jumped is caught by [JoinToggleRecovery]
     * treating a negative age as stale, and a missing time as stale.
     */
    fun beganAtMs(): Long? = prefs.getLong(KEY_BEGAN_AT, -1L).takeIf { it >= 0L }

    /** When the toggle really began; unlike [beganAtMs] never renewed. Null when absent. */
    fun startedAtMs(): Long? = prefs.getLong(KEY_STARTED_AT, -1L).takeIf { it >= 0L }

    /**
     * True while a toggle of THIS process is plausibly still running its two writes: pending, and begun within
     * [IN_FLIGHT_MS] (about the worst case of the observer's delayed shell read). An OFF seen then is our own, however late.
     * A leftover marker that outlives the window is judged by what is read, so a user's off is never taken for ours for long.
     */
    fun inFlight(nowMs: Long): Boolean {
        if (!isPending()) return false
        val age = startedAtMs()?.let { nowMs - it } ?: return false
        return age in 0..IN_FLIGHT_MS
    }

    /** Time renewed, prior kept: a call or an unreadable switch is keeping the restore from finishing, and the marker must not go stale meanwhile. */
    fun renew(nowMs: Long = System.currentTimeMillis()): Boolean =
        isPending() && prefs.edit().putLong(KEY_BEGAN_AT, nowMs).commit()

    /** The last look could not read the switch, so nothing is known about it; the marker is kept until something can. */
    fun isUnreadable(): Boolean = prefs.getBoolean(KEY_UNREADABLE, false)

    fun markUnreadable(): Boolean = prefs.edit().putBoolean(KEY_UNREADABLE, true).commit()

    /**
     * A change of the switch nobody could attribute, seen by this live process (an unreadable observer change) while a marker
     * is pending and the toggle's own flight is over: the user may have acted. Set whether or not the switch has been found
     * unreadable yet (a change may fall between the end of the flight and the first recovery tick), and always acted on:
     * recovery never switches the switch on after it.
     */
    fun noteChangeSeen(nowMs: Long = System.currentTimeMillis()): Boolean =
        isPending() && !inFlight(nowMs) && prefs.edit().putBoolean(KEY_CHANGE_SEEN, true).commit()

    /** The restoring write is confirmed: the toggle's own action is over, so an off after this is the user's, whatever the lock is doing. */
    fun endFlight(): Boolean = prefs.edit().remove(KEY_STARTED_AT).commit()

    /** An unattributed change seen while this process was alive: always the user's to keep, whether or not the switch had been found unreadable. */
    fun changeSeen(): Boolean = prefs.getBoolean(KEY_CHANGE_SEEN, false)

    /**
     * The watch lapsed (the process died, or the watchers were stopped): changes in the gap were not seen. Kept apart from
     * [noteChangeSeen] because after a process death the first readable look must still put back a toggle cut short; it
     * counts only for a marker that went unreadable ([isUnreadable]).
     */
    fun noteWatchGap(nowMs: Long = System.currentTimeMillis()): Boolean =
        isPending() && !inFlight(nowMs) && prefs.edit().putBoolean(KEY_WATCH_GAP, true).commit()

    fun watchGapSeen(): Boolean = prefs.getBoolean(KEY_WATCH_GAP, false)

    /** What the last recovery look said about the unreadable switch ("UNKNOWN", "NO_INFO"), so the user is asked once per state, not at every tick. */
    fun lastUnreadableState(): String? = prefs.getString(KEY_UNREADABLE_STATE, null)

    fun noteUnreadableState(state: String): Boolean = prefs.edit().putString(KEY_UNREADABLE_STATE, state).commit()

    /** How old the marker is at [nowMs]; null when it carries no time. */
    fun ageMs(nowMs: Long): Long? = beganAtMs()?.let { nowMs - it }

    /** True when the switch must be treated as the USER's: a toggle is pending and the switch was not ours before it. */
    fun treatsSwitchAsUsers(): Boolean = treatsAsUsers(isPending(), priorEnabledByUs()) || prefs.getBoolean(KEY_HOLD_AS_USERS, false)

    /**
     * A stale marker whose prior was not ours is resolved without writing, but nobody knows who owns the switch now: it is
     * kept as the user's (commit(), so a kill cannot lose it) until the switch observer sees a real change ([releaseHold]).
     * Otherwise the next enable could claim the user's switch and a later release turn it off (#30).
     */
    fun holdAsUsers(): Boolean = prefs.edit().putBoolean(KEY_HOLD_AS_USERS, true).commit()

    /**
     * A real change of the switch (not ours) settles who owns it. One durable edit with no read first: a read-then-remove
     * could drop a hold set in between ([holdAsUsers]), and losing a hold is the unsafe direction. Off the main thread (the
     * switch observer's own thread): commit() blocks.
     */
    fun releaseHold() {
        prefs.edit().remove(KEY_HOLD_AS_USERS).commit()
    }

    /**
     * Durable before the first write. False when it could not be persisted: the toggle must not start then.
     * A marker that is still pending keeps ITS prior (the switch was already off by our hand, so "ours" now says nothing
     * about who turned it on); only the time is renewed.
     */
    fun begin(
        priorEnabledByUs: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        trustKey: String? = null,
        restoreTo: Int = 1,
    ): Boolean {
        val prior = priorToStore(isPending(), priorEnabledByUs(), priorEnabledByUs)
        val e = prefs.edit().putBoolean(KEY_PENDING, true).putBoolean(KEY_PRIOR_OURS, prior).putLong(KEY_BEGAN_AT, nowMs)
            .putLong(KEY_STARTED_AT, nowMs).remove(KEY_UNREADABLE).remove(KEY_CHANGE_SEEN).remove(KEY_WATCH_GAP).remove(KEY_UNREADABLE_STATE)
            .putInt(KEY_RESTORE_TO, if (restoreTo == 0) 0 else 1).remove(KEY_WAIT_SINCE).remove(KEY_WAIT_BOOT).remove(KEY_ZERO_FAIL_SAID)
        if (trustKey != null) e.putString(KEY_TRUST, trustKey) else e.remove(KEY_TRUST)
        return e.commit()
    }

    /**
     * BabApps #554: the network (wire form "bssid/hexname", on-device only, never logged) a toggle meant to trust. A recovery on
     * the same network allows it BEFORE the restoring write, so the restore that crashed is not one more restore it cannot survive.
     */
    fun trustKey(): String? = prefs.getString(KEY_TRUST, null)

    /** BabApps #554: what the recovery puts the switch back to: 1 for the 143 toggle, 0 for the R5r sync (approve, 1, then 0). */
    fun restoreTo(): Int = prefs.getInt(KEY_RESTORE_TO, 1)

    /**
     * BabApps #554: a recovery whose recorder did not answer started waiting at this elapsed time, in this boot (ticks, not a
     * blocking wait). Always read with its boot count: an elapsed stamp of another boot is meaningless (M-2).
     */
    fun recoveryWait(): Pair<Long, Int>? {
        val at = prefs.getLong(KEY_WAIT_SINCE, -1L).takeIf { it >= 0L } ?: return null
        return at to prefs.getInt(KEY_WAIT_BOOT, Int.MIN_VALUE)
    }

    fun noteRecoveryWait(elapsedMs: Long, boot: Int): Boolean = prefs.edit().putLong(KEY_WAIT_SINCE, elapsedMs).putInt(KEY_WAIT_BOOT, boot).commit()

    /** BabApps #554 sf L4: the recovery's failed 0 is said once per marker, not at every tick. */
    fun zeroFailSaid(): Boolean = prefs.getBoolean(KEY_ZERO_FAIL_SAID, false)

    fun noteZeroFailSaid(): Boolean = prefs.edit().putBoolean(KEY_ZERO_FAIL_SAID, true).commit()

    fun clear(): Boolean = prefs.edit().remove(KEY_PENDING).remove(KEY_PRIOR_OURS).remove(KEY_BEGAN_AT)
        .remove(KEY_STARTED_AT).remove(KEY_UNREADABLE).remove(KEY_CHANGE_SEEN).remove(KEY_WATCH_GAP).remove(KEY_UNREADABLE_STATE)
        .remove(KEY_TRUST).remove(KEY_RESTORE_TO).remove(KEY_WAIT_SINCE).remove(KEY_WAIT_BOOT).remove(KEY_ZERO_FAIL_SAID).commit()

    companion object {
        fun treatsAsUsers(pending: Boolean, priorEnabledByUs: Boolean): Boolean = pending && !priorEnabledByUs

        fun priorToStore(alreadyPending: Boolean, storedPrior: Boolean, currentOurs: Boolean): Boolean =
            if (alreadyPending) storedPrior else currentOurs

        /** About the worst case of the observer's delayed shell read (three tries, 3 s reads, 2 s queue, 0.7 s pauses), rounded up. */
        const val IN_FLIGHT_MS = 20_000L

        private const val KEY_STARTED_AT = "started_at_ms"
        private const val KEY_UNREADABLE = "unreadable"
        private const val KEY_CHANGE_SEEN = "change_seen"
        private const val KEY_WATCH_GAP = "watch_gap"
        private const val KEY_UNREADABLE_STATE = "unreadable_state"
        private const val KEY_HOLD_AS_USERS = "hold_as_users"
        private const val KEY_BEGAN_AT = "began_at_ms"
        private const val FILE = "cv_join_toggle"
        private const val KEY_PENDING = "pending"
        private const val KEY_PRIOR_OURS = "prior_enabled_by_us"
        private const val KEY_TRUST = "trust_key"
        private const val KEY_RESTORE_TO = "restore_to"
        private const val KEY_WAIT_SINCE = "recovery_wait_elapsed"
        private const val KEY_WAIT_BOOT = "recovery_wait_boot"
        private const val KEY_ZERO_FAIL_SAID = "recovery_zero_fail_said"
    }
}

/** What to do about a [JoinToggleMarker] found at a keep-alive tick, at start-up or after a failed 1-write. Pure. */
object JoinToggleRecovery {
    /** A marker older than this is not evidence about the switch now: anything could have happened since. */
    const val MAX_FRESH_MS = 5 * 60_000L

    enum class Action {
        /** No toggle was in flight. */
        NOTHING,

        /** A fresh marker that cannot be acted on right now (another mode): look again at the next tick. */
        WAIT,

        /** It was cut short a moment ago with the switch still off, and the user has not turned it off since: write it back on, restore ownership. */
        SWITCH_ON_AND_RESTORE,

        /** Stale, or the switch is not off, or the user turned it off meanwhile: only restore ownership and clear the marker; the switch is left as the user has it. */
        RESTORE_ONLY,
    }

    /** [wdRaw] is the raw `adb_wifi_enabled` read (0 off, 1 on, null unreadable); [ageMs] the marker's age, null when unknown. */
    fun decide(
        markerPending: Boolean,
        wdRaw: Int?,
        userTurnedOff: Boolean,
        ageMs: Long? = 0L,
        adbMode: Boolean = true,
    ): Action {
        if (!markerPending) return Action.NOTHING
        val isFresh = ageMs != null && ageMs in 0..MAX_FRESH_MS
        return when {
            !isFresh -> Action.RESTORE_ONLY
            userTurnedOff -> Action.RESTORE_ONLY
            !adbMode -> Action.WAIT
            wdRaw == 0 -> Action.SWITCH_ON_AND_RESTORE
            else -> Action.RESTORE_ONLY
        }
    }
}
