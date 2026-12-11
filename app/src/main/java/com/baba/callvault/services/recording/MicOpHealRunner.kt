/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import com.baba.callvault.server.StrayReleaseReport
import com.baba.callvault.server.StuckCause
import com.baba.callvault.services.recording.MicOpHealPolicy.FailureKind
import com.baba.callvault.services.recording.MicOpHealPolicy.Step
import com.baba.callvault.services.recording.RecorderHealthText.empty
import com.baba.callvault.services.recording.RecorderHealthText.line
import com.baba.callvault.services.recording.RecorderHealthText.word
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MicHealLines as M

/** What the runner needs from the outside world; [MicOpAutoHeal] implements it over the recorder binder. */
internal interface MicOpHealPorts {
    /** A call is in progress, ringing or being recorded (app calls included). */
    fun callActive(): Boolean

    /** The recorder uid's running microphone ops, readable; null when they could not be read. */
    fun heldOps(): List<String>?

    /** Releases captures in the recorder; null when the recorder has no such call or it failed. */
    fun releaseInPlace(): StrayReleaseReport?

    /** Starts a successor recorder and waits for it. */
    fun respawn(): RespawnOutcome

    /** Shizuku: retires and restarts the recorder; true when a fresh one is up. */
    fun shizukuReplace(): Boolean

    /**
     * Drops a handoff capture the app itself still holds from a finished session; the description when it did, or when it left a
     * live one alone, null when it held nothing. Never touches a session of a running call.
     */
    fun releaseAppSide(): AppSideOutcome = AppSideOutcome(null)

    /**
     * Captures still registered in the recorder (its registry and held handoff record) plus the app's handoff proxy; 0 when
     * none, or when the recorder cannot say (an older build). An empty op list is not "clear" while this is above zero.
     */
    fun strayHeld(): Int = 0

    /** Writes one line to the always-on log. */
    fun log(line: SafeLine)
}

/** What the app's own side did with a handoff capture it held: [note] for the log, [captureStillRunning] when it could not be stopped. */
data class AppSideOutcome(val note: SafeLine?, val captureStillRunning: Boolean = false)

/** How a successor respawn went. */
data class RespawnOutcome(val kind: Kind, val detail: Arg = empty()) {
    enum class Kind { ARRIVED, UNSUPPORTED, REFUSED, TIMED_OUT, STALE_APK }
}

/** How a heal ended. [replacedProcess]: a recorder process was really ended and replaced (starts the cooldown). */
data class HealResult(
    val outcome: Outcome,
    val clearedBy: Step? = null,
    val failure: FailureKind? = null,
    val message: HealWhy? = null,
    val replacedProcess: Boolean = false,
    val respawnAttempted: Boolean = false,
    /** What the app's own side held (and released), for the report; null when it held nothing. */
    val appSideReleased: SafeLine? = null,
) {
    enum class Outcome { CLEARED, CALL_STARTED, FAILED }
}

/** Runs the steps of [MicOpHealPolicy.nextStep] against [MicOpHealPorts], re-checking for a call before each one. */
internal class MicOpHealRunner(private val ports: MicOpHealPorts) {
    /** Whether this run really asked for a successor; read into every result. */
    private var attempted = false
    private var appSide: SafeLine? = null

    /** A run for a leftover capture that no microphone op backs: it goes no further than the in-place release (BabApps #414). */
    private var strayOnly = false

    /** Before step A and before the respawn: the app's own reference keeps the native track alive however the recorder's side is released. */
    private fun releaseAppSide(): Boolean {
        val out = runCatching { ports.releaseAppSide() }.getOrElse { AppSideOutcome(SafeLine.of(M.RN_APP_SIDE_FAILED, Arg.cls(it)), true) }
        out.note?.let { ports.log(SafeLine.of(M.RN_APP_SIDE, Arg.line(it))); appSide = it }
        return out.captureStillRunning
    }

