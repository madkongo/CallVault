/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.FinishLine
import com.baba.callvault.services.recording.verdict.FinishState

/**
 * When an app-call file may be published (BabApps #432 round 2, B1-1). The capture thread finishes the file AFTER the stop
 * returns (its EncoderPump.finish), so the coordinator must not publish, move or delete the staging file before the recorder's
 * finish line says it is done.
 *
 * - [await]: off main, polls the finish line (each read bounded by the caller) until session [id]'s line is no longer
 *   UNFINALISED, at most [BOUND_MS] = EncoderPump.finish's worst case (5 s) + a 2 s margin. TIMEOUT MEANING: the file is not
 *   known to be finished; the caller keeps ONE raw copy (waiting storage, UNFINALISED), publishes nothing and deletes nothing.
 *   A read that does not answer is "no answer this poll", never "finished".
 * - [decide]: PUBLISH only a FINALISED file that plays (trailer written and MediaExtractor opens it with a track and a duration);
 *   an older recorder (no line, UNKNOWN) is published only when the file plays, as before this branch. Anything else is kept raw.
 */
object VoipFinishGate {
    const val BOUND_MS = EncoderPump.FINISH_WORST_MS + 2_000L

    enum class Action { PUBLISH, KEEP_RAW_WAITING }

    fun decide(state: FinishState, playable: Boolean): Action = when (state) {
        FinishState.FINALISED, FinishState.UNKNOWN -> if (playable) Action.PUBLISH else Action.KEEP_RAW_WAITING
        else -> Action.KEEP_RAW_WAITING
    }

    /**
     * The last answer for session [id] once it is no longer UNFINALISED, or at the bound: its last answer, or an UNFINALISED line
     * when it never answered. Never blocks past [boundMs] plus one read.
     */
    fun await(
        read: () -> String?,
        id: Long?,
        pollMs: Long = 500L,
        boundMs: Long = BOUND_MS,
        now: () -> Long = { System.nanoTime() / 1_000_000L },
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): String? {
        val deadline = now() + boundMs
        var last: String? = null
        while (true) {
            val answer = read()
            if (answer != null) last = answer
            if (answer != null && id != null && !RecorderFinish.stillFinishing(answer, id)) return answer
            if (now() >= deadline) return last?.takeIf { id == null || !RecorderFinish.stillFinishing(it, id) }
                ?: FinishLine.line(id ?: 0L, FinishLine.State.UNFINALISED, null, null)
            sleep(pollMs)
        }
    }
}
