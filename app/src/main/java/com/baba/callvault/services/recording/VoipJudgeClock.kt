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

/**
 * When the normal-mode judge's next confirm runs (BabApps #579): the one place the confirm is posted with a delay. The pacing of the
 * waits is [VoipJudgeHistory]'s and the decisions are [VoipJudgeDriver]'s. Main thread only, like the detector that owns it.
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

    /** When the posted confirm is due (elapsedRealtime); [Long.MAX_VALUE] when none is posted. A pull only ever brings it forward. */
    private var dueAt = Long.MAX_VALUE

    /** The posted confirm's due time, or null when none is posted (BabApps #579 round 4, C1: a flap keeps its candidate's timer). */
    fun dueAtOrNull(): Long? = dueAt.takeIf { it != Long.MAX_VALUE }

    fun schedule(delayMs: Long) {
        handler.removeCallbacks(fire)
        dueAt = SystemClock.elapsedRealtime() + delayMs
        handler.postDelayed(fire, delayMs)
    }

    /** Runs the confirm after [delayMs] only when that is sooner than the one already posted: a pull never delays a judge. True when it did. */
    fun scheduleIfEarlier(delayMs: Long): Boolean {
        if (SystemClock.elapsedRealtime() + delayMs >= dueAt) return false
        schedule(delayMs)
        return true
    }

    /** The candidate formed or ended: no confirm is posted, and a lookup that is out belongs to an older candidate. */
    fun reset() {
        handler.removeCallbacks(fire)
        dueAt = Long.MAX_VALUE
        generation++
    }
}
