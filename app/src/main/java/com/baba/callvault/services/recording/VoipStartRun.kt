/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.StartSkipFlow.Step
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One app call episode's start, carried out on the start worker (G03-A, BabApps #433 §2.3, §2.5): [StartSkipFlow]'s
 * steps, with the reads, timers and actions done for real.
 *
 * Every step runs on the worker thread, so the flow needs no lock. A read blocks that thread for at most the reader's cap;
 * an audio change that arrives meanwhile is queued once ([onAudioChange] coalesces) and handled the moment the read
 * returns, which is how a change during R1 makes R2 run at once. [end] stops everything this episode scheduled, and a
 * step that finds the episode ended does nothing.
 */
internal class VoipStartRun(
    val episode: Int,
    private val scheduler: Scheduler,
    private val effects: Effects,
    now: () -> Long,
) {
    /** The worker in production; a manual queue in tests. */
    interface Scheduler {
        fun post(work: Runnable): Boolean
        fun postDelayed(work: Runnable, delayMs: Long): Boolean
        fun remove(work: Runnable)
    }

    /** What the steps do. Called on the worker thread only. */
    interface Effects {
        /** One identity read; never throws (a failure is an UNKNOWN verdict). */
        fun read(run: VoipStartRun, purpose: StartSkipFlow.Purpose): CallAppIdentity.Verdict

        /** Record (or, for "Ask me", prompt). */
        fun proceed(run: VoipStartRun, read: CallAppIdentity.Verdict, confirmTookMs: Long?, trigger: String?)

        fun skip(run: VoipStartRun, pkg: String, read: CallAppIdentity.Verdict, confirmTookMs: Long, trigger: String)

        /** The skip-watch saw the skip was wrong: record (or prompt) from now. */
        fun reverse(run: VoipStartRun, read: CallAppIdentity.Verdict)

        /** The call ended before its start was decided (a read or the skip confirmation still running): one outcome line. */
        fun endedUndecided(run: VoipStartRun)
    }

    private val flow = StartSkipFlow<CallAppIdentity.Verdict>(now)

    @Volatile var ended = false
        private set

    private val changeQueued = AtomicBoolean(false)
    private val timer = Runnable { if (!ended) exec(flow.onTimer()) }
    private val heartbeat = Runnable { if (!ended) exec(flow.onHeartbeat()) }
    private val change = Runnable {
        changeQueued.set(false)
        if (!ended) exec(flow.onAudioChange())
    }

    /** Any thread. False when the worker is not running (the caller logs it; nothing will start). */
    fun begin(): Boolean = scheduler.post { if (!ended) exec(flow.begin()) }

    /** Any thread: a playback or recording configuration changed. At most one is queued at a time. */
    fun onAudioChange() {
        if (ended || !changeQueued.compareAndSet(false, true)) return
        if (!scheduler.post(change)) changeQueued.set(false)
    }

    /**
     * Any thread: the episode is over. Queued steps are dropped; a step already running finds [ended] and stops. A call that
     * ended before its start was decided (a read or the skip confirmation still running) gets one outcome line, written on
     * the worker, where the flow's state lives.
     */
    fun end() {
        if (ended) return
        ended = true
        scheduler.remove(timer)
        scheduler.remove(heartbeat)
        scheduler.remove(change)
        scheduler.post { if (flow.phase in UNDECIDED) contained("end") { effects.endedUndecided(this) } }
    }

    private companion object {
        const val TAG = "CV:VoipStartRun"
        val UNDECIDED = setOf(StartSkipFlow.Phase.IDLE, StartSkipFlow.Phase.READING_R1, StartSkipFlow.Phase.CONFIRMING, StartSkipFlow.Phase.READING_R2)
    }

    /** An action that throws is logged and contained: the worker thread is the process's, and a throw there ends it. */
    private fun contained(what: String, action: () -> Unit) {
        runCatching(action).onFailure { AppLogger.e(TAG, "app call #$episode $what threw: ${it.javaClass.simpleName}", it) }
    }

    private fun exec(steps: List<Step<CallAppIdentity.Verdict>>) {
        for (step in steps) {
            if (ended) return
            when (step) {
                is Step.Read -> {
                    // A read that throws is UNKNOWN (record, never skip): an uncaught throw here would end the process.
                    val read = runCatching { effects.read(this, step.purpose) }
                        .onFailure { AppLogger.e(TAG, "app call #$episode identity read threw; treated as unknown", it) }
                        .getOrDefault(CallAppIdentity.UNKNOWN_VERDICT)
                    if (ended) return
                    exec(flow.onRead(read, read.skipCandidate))
                }
                is Step.Proceed -> contained("start") { effects.proceed(this, step.read, step.confirmTookMs, step.trigger) }
                is Step.Skip -> contained("skip") { effects.skip(this, step.pkg, step.read, step.confirmTookMs, step.trigger) }
                is Step.Reverse -> contained("reversal") { effects.reverse(this, step.read) }
                is Step.ScheduleTimer -> scheduler.postDelayed(timer, step.ms)
                Step.CancelTimer -> scheduler.remove(timer)
                is Step.ScheduleHeartbeat -> scheduler.postDelayed(heartbeat, step.ms)
                Step.CancelHeartbeat -> scheduler.remove(heartbeat)
            }
        }
    }
}
