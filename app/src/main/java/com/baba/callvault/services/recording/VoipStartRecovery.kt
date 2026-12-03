/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * An app call whose start found the recorder not connected, waiting for the recorder to come back (G03-A §2.5, M6, H7).
 *
 * Before, such a call was never started again. Now the episode is remembered, and the recorder's next connection
 * ([com.baba.callvault.server.RecorderConnection.onDaemonReady]) starts it ONCE, as an ordinary start: through the orphan
 * settle (a recorder still recording this call for a killed CallVault is adopted, never started twice) and the not-ready
 * record (one message per call). Keyed by the detector's episode id; the episode's end clears it, so a connection after
 * the call never starts anything.
 */
internal object VoipStartRecovery {

    data class Waiting(val episode: Int, val manual: Boolean)

    private val waiting = AtomicReference<Waiting?>(null)

    /** The episode whose start a late recorder was handed (0 = none): the one general "late start" mark (BabApps #500). */
    private val lateEpisode = AtomicInteger(0)

    /** Set by the detector while it runs: start [Waiting.episode] again if it is still live. Called on a binder thread. */
    @Volatile var onRecorderReady: ((Waiting) -> Unit)? = null

    fun waitFor(episode: Int, manual: Boolean = false) {
        waiting.set(Waiting(episode, manual))
    }

    /**
     * Registers [episode] as waiting, then, if the recorder is already back ([recorderUp]), hands it over now: a recorder
     * that connected after the start found none and before this registration would otherwise never start it (M2).
     */
    fun register(episode: Int, manual: Boolean, recorderUp: () -> Boolean) {
        waitFor(episode, manual)
        // One check, not a loop: the hand-over is getAndSet, so this and a real onDaemonReady can never both start it.
        if (recorderUp()) recorderConnected()
    }

    /** The episode ended: nothing waits for it any more, and it is no longer marked late. */
    fun clear(episode: Int) {
        lateEpisode.compareAndSet(episode, 0)
        val w = waiting.get() ?: return
        if (w.episode == episode) waiting.compareAndSet(w, null)
    }

    /**
     * A recorder binder arrived: the waiting episode, if any, is handed over exactly once.
     *
     * BabApps #500, the ONE gate for every late recorder (a handed-over successor, a relaunch, a reconnect, a pairing hop):
     * the episode is marked LATE before its start runs. A recorder that connects after the call began armed its VoIP capture
     * policy after the call's audio track existed, so the far side can be missing. The recorder refuses a start it can PROVE too
     * late ([com.baba.callvault.server.LateStartCheck], told as "this call started before recording was ready"); a start it cannot
     * prove either way goes ahead, marked late, and [isLateStart] makes the end verdict require proof of the far side
     * ([com.baba.callvault.services.recording.verdict.VoipFacts.lateStart]): unproven is a told failure, never a quiet near-only file.
     */
    fun recorderConnected() {
        val w = waiting.getAndSet(null) ?: return
        lateEpisode.set(w.episode)
        onRecorderReady?.invoke(w)
    }

    /**
     * True when [episode]'s start was handed over by [recorderConnected] (a late recorder). Read by the start, which snapshots it
     * for the call's end. False for null, 0 (no episode) and any other episode.
     */
    /** When the newest recorder binder arrived (elapsedRealtime; 0 = none this process). Stamped by every fresh binder, whether or not a start was waiting. */
    @Volatile private var freshBinderAt = 0L

    /** A fresh recorder binder arrived at [nowElapsed] (BabApps #500, r2 M6): any call detected BEFORE this is a late start. */
    fun noteFreshBinder(nowElapsed: Long) { freshBinderAt = nowElapsed }

    internal fun resetFreshBinderForTest() { freshBinderAt = 0L }

    /**
     * True when [episode]'s start was handed over by [recorderConnected] (a late recorder), OR when the recorder connected after the call was
     * detected ([callDetectedAtMs] before the newest fresh binder, both elapsedRealtime): a recorder that came up between the call's audio track and
     * the detector's first start (a hand-over arm, a relaunch while the start is debounced) was never "waiting", yet armed late. Unknown times
     * (0) never read as late by the clock. Read by the start, which snapshots it for the call's end. False for null and 0 (no episode).
     */
    fun isLateStart(episode: Int?, callDetectedAtMs: Long = 0L): Boolean {
        if (episode == null || episode == 0) return false
        if (lateEpisode.get() == episode) return true
        val connectedAt = freshBinderAt
        return callDetectedAtMs > 0L && connectedAt > 0L && callDetectedAtMs < connectedAt
    }

    internal fun peekForTest(): Waiting? = waiting.get()
}
