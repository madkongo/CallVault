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

    /** One kill worth telling: when, which phone feature, and whether it left the app stopped. [reason] is the exit record's REASON_* (0 = not known), for the log. */
    data class Kill(val atMillis: Long, val cause: ExitCause, val importance: Int?, val forceStopRecord: Boolean, val reason: Int = 0)

    /** What is saved between starts (one private file, see [OemKillStore]). Zero = never. */
    data class State(
        val cardDismissedAt: Long = 0L,
        val screenOpenedAt: Long = 0L,
        val heldSince: Long = 0L,
        val lastNotifiedAt: Long = 0L,
    )

    enum class Variant {
        /** The recorder says it returned the app after this kill: names the phone's feature and says CallVault brought itself back. */
        PHONE_CLOSED,

        /** The recorder did not say it returned the app (no answer, or no return after this kill): the kill is told, with no claim about a return. */
        CLOSED_UNCONFIRMED,

        /** Closed again after the user opened the phone's setting screen from here. */
        CLOSED_AGAIN,

        /** The recorder says its day cap of returns is spent: CallVault will not bring itself back again today. */
        CAPPED,
    }

    /** [BEFORE_INSTALL]: every kill seen is from before the current install or update (BabApps #558), so it is not this version's news. */
    enum class Why { NO_KILL, MASTER_OFF, OLD, DISMISSED, HELD, CARD, HELD_NOW, BEFORE_INSTALL }

    /** [card] null = none. [notify]: post the notification now (the caller writes [State.lastNotifiedAt] only after it was shown). [heldNow]: write heldSince. */
    data class Decision(val card: Variant?, val kill: Kill?, val notify: Boolean, val heldNow: Boolean, val why: Why)

    const val CARD_MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000
    const val NOTIFY_MAX_AGE_MS = 3L * 24 * 60 * 60 * 1000
    const val NOTIFY_SPACING_MS = 7L * 24 * 60 * 60 * 1000
    const val HELD_AFTER_MS = 7L * 24 * 60 * 60 * 1000
    const val DAY_MS = 24L * 60 * 60 * 1000

    /** A return counts as this kill's when it came within this long after it (the recorder waits about 30 s, longer after a bounce). */
    const val RETURN_MATCH_MS = 10L * 60 * 1000

    /** Two records of one kill (a restart racing it) inside this gap are one kill. */
    private const val MERGE_MS = 5_000L

    /** Importance of a foreground service or better: a kill of a process doing work. */
    private const val ANCHORED_IMPORTANCE = 125

    fun consider(records: List<ExitRecord>, packageName: String): List<Kill> {
        val kills = records.filter { it.processName == packageName }.mapNotNull { record ->
            val cause = OemKillText.classify(record.reason, record.description, record.importance)
            if (!isTold(cause)) return@mapNotNull null
            // A record of reason USER_REQUESTED (a force stop); SmartClean's own kill is reason OTHER yet may also leave the app stopped, which the exit record alone cannot say.
            val forceStopRecord = record.reason == USER_REQUESTED
            val anchored = record.importance != null && record.importance <= ANCHORED_IMPORTANCE
            if (!anchored && !forceStopRecord) null else Kill(record.atMillis, cause, record.importance, forceStopRecord, record.reason)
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

    /** The kills at or after the current install or update ([installedAtMs], `PackageInfo.lastUpdateTime`); 0 (unknown) keeps them all. */
    fun sinceInstall(kills: List<Kill>, installedAtMs: Long): List<Kill> =
        if (installedAtMs <= 0L) kills else kills.filter { it.atMillis >= installedAtMs }

    /**
     * [installedAtMs] anchors the history at the current install or update (BabApps #558): a kill from before it never makes a card or a
     * notification; it is still handed back as [Decision.kill] with [Why.BEFORE_INSTALL], so the log can name what was left out.
     */
    fun decide(kills: List<Kill>, state: State, nowMs: Long, recordingOn: Boolean, fact: OemReturnFact.Fact? = null, installedAtMs: Long = 0L): Decision {
        if (!recordingOn) return Decision(null, null, false, false, Why.MASTER_OFF)
        val newest = sinceInstall(kills, installedAtMs).maxByOrNull { it.atMillis }
        if (newest == null) {
            val held = state.screenOpenedAt > 0L && state.heldSince == 0L && nowMs - state.screenOpenedAt >= HELD_AFTER_MS
            val old = kills.maxByOrNull { it.atMillis }
            val why = when {
                held -> Why.HELD_NOW
                old != null -> Why.BEFORE_INSTALL
                else -> Why.NO_KILL
            }
            return Decision(null, old, false, held, why)
        }
        if (nowMs - newest.atMillis > CARD_MAX_AGE_MS) return Decision(null, newest, false, false, Why.OLD)
        // The kill that follows a held spell is news again; one before it is the old story.
        if (state.heldSince > 0L && newest.atMillis <= state.heldSince) return Decision(null, newest, false, false, Why.HELD)
        // Only the FIRST kill after a held spell is told again: once a notification went out after heldSince, later kills are the card's.
        val afterHeld = state.heldSince > 0L && state.lastNotifiedAt < state.heldSince
        val variant = variantOf(newest, state, nowMs, fact)
        val cardUp = newest.atMillis > state.cardDismissedAt
        val fresh = newest.atMillis > state.lastNotifiedAt && nowMs - newest.atMillis <= NOTIFY_MAX_AGE_MS
        val spaced = state.lastNotifiedAt == 0L || nowMs - state.lastNotifiedAt >= NOTIFY_SPACING_MS
        val worthNotice = state.lastNotifiedAt == 0L || afterHeld || variant == Variant.CAPPED
        val notify = fresh && spaced && worthNotice
        return Decision(if (cardUp) variant else null, newest, notify, false, if (cardUp) Why.CARD else Why.DISMISSED)
    }

    /** Capped and "brought itself back" come from the recorder's own numbers ([fact]), never from the app's count of exit records (GP-M2). */
    private fun variantOf(newest: Kill, state: State, nowMs: Long, fact: OemReturnFact.Fact?): Variant = when {
        fact?.capped == true -> Variant.CAPPED
        state.screenOpenedAt > 0L && newest.atMillis > state.screenOpenedAt -> Variant.CLOSED_AGAIN
        returnedAfter(newest, fact, nowMs) -> Variant.PHONE_CLOSED
        else -> Variant.CLOSED_UNCONFIRMED
    }

    /** The number the capped text prints: the recorder's returns plus the kill it would not return from; the app's own count only when there is no fact. */
    fun cappedCount(fact: OemReturnFact.Fact?, appCount: Int): Int = fact?.let { it.returns24 + 1 } ?: appCount

    /** True only when the recorder reports a return that came after [kill] and within [RETURN_MATCH_MS] of it. */
    fun returnedAfter(kill: Kill, fact: OemReturnFact.Fact?, nowMs: Long): Boolean {
        val age = fact?.lastReturnAgeS ?: return false
        val returnedAt = nowMs - age * 1000
        return returnedAt >= kill.atMillis && returnedAt - kill.atMillis <= RETURN_MATCH_MS
    }
}
