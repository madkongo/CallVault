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
import com.baba.callvault.integrations.adb.BoundedName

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

    /** Which step of the start threw or timed out (#484 R2: a closed set, [word] is what the line says). */
    enum class StepName(val word: String) { START("start"), SKIP("skip"), REVERSAL("reversal"), END("end") }

    /** What stopped a step: the exception (its class only is ever said), or a closed word. [label] is the class name or the word. */
    sealed class StepFailure(val label: String) {
        class Threw(val error: Throwable) : StepFailure(error.javaClass.simpleName)
        data object TimedOut : StepFailure("TimedOut")
        data object Busy : StepFailure("Busy")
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

        /**
         * A step threw or timed out ([failure]: the class only, never the message). [final]: no further attempt; write the start-failed
         * outcome. Always on, counts only (M1).
         */
        fun stepFailed(run: VoipStartRun, step: StepName, failure: StepFailure, final: Boolean)

        /** The retry that was given up on (the start-failed outcome is written) returned after all: said, so the call's log is not silent. */
        fun startCompletedLate(run: VoipStartRun) = Unit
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
        scheduler.post { if (flow.phase in UNDECIDED) contained(StepName.END) { effects.endedUndecided(this) } }
    }

    private companion object {
        const val TAG = "CV:VoipStartRun"
        /** The start's one retry (M1, brief correction 5). */
        const val RETRY_CAP_MS = 2_000L
        val UNDECIDED = setOf(StartSkipFlow.Phase.IDLE, StartSkipFlow.Phase.READING_R1, StartSkipFlow.Phase.CONFIRMING, StartSkipFlow.Phase.READING_R2)
    }

    /**
     * The start abandoned after its one retry timed out: a late start of that retry finds the episode not live and opens
     * nothing, so the start-failed outcome already written stays the call's only outcome.
     */
    @Volatile var startAbandoned = false
        private set

    /**
     * An action that throws is contained (the worker thread is the process's; a throw there ends it) and said, ALWAYS ON and
     * counts only: the step and the exception class, never its message (M1); then the start-failed outcome.
     */
    private fun contained(what: StepName, action: () -> Unit) {
        val error = runCatching(action).exceptionOrNull() ?: return
        AppLogger.e(TAG, "app call #$episode ${what.word} threw: ${error.javaClass.simpleName}", error)
        runCatching { effects.stepFailed(this, what, StepFailure.Threw(error), final = true) }
    }

    /**
     * The start, and ONE more attempt if it throws, bounded to [RETRY_CAP_MS]. TIMEOUT MEANING: no answer from the retry; it is
     * abandoned (it can no longer open a capture) and the start-failed outcome is written. Never a third attempt.
     */
    private fun startWithOneRetry(step: Step.Proceed<CallAppIdentity.Verdict>) {
        val first = runCatching { effects.proceed(this, step.read, step.confirmTookMs, step.trigger) }.exceptionOrNull() ?: return
        AppLogger.e(TAG, "app call #$episode start threw: ${first.javaClass.simpleName}", first)
        runCatching { effects.stepFailed(this, StepName.START, StepFailure.Threw(first), final = false) }
        if (ended) return
        val retry = com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.VOIP_START_RETRY, RETRY_CAP_MS) {
            effects.proceed(this, step.read, step.confirmTookMs, step.trigger)
            if (startAbandoned) runCatching { effects.startCompletedLate(this) }
            true
        }
        val failure = when (retry) {
            is com.baba.callvault.integrations.adb.BoundedResult.Done, com.baba.callvault.integrations.adb.BoundedResult.NoValue -> return
            is com.baba.callvault.integrations.adb.BoundedResult.Threw -> StepFailure.Threw(retry.error)
            com.baba.callvault.integrations.adb.BoundedResult.TimedOut -> { startAbandoned = true; StepFailure.TimedOut }
            com.baba.callvault.integrations.adb.BoundedResult.Busy -> StepFailure.Busy
        }
        runCatching { effects.stepFailed(this, StepName.START, failure, final = true) }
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
                is Step.Proceed -> startWithOneRetry(step)
                is Step.Skip -> contained(StepName.SKIP) { effects.skip(this, step.pkg, step.read, step.confirmTookMs, step.trigger) }
                is Step.Reverse -> contained(StepName.REVERSAL) { effects.reverse(this, step.read) }
                is Step.ScheduleTimer -> scheduler.postDelayed(timer, step.ms)
                Step.CancelTimer -> scheduler.remove(timer)
                is Step.ScheduleHeartbeat -> scheduler.postDelayed(heartbeat, step.ms)
                Step.CancelHeartbeat -> scheduler.remove(heartbeat)
            }
        }
    }
}
