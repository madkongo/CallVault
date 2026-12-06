/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines as V

/**
 * The safety guard of an app call (BabApps #522, design §5): the user being heard on the call always wins over our recording.
 *
 * What counts as "the call app's capture silenced": the CURRENT call app's own captures ([uid] known, never another app's), counting only
 * captures that are not paused (`active != false`), and only when every one of them is silenced. A background capture silenced by Android's
 * app-op (WhatsApp's paused mic during a Telegram call, Motorola edge 70 fusion, AudioFlinger `no 10443 6846/ 10417 ... 48000 1 ... n`) is
 * never the call app, and a paused extra capture of the call app beside its live one does not count either.
 */
internal object CallAppCaptures {
    /** The captures that make up "the call app captures": its uid, not paused. */
    fun of(caps: List<VoipCallCandidates.RawCap>, uid: Int): List<VoipCallCandidates.RawCap> =
        if (uid < 0) emptyList() else caps.filter { it.uid == uid && it.active != false }

    /** True: the call app captures and all of its captures are silenced. False: one is not. Null: no uid, or it does not capture. */
    fun silenced(caps: List<VoipCallCandidates.RawCap>, uid: Int): Boolean? {
        val mine = of(caps, uid)
        if (mine.isEmpty()) return null
        if (mine.any { it.silenced == null }) return if (mine.any { it.silenced == false }) false else null
        return mine.all { it.silenced == true }
    }
}

/**
 * The guard's state: acts on the FIRST reading that shows the call app silenced while the user is not muted (no second confirmation: the
 * two-read wait of rc2 let the call stay cut), gives up when the re-opened capture silences it again, and never acts again after that.
 */
internal class CallAppGuard {
    enum class Step { NOTHING, ACT, GIVE_UP }
    private enum class Phase { NORMAL, REOPENED, GAVE_UP }

    @Volatile private var phase = Phase.NORMAL
    val isGivenUp: Boolean get() = phase == Phase.GAVE_UP

    /** [userMuted] null (unreadable) is treated as not muted: acting costs a short gap in our near side, not acting can leave the user cut. */
    @Synchronized
    fun onReading(callAppSilenced: Boolean?, userMuted: Boolean?): Step {
        if (phase == Phase.GAVE_UP) return Step.NOTHING
        if (callAppSilenced == true && userMuted != true) {
            if (phase == Phase.REOPENED) { phase = Phase.GAVE_UP; return Step.GIVE_UP }
            return Step.ACT
        }
        if (callAppSilenced == false && phase == Phase.REOPENED) phase = Phase.NORMAL
        return Step.NOTHING
    }

    /** The ACT sequence ended with our near capture open again: the next silenced reading means it did not help. */
    @Synchronized fun reopened() { if (phase != Phase.GAVE_UP) phase = Phase.REOPENED }

    @Synchronized fun gaveUp() { phase = Phase.GAVE_UP }
}

/**
 * Reads the call app's captures from the audio service (in-process, bounded; no fork), logs what changed and runs the guard. Called from the
 * near feeder; not thread-safe. A reading is due [PERIOD_MS] after the last one, or [SOON_MS] after a capture start or a list change ([soon]), so the
 * check that follows every re-take can never be skipped by a budget: it has none.
 */
internal class NearGuard(
    private val guard: CallAppGuard,
    private val readCaps: () -> List<VoipCallCandidates.RawCap>?,
    private val callUid: () -> Int,
    private val userMuted: () -> Boolean?,
    private val actions: Actions,
    private val log: (SafeLine) -> Unit,
) {
    interface Actions {
        /** Releases our near capture at once. */
        fun releaseNear()

        /** Puts the list back (one attempt); true when ON is confirmed by the read-back. */
        fun reassert(): Boolean

        /** Opens our near capture again; true when it started. */
        fun reopen(): Boolean

        /** Stops re-taking for this call and fails the recording, saying why ([uid] is the call app). */
        fun giveUp(uid: Int)
    }

    private var nextAtMs = Long.MIN_VALUE
    private var seen: Map<Int, String> = emptyMap()
    private var lastNear: Boolean? = null
    private var lines = 0

    /** A capture start or a list change just happened: read again soon. */
    fun soon(nowMs: Long) {
        val at = nowMs + SOON_MS
        if (nextAtMs == Long.MIN_VALUE || at < nextAtMs) nextAtMs = at
    }

    fun due(nowMs: Long): Boolean = nextAtMs == Long.MIN_VALUE || nowMs >= nextAtMs

    /** Runs one reading if due. [nearSilenced]: Android's flag on our own near record, asked only when a reading is due and logged when it changes. Returns true when the guard acted. */
    fun tick(nowMs: Long, nearSilenced: () -> Boolean?): Boolean {
        if (!due(nowMs) || guard.isGivenUp) return false
        nextAtMs = nowMs + PERIOD_MS
        val near = runCatching(nearSilenced).getOrNull()
        if (near != lastNear) { lastNear = near; note(SafeLine.of(V.RT_A11Y_NEAR, Arg.flag(near == true))) }
        val caps = readCaps() ?: return false // unreadable is unknown: nothing changes
        val uid = callUid()
        noteCallApp(CallAppCaptures.of(caps, uid))
        return when (guard.onReading(CallAppCaptures.silenced(caps, uid), runCatching(userMuted).getOrNull())) {
            CallAppGuard.Step.NOTHING -> false
            CallAppGuard.Step.GIVE_UP -> { release(A11yWord.GUARD_RELEASED_NEAR, uid); actions.giveUp(uid); true }
            CallAppGuard.Step.ACT -> { act(uid, nowMs); true }
        }
    }

    private fun act(uid: Int, nowMs: Long) {
        release(A11yWord.GUARD_RELEASED_NEAR, uid)
        val on = runCatching { actions.reassert() }.getOrDefault(false)
        if (on && runCatching { actions.reopen() }.getOrDefault(false)) {
            guard.reopened()
            soon(nowMs)
            log(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.GUARD_REOPENED), Arg.uid(uid)))
        } else {
            guard.gaveUp()
            actions.giveUp(uid)
        }
    }

    private fun release(word: A11yWord, uid: Int) {
        runCatching { actions.releaseNear() }
        log(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(word), Arg.uid(uid)))
    }

    /** One line per change of the call app's captures (by uid and shape), at most [MAX_LINES] a call. */
    private fun noteCallApp(mine: List<VoipCallCandidates.RawCap>) {
        val now = mine.associate { it.uid to "${it.source}/${it.silenced}/${it.active}" }
        for (c in mine) {
            val before = seen[c.uid]
            val key = now.getValue(c.uid)
            if (before == key) continue
            val word = if (before == null) A11yWord.APPEARED else A11yWord.CHANGED
            note(SafeLine.of(V.RT_A11Y_CALLAPP, Arg.code(word), Arg.uid(c.uid), Arg.status(c.source), Arg.flag(c.silenced == true)))
        }
        for ((uid, key) in seen) if (uid !in now) note(SafeLine.of(V.RT_A11Y_CALLAPP, Arg.code(A11yWord.ENDED), Arg.uid(uid), Arg.status(key.substringBefore('/').toIntOrNull() ?: -1), Arg.flag(false)))
        seen = now
    }

    private fun note(line: SafeLine) { if (lines++ < MAX_LINES) log(line) }

    companion object {
        const val PERIOD_MS = 1_000L
        const val SOON_MS = 250L
        const val MAX_LINES = 40
    }
}