    /**
     * [strayOnly]: no microphone op is running, only a leftover capture is held. Then nothing past [Step.RELEASE_IN_PLACE] (and the
     * app-side release before it) is ever tried: no respawn, no Shizuku replace, since no op backs the stray and replacing a
     * process at every call end is the churn that has cost calls. What remains is reported as [FailureKind.STRAYS_REMAIN].
     */
    fun run(shizuku: Boolean, canRelaunch: Boolean, respawnBlockedForMs: Long = 0L, strayOnly: Boolean = false): HealResult {
        this.strayOnly = strayOnly
        val tried = mutableSetOf<Step>()
        var cause: StuckCause? = null
        var report: StrayReleaseReport? = null
        var respawnAvailable = !shizuku
        var replaced = false
        var lastDetail: Arg = empty()
        attempted = false
        appSide = null

        while (true) {
            // Asked before every step: a call can begin at any moment, and ending the recorder then would end it.
            if (ports.callActive()) {
                ports.log(SafeLine.of(M.RN_CALL_ACTIVE))
                return HealResult(HealResult.Outcome.CALL_STARTED, replacedProcess = replaced, respawnAttempted = attempted, appSideReleased = appSide)
            }
            val step = MicOpHealPolicy.nextStep(shizuku, tried, cause, respawnAvailable, canRelaunch)
            ports.log(SafeLine.of(M.RN_NEXT_STEP, Arg.code(step)))
            if (strayOnly && step != Step.RELEASE_IN_PLACE) {
                ports.log(SafeLine.of(M.RN_STRAY_SURVIVED))
                return failed(FailureKind.STRAYS_REMAIN, line(M.D_STILL_HELD, Arg.count(ports.strayHeld())), replaced)
            }
            if (step == Step.GIVE_UP) return giveUp(shizuku, canRelaunch, tried, cause, report, respawnAvailable, replaced, lastDetail)
            tried += step
            if ((step == Step.RELEASE_IN_PLACE || step == Step.SELF_RESPAWN) && releaseAppSide()) {
                // The app's own capture keeps the native track alive however the recorder is treated: nothing below can help.
                return failed(FailureKind.OWN_CAPTURE_RUNNING, appSide?.let { Arg.line(it) } ?: empty(), replaced)
            }
            if (step == Step.SELF_RESPAWN && respawnBlockedForMs > 0) {
                val minutes = Arg.count((respawnBlockedForMs / MS_PER_MINUTE).toInt())
                ports.log(SafeLine.of(M.RN_BACKOFF, minutes))
                return failed(FailureKind.RESPAWN_BACKING_OFF, line(M.D_MIN_LEFT, minutes), replaced)
            }

            when (step) {
                Step.RELEASE_IN_PLACE -> {
                    report = ports.releaseInPlace()
                    if (report == null) {
                        ports.log(SafeLine.of(M.RN_NO_SUCH_CALL))
                        cause = StuckCause.UNKNOWN
                    } else {
                        ports.log(SafeLine.of(M.RN_RELEASED, Arg.line(MicHealText.release(report)), Arg.code(report.cause())))
                        report.refusedBecause?.let { why ->
                            // A running recording is a call; anything else (a held handoff record, a VoIP session) is the recorder being busy.
                            return if (why.contains("recording is running")) HealResult(HealResult.Outcome.CALL_STARTED, replacedProcess = replaced, respawnAttempted = attempted, appSideReleased = appSide)
                            else failed(FailureKind.RECORDER_BUSY, MicHealText.refusalOfRelease(why), replaced)
                        }
                        cause = report.cause()
                    }
                }
                Step.SELF_RESPAWN -> {
                    val out = ports.respawn()
                    if (out.kind != RespawnOutcome.Kind.UNSUPPORTED && out.kind != RespawnOutcome.Kind.STALE_APK) attempted = true
                    ports.log(SafeLine.of(M.RN_RESPAWN, Arg.code(out.kind), out.detail))
                    when (out.kind) {
                        RespawnOutcome.Kind.UNSUPPORTED -> return failed(FailureKind.OLD_RECORDER, if (out.detail.render().isEmpty()) word(M.D_NO_RESPAWN_CALL) else out.detail, replaced)
                        RespawnOutcome.Kind.STALE_APK -> return failed(FailureKind.OLD_RECORDER, out.detail, replaced)
                        RespawnOutcome.Kind.REFUSED, RespawnOutcome.Kind.TIMED_OUT ->
                            return failed(FailureKind.SUCCESSOR_DID_NOT_START, line(M.D_KIND_DETAIL, word(if (out.kind == RespawnOutcome.Kind.TIMED_OUT) M.D_KIND_TIMED_OUT else M.D_KIND_REFUSED), out.detail), replaced)
                        RespawnOutcome.Kind.ARRIVED -> { replaced = true; lastDetail = out.detail }
                    }
                }
                Step.SHIZUKU_REPLACE -> {
                    if (!ports.shizukuReplace()) {
                        return failed(FailureKind.SHIZUKU_NOT_RUNNING, word(M.D_SHIZUKU_NOT_REPLACED), replaced)
                    }
                    replaced = true
                }
                Step.GIVE_UP -> Unit
            }

            val held = ports.heldOps()
            val strays = ports.strayHeld()
            ports.log(SafeLine.of(M.RN_AFTER, Arg.code(step), opsState(held), Arg.count(strays)))
            if (held == null) return failed(FailureKind.MIC_OP_UNREADABLE, line(M.D_AFTER, Arg.code(step)), replaced)
            if (held.isEmpty() && strays <= 0) return HealResult(HealResult.Outcome.CLEARED, clearedBy = step, replacedProcess = replaced, respawnAttempted = attempted, appSideReleased = appSide)
        }
    }

