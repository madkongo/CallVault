/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.Handler
import android.os.SystemClock
import com.baba.callvault.services.recording.VoipNormalModePolicy.LookupKind
import com.baba.callvault.services.recording.VoipNormalModePolicy.Paced
import com.baba.callvault.services.recording.VoipNormalModePolicy.PullReason
import com.baba.callvault.services.recording.VoipNormalModePolicy.SlowPacer

/**
 * When the normal-mode judge's next confirm runs (BabApps #579): the one place the confirm is posted with a delay, so every wait goes
 * through the same bookkeeping, and the slow phase's pacing ([SlowPacer]) with it. Main thread only, like the detector that owns it.
 * One per detector; [reset] when a candidate forms or ends.
 */
internal class VoipJudgeClock(private val handler: Handler, private val confirm: Runnable) {

    /** Which candidate the clock is for: a lookup that started under an older one is dropped when it ends. */
    var generation = 0
        private set

    /** The posted confirm: it is no longer waiting once it runs, so a later pull must post the next one. */
    private val fire = Runnable {
        dueAt = Long.MAX_VALUE
        confirm.run()
    }

    var pacer = SlowPacer()
        private set

    /** When the posted confirm is due (elapsedRealtime); [Long.MAX_VALUE] when none is posted. A pull only ever brings it forward. */
    private var dueAt = Long.MAX_VALUE

    fun schedule(delayMs: Long) {
        handler.removeCallbacks(fire)
        dueAt = SystemClock.elapsedRealtime() + delayMs
        handler.postDelayed(fire, delayMs)
    }

    /** The candidate formed or ended: no confirm is posted and the pacing starts over. */
    fun reset() {
        handler.removeCallbacks(fire)
        dueAt = Long.MAX_VALUE
        pacer = SlowPacer()
        generation++
    }

    /** A slow judge finished: posts the next one after the pacer's wait and returns the pacer's decision (for the pull line). */
    fun afterSlowJudge(kind: LookupKind, answerKey: String): Paced {
        val paced = VoipNormalModePolicy.afterSlowJudge(pacer, kind, answerKey, SystemClock.elapsedRealtime())
        pacer = paced.pacer
        schedule(paced.delayMs)
        return paced
    }

    /** A pull arrived while a lookup runs: the judge after it runs early (the stronger reason is kept). */
    fun pullAfterLookup(reason: PullReason) {
        pacer = VoipNormalModePolicy.withPendingPull(pacer, reason)
    }

    /**
     * A waiting judge is brought forward for [reason]. Returns how long it had waited and whether its line is written, or null when
     * the confirm is already due as soon as the pull would make it.
     */
    fun pull(reason: PullReason, candidateSince: Long): Pair<Long, Boolean>? {
        val now = SystemClock.elapsedRealtime()
        val delay = VoipNormalModePolicy.pullDelayMs(pacer, reason, now)
        if (now + delay >= dueAt) return null
        val waited = now - (pacer.lastJudgeAtMs ?: candidateSince)
        val (counted, log) = VoipNormalModePolicy.afterPull(pacer, reason)
        pacer = counted
        schedule(delay)
        return waited to log
    }
}
