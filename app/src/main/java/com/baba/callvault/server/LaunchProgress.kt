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
import com.baba.callvault.utils.safelog.templates.SwitchLines
import com.baba.callvault.utils.safelog.templates.MiscLines

/**
 * W3-G06 §2.6 (#276, NH4): when the standalone launch last crossed a step boundary (connect started/done, revival or arm started/done,
 * shell ready, launch command sent, each 1 s of the binder poll, binder arrived). A loop that is still waiting never stamps.
 *
 * The keep-alive's 45 s bound and a non-call joiner's give-up are applied to the time since the last boundary, not to a total: a
 * healthy-slow launch keeps crossing boundaries and is never cut; a wedge is cut 45 s after its last boundary, as fast as today's
 * total cut a wedged first step. Process-wide (one standalone run at a time, SingleFlight).
 */
/** The step boundaries a standalone launch stamps (BabApps #484 A2): a closed list, said by its words. */
enum class ProgressStep(val word: SwitchLines, val perAttempt: Boolean = true) {
    CONNECT_STARTED(SwitchLines.SW_STEP_CONNECT_STARTED), CONNECT_DONE(SwitchLines.SW_STEP_CONNECT_DONE),
    REVIVAL_STARTED(SwitchLines.SW_STEP_REVIVAL_STARTED), REVIVAL_DONE(SwitchLines.SW_STEP_REVIVAL_DONE),
    ARM_STARTED(SwitchLines.SW_STEP_ARM_STARTED), ARM_DONE(SwitchLines.SW_STEP_ARM_DONE),
    ARM_AND_RECONNECT_DONE(SwitchLines.SW_STEP_ARM_RECONNECT_DONE), SHELL_READY(SwitchLines.SW_STEP_SHELL_READY),
    LAUNCH_COMMAND_SENT(SwitchLines.SW_STEP_LAUNCH_SENT),
    BINDER_ARRIVED(SwitchLines.SW_STEP_BINDER_ARRIVED, perAttempt = false), BINDER_POLL_TICK(SwitchLines.SW_STEP_BINDER_POLL_TICK, perAttempt = false),
}

object LaunchProgress {

    @Volatile
    var lastStepAtMs: Long = 0L
        private set

    @Volatile
    var lastStep: String = "none"
        private set

    /** [lastStep] as a typed line, for the bring-up lines that say what the run was last doing. */
    @Volatile
    var lastStepLine: SafeLine = SafeLine.of(SwitchLines.SW_STEP_NONE)
        private set

    /** Clock for the tests; elapsedRealtime in production. */
    @Volatile
    internal var clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    fun stamp(step: ProgressStep, attempt: Int = 0) {
        lastStep = if (step.perAttempt) "attempt $attempt: ${step.word.text}" else step.word.text
        lastStepLine = if (step.perAttempt) SafeLine.of(SwitchLines.SW_STEP_ATTEMPT, Arg.seq(attempt), Arg.line(SafeLine.of(step.word))) else SafeLine.of(step.word)
        lastStepAtMs = clock()
    }

    /** A step named by text, for a test that has no real step to stamp: its line reads `<other>`. */
    @androidx.annotation.VisibleForTesting
    internal fun stamp(step: String) {
        lastStep = step
        lastStepLine = SafeLine.of(MiscLines.WORD_OTHER)
        lastStepAtMs = clock()
    }

    /** Time since the later of [sinceMs] (when the waiter began) and the last boundary. */
    fun quietForMs(sinceMs: Long): Long = clock() - maxOf(sinceMs, lastStepAtMs)

    /** Whether a run quiet for longer than [budgetMs] since [sinceMs] counts as wedged. */
    fun wedged(sinceMs: Long, budgetMs: Long): Boolean = quietForMs(sinceMs) > budgetMs
}