    private fun giveUp(
        shizuku: Boolean,
        canRelaunch: Boolean,
        tried: Set<Step>,
        cause: StuckCause?,
        report: StrayReleaseReport?,
        respawnAvailable: Boolean,
        replaced: Boolean,
        detail: Arg,
    ): HealResult = when {
        shizuku && Step.SHIZUKU_REPLACE in tried -> failed(FailureKind.STILL_HELD_AFTER_REPLACE, word(M.D_SHIZUKU_REPLACED), replaced)
        shizuku -> failed(FailureKind.SHIZUKU_NOT_RUNNING, word(M.D_SHIZUKU_OFF), replaced)
        cause == StuckCause.OTHER_SHELL -> failed(FailureKind.OTHER_SHELL_PROCESS, otherShellPids(report), replaced)
        Step.SELF_RESPAWN in tried ->
            failed(FailureKind.STILL_HELD_AFTER_REPLACE, if (detail.render().isEmpty()) word(M.D_PROCESS_REPLACED) else Arg.line(SafeLine.of(M.D_PROCESS_REPLACED_WITH, detail)), replaced)
        else -> failed(FailureKind.MIC_OP_UNREADABLE, word(M.D_NO_STEP), replaced)
    }

    /** The microphone ops as the log says them after a step: clear, still running (since when), or unreadable. */
    private fun opsState(held: List<String>?): Arg = when {
        held == null -> word(M.RN_OP_UNREADABLE)
        held.isEmpty() -> word(M.RN_OP_CLEAR)
        else -> line(M.RN_OPS_RUNNING, Arg.count(held.size), MicHealText.sinceList(held))
    }

    private fun otherShellPids(report: StrayReleaseReport?): Arg {
        val others = report?.after.orEmpty().filter { it.uid == report?.hostUid && it.pid != report?.hostPid }
        if (others.isEmpty()) return word(M.D_NOT_IDENTIFIED)
        return Arg.list(
            others.map { o -> o.pid?.let { line(M.D_PID, Arg.pid(it), Arg.count(o.sessionId)) } ?: line(M.D_PID_UNKNOWN, Arg.count(o.sessionId)) },
            ListSep.COMMA,
        )
    }

    private fun failed(requested: FailureKind, requestedDetail: Arg, replaced: Boolean): HealResult {
        // A stray-only run never speaks of the microphone indicator: whatever stopped it is a leftover capture that could not be freed.
        val kind = if (strayOnly) FailureKind.STRAYS_REMAIN else requested
        val detail = if (strayOnly && requested != FailureKind.STRAYS_REMAIN) line(M.D_KIND_DETAIL, Arg.code(requested), requestedDetail) else requestedDetail
        return build(kind, detail, replaced)
    }

    private fun build(kind: FailureKind, detail: Arg, replaced: Boolean): HealResult =
        HealResult(HealResult.Outcome.FAILED, failure = kind, message = HealWhy(kind, detail), replacedProcess = replaced, respawnAttempted = attempted, appSideReleased = appSide)

    private companion object {
        const val MS_PER_MINUTE = 60_000L
    }
}
