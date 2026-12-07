/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import com.baba.callvault.system.health.AppStopHistory.ExitRecord
import com.baba.callvault.system.health.OemKillText.ExitCause

/**
 * Telling the user, on the FIRST kill, that the phone closed CallVault (BabApps #533, design 3.2). Pure: [consider] picks the kills
 * worth telling from the app's own exit records, [decide] says what to show from the saved state.
 *
 * Nothing is told for a kill that cost nothing (an idle eviction of a cached app), for a kill no phone feature is named in (the 3-in-24 h
 * kill card keeps those), or while the master switch is off. When the day cap of returns is spent, the card says so: never a silent stop.
 */
object OemKillNotice {

    /** One kill worth telling: when, which phone feature, and whether it left the app stopped. */
    data class Kill(val atMillis: Long, val cause: ExitCause, val importance: Int?, val leftStopped: Boolean)

    /** What is saved between starts (one private file, see [OemKillStore]). Zero = never. */
    data class State(
        val cardDismissedAt: Long = 0L,
        val screenOpenedAt: Long = 0L,
        val heldSince: Long = 0L,
        val lastNotifiedAt: Long = 0L,
    )

    enum class Variant {
        /** The first kill, or a later one: names the phone's feature. */
        PHONE_CLOSED,

        /** Closed again after the user opened the phone's setting screen from here. */
        CLOSED_AGAIN,

        /** The day cap of returns is spent: CallVault will not bring itself back again today. */
        CAPPED,
    }

    enum class Why { NO_KILL, MASTER_OFF, OLD, DISMISSED, HELD, CARD, HELD_NOW }

    /** [card] null = none. [notify]: post the notification now (the caller writes [State.lastNotifiedAt] only after it was shown). [heldNow]: write heldSince. */
    data class Decision(val card: Variant?, val kill: Kill?, val notify: Boolean, val heldNow: Boolean, val why: Why)

    const val CARD_MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000
    const val NOTIFY_MAX_AGE_MS = 3L * 24 * 60 * 60 * 1000
    const val NOTIFY_SPACING_MS = 7L * 24 * 60 * 60 * 1000
    const val HELD_AFTER_MS = 7L * 24 * 60 * 60 * 1000
    const val DAY_MS = 24L * 60 * 60 * 1000

    /** Same number as `StoppedReturnPolicy.MAX_RETURNS_PER_DAY` (a test holds the two together; this file loads nothing from the recorder's package). */
    const val RETURNS_PER_DAY = 6

    /** The recorder returns this many times in 24 hours; one more kill in the day is the one it will not return from. */
    const val KILLS_PER_DAY_CAPPED = RETURNS_PER_DAY + 1

    /** Two records of one kill (a restart racing it) inside this gap are one kill. */
    private const val MERGE_MS = 5_000L

    /** Importance of a foreground service or better: a kill of a process doing work. */
    private const val ANCHORED_IMPORTANCE = 125

    fun consider(records: List<ExitRecord>, packageName: String): List<Kill> {
        val kills = records.filter { it.processName == packageName }.mapNotNull { record ->
            val cause = OemKillText.classify(record.reason, record.description, record.importance)
            if (!isTold(cause)) return@mapNotNull null
            val leftStopped = record.reason == USER_REQUESTED
            val anchored = record.importance != null && record.importance <= ANCHORED_IMPORTANCE
            if (!anchored && !leftStopped) null else Kill(record.atMillis, cause, record.importance, leftStopped)
        }.sortedBy { it.atMillis }
        val merged = ArrayList<Kill>()
        for (kill in kills) if (merged.isEmpty() || kill.atMillis - merged.last().atMillis > MERGE_MS) merged += kill
        return merged.sortedByDescending { it.atMillis }
    }

    private const val USER_REQUESTED = 10

    /** A cause a phone feature is named in. A memory kill with no phone tag is the kill card's. */
    private fun isTold(cause: ExitCause): Boolean = when (cause) {
        is ExitCause.OemAuto, is ExitCause.OemGesture -> true
        is ExitCause.Memory -> cause.maker != null
        else -> false
    }

    fun decide(kills: List<Kill>, state: State, nowMs: Long, recordingOn: Boolean): Decision {
        if (!recordingOn) return Decision(null, null, false, false, Why.MASTER_OFF)
        val newest = kills.maxByOrNull { it.atMillis }
        if (newest == null) {
            val held = state.screenOpenedAt > 0L && state.heldSince == 0L && nowMs - state.screenOpenedAt >= HELD_AFTER_MS
            return Decision(null, null, false, held, if (held) Why.HELD_NOW else Why.NO_KILL)
        }
        if (nowMs - newest.atMillis > CARD_MAX_AGE_MS) return Decision(null, newest, false, false, Why.OLD)
        // The kill that follows a held spell is news again; one before it is the old story.
        if (state.heldSince > 0L && newest.atMillis <= state.heldSince) return Decision(null, newest, false, false, Why.HELD)
        // Only the FIRST kill after a held spell is told again: once a notification went out after heldSince, later kills are the card's.
        val afterHeld = state.heldSince > 0L && state.lastNotifiedAt < state.heldSince
        val variant = variantOf(kills, newest, state, nowMs)
        val cardUp = newest.atMillis > state.cardDismissedAt
        val fresh = newest.atMillis > state.lastNotifiedAt && nowMs - newest.atMillis <= NOTIFY_MAX_AGE_MS
        val spaced = state.lastNotifiedAt == 0L || nowMs - state.lastNotifiedAt >= NOTIFY_SPACING_MS
        val worthNotice = state.lastNotifiedAt == 0L || afterHeld || variant == Variant.CAPPED
        val notify = fresh && spaced && worthNotice
        return Decision(if (cardUp) variant else null, newest, notify, false, if (cardUp) Why.CARD else Why.DISMISSED)
    }

    private fun variantOf(kills: List<Kill>, newest: Kill, state: State, nowMs: Long): Variant = when {
        kills.count { nowMs - it.atMillis in 0 until DAY_MS } >= KILLS_PER_DAY_CAPPED -> Variant.CAPPED
        state.screenOpenedAt > 0L && newest.atMillis > state.screenOpenedAt -> Variant.CLOSED_AGAIN
        else -> Variant.PHONE_CLOSED
    }
}
