/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import android.content.Context
import android.os.Handler
import com.baba.callvault.data.voip.IdentityReadability
import com.baba.callvault.data.voip.SkippedAppCalls
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.VoipLines
import com.baba.callvault.integrations.adb.BoundedName

/**
 * An app call's start, decided off the main thread (G03-A, BabApps #433 §2.3, §2.4, §2.5): what the worker hands the
 * coordinator. [episode] is the detector's episode id; [isLive] is checked again under the coordinator's lock before
 * anything opens.
 */
internal data class StartRequest(
    val episode: Int,
    val verdict: CallAppIdentity.Verdict,
    val endsAtPost: Int,
    val manual: Boolean,
    val viaNormalMode: Boolean,
    val callDetectedAt: Long,
    /** "start", "skip reversed", "record tap" or "recorder reconnect", for the lines. */
    val trigger: String,
    /** How long the identity read(s) took before this start, and the skip-confirm wait (0 when there was none). */
    val readMs: Long,
    val confirmMs: Long,
    /** Only for a recovering mic. Called before capture, never after a daemon attempt. */
    val deferForDip: () -> Boolean = { false },
    val isLive: () -> Boolean,
)

/**
 * What each step of an app call's start does (G03-A, BabApps #433 §2.3, §2.4; #450): the identity read and its always-on
 * line, the start (or, for "Ask me", the prompt), the confirmed skip (outcome line with the package, Home row) and a
 * skip-watch reversal (the row taken back, recorded from now). Runs on the start worker only.
 */
internal class VoipStartEffects(
    private val context: Context,
    private val call: CallInfo,
    private val cache: CallIdentityCache,
    private val host: Host,
) : VoipStartRun.Effects {

    data class CallInfo(
        val ask: Boolean,
        val viaNormalMode: Boolean,
        val callDetectedAt: Long,
        val endsAtPost: Int,
        val trigger: String = TRIGGER_START,
    )

    /** The edges: the detector's state, the main thread, the recorder read and the coordinator's start. */
    interface Host {
        fun isLive(episode: Int): Boolean
        fun onMain(work: Runnable)
        /** On the main thread, after a start or a prompt: the detector refreshes its recording state. */
        fun afterAct()
        fun read(gate: DeepReadGate?): CallAppIdentity.Verdict
        fun start(request: StartRequest): VoipRecordingCoordinator.StartResult

        /** The start of [episode] was refused as TOO_LATE (§5.1): the detector arms its one extra start on a new player. */
        fun onTooLate(episode: Int)
        /** The caller shown by [pkg]'s call notification, bounded; null when none or unreadable. */
        fun callerFor(pkg: String): String?
    }

    /** This call's dump budget (A1-2): at most one deep read per 10 s; R2 and the skip-watch reuse its mode. */
    private val gate = DeepReadGate { android.os.SystemClock.elapsedRealtime() }

    /** When R1 began, for the start-timing line; reset per read. */
    private var readStartedAt = 0L
    private var lastReadMs = 0L

    /** The skip noted for this episode (for a retraction if the skip-watch reverses it). */
    private var notedSkip: Pair<String, Long>? = null

    /** The last skip-watch line's decision key: written once per change, never per heartbeat. */
    private var lastWatchKey: String? = null

    override fun read(run: VoipStartRun, purpose: StartSkipFlow.Purpose): CallAppIdentity.Verdict {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val read = host.read(gate)
        lastReadMs = android.os.SystemClock.elapsedRealtime() - t0
        cache.put(run.episode, read)
        if (purpose == StartSkipFlow.Purpose.R1) {
            readStartedAt = t0
            // Once per app call: a recorder-reconnect start of the same call does not count it again.
            if (call.trigger == TRIGGER_START) noteReadability(read)
        }
        val decision = read.skipCandidate?.let { SafeLine.of(VoipLines.EFX_DECISION_SKIP_CANDIDATE, Arg.pkg(it)) } ?: SafeLine.of(VoipLines.EFX_DECISION_RECORD)
        val stage = when (purpose) {
            StartSkipFlow.Purpose.R1 -> VoipLines.EFX_STAGE_R1
            StartSkipFlow.Purpose.R2 -> VoipLines.EFX_STAGE_R2
            StartSkipFlow.Purpose.WATCH -> VoipLines.EFX_STAGE_WATCH
        }
        val line = SafeLine.of(VoipLines.EFX_READ, Arg.seq(run.episode), Arg.line(SafeLine.of(stage)), summaryOf(read), Arg.line(decision), Arg.ms(lastReadMs))
        val key = "${read.identity.kind}|${read.identity.label?.pkg}|${read.skipCandidate}"
        if (purpose != StartSkipFlow.Purpose.WATCH || key != lastWatchKey) CallEndLog.record(context, line)
        if (purpose == StartSkipFlow.Purpose.WATCH) lastWatchKey = key
        return read
    }

    override fun proceed(run: VoipStartRun, read: CallAppIdentity.Verdict, confirmTookMs: Long?, trigger: String?) {
        if (confirmTookMs != null) {
            CallEndLog.record(context, SafeLine.of(VoipLines.EFX_CONFIRM_NOT_SAME_SKIP, Arg.seq(run.episode), Arg.ms(confirmTookMs), Arg.line(confirmTrigger(trigger))))
        }
        act(run, read, confirmTookMs ?: 0L, call.trigger)
    }

    override fun skip(run: VoipStartRun, pkg: String, read: CallAppIdentity.Verdict, confirmTookMs: Long, trigger: String) {
        CallEndLog.record(
            context,
            SafeLine.of(
                VoipLines.EFX_SKIP_CONFIRMED, Arg.seq(run.episode), Arg.ms(confirmTookMs), Arg.line(confirmTrigger(trigger)),
                Arg.line(SafeLine.of(if (call.ask) VoipLines.EFX_NO_PROMPT_SUFFIX else CallLines.WORD_EMPTY)),
            ),
        )
        kotlin.run {
            val line: SafeLine = VoipOutcome.safeLine(VoipOutcome.Reason.APP_SWITCHED_OFF, null, null, app = pkg)
            CallEndLog.record(context, line)
        }
        VoipArmState.onExcludedByAppRule(android.os.SystemClock.elapsedRealtime())   // #469: the user's per-app rule decided
        val at = System.currentTimeMillis()
        if (SkippedAppCalls.note(context, pkg, at)) notedSkip = pkg to at
    }

    override fun reverse(run: VoipStartRun, read: CallAppIdentity.Verdict) {
        CallEndLog.record(
            context,
            SafeLine.of(
                VoipLines.EFX_SKIP_REVERSED, Arg.seq(run.episode), Arg.code(read.identity.kind),
                Arg.line(SafeLine.of(if (call.ask) VoipLines.EFX_WORD_PROMPT else VoipLines.EFX_WORD_RECORD)),
            ),
        )
        notedSkip?.let { (pkg, at) -> SkippedAppCalls.retract(context, pkg, at) }
        notedSkip = null
        act(run, read, 0L, TRIGGER_REVERSED)
    }

    override fun stepFailed(run: VoipStartRun, step: VoipStartRun.StepName, failure: VoipStartRun.StepFailure, final: Boolean) {
        val what = when (failure) {
            is VoipStartRun.StepFailure.Threw -> Arg.cls(failure.error)
            VoipStartRun.StepFailure.TimedOut -> Arg.line(SafeLine.of(VoipLines.EFX_FAIL_TIMED_OUT))
            VoipStartRun.StepFailure.Busy -> Arg.line(SafeLine.of(VoipLines.EFX_FAIL_BUSY))
        }
        val stepWord = when (step) {
            VoipStartRun.StepName.START -> VoipLines.EFX_STEP_START
            VoipStartRun.StepName.SKIP -> VoipLines.EFX_STEP_SKIP
            VoipStartRun.StepName.REVERSAL -> VoipLines.EFX_STEP_REVERSAL
            VoipStartRun.StepName.END -> VoipLines.EFX_STEP_END
        }
        CallEndLog.record(
            context,
            SafeLine.of(
                VoipLines.EFX_STEP_THREW, Arg.seq(run.episode), Arg.line(SafeLine.of(stepWord)), what,
                Arg.line(SafeLine.of(if (final) VoipLines.EFX_WORD_NOT_RECORDED else VoipLines.EFX_WORD_TRY_AGAIN)),
            ),
        )
        if (final) kotlin.run {
            val line: SafeLine = VoipOutcome.safeLine(VoipOutcome.Reason.START_FAILED, null, null)
            CallEndLog.record(context, line)
        }
    }

    override fun startCompletedLate(run: VoipStartRun) {
        CallEndLog.record(context, SafeLine.of(VoipLines.EFX_START_COMPLETED_LATE, Arg.seq(run.episode)))
    }

    override fun endedUndecided(run: VoipStartRun) {
        CallEndLog.record(
            context,
            SafeLine.of(VoipLines.EFX_ENDED_UNDECIDED, Arg.seq(run.episode), Arg.line(SafeLine.of(if (call.ask) VoipLines.EFX_WORD_PROMPT_LOWER else VoipLines.EFX_WORD_START))),
        )
        kotlin.run {
            val line: SafeLine = VoipOutcome.safeLine(VoipOutcome.Reason.ENDED_BEFORE_START, null, null)
            CallEndLog.record(context, line)
        }
    }

    /** Record now, or for "Ask me" post the prompt (named only after CONFIRMED or the capture owner). */
    private fun act(run: VoipStartRun, read: CallAppIdentity.Verdict, confirmMs: Long, trigger: String) {
        if (run.ended) return
        val readMs = if (trigger != TRIGGER_REVERSED && readStartedAt > 0) android.os.SystemClock.elapsedRealtime() - readStartedAt - confirmMs else lastReadMs
        if (call.ask) {
            prompt(run, read)
            return
        }
        val result = host.start(
            StartRequest(
                episode = run.episode, verdict = read, endsAtPost = call.endsAtPost, manual = false,
                viaNormalMode = call.viaNormalMode, callDetectedAt = call.callDetectedAt, trigger = trigger,
                readMs = readMs.coerceAtLeast(0L), confirmMs = confirmMs,
                isLive = { host.isLive(run.episode) && !run.ended && !run.startAbandoned },
            ),
        )
        if (result == VoipRecordingCoordinator.StartResult.TOO_LATE) host.onTooLate(run.episode)
        host.onMain { host.afterAct() }
    }

    /**
     * "Ask me" (N2-008): the prompt, unless the caller is on the ignore list (#51). The caller is read here, off the main
     * thread and bounded. Posted from the main thread, where the call's end is also handled, so a prompt never outlives its
     * call.
     */
    private fun prompt(run: VoipStartRun, read: CallAppIdentity.Verdict) {
        val pkg = read.identity.label?.pkg
        val caller = pkg?.let { host.callerFor(it) }
        val ignore = VoipIgnoredCallers.checkOffMain(context, caller)
        for (checked in ignore.safeLines) {
            val line: SafeLine = checked
            CallEndLog.record(context, line)
        }
        if (ignore.ignored) {
            kotlin.run {
                val line: SafeLine = VoipOutcome.safeLine(VoipOutcome.Reason.CALLER_IGNORED, null, null, app = pkg)
                CallEndLog.record(context, line)
            }
            VoipArmState.onExcludedByAppRule(android.os.SystemClock.elapsedRealtime())   // #469: the user's ignore list decided
            return
        }
        val label = pkg?.let { VoipAppLabels.labelFor(context, it) }
        host.onMain {
            if (!host.isLive(run.episode) || run.ended) {
                CallEndLog.record(context, SafeLine.of(VoipLines.EFX_ENDED_BEFORE_PROMPT_POSTED, Arg.seq(run.episode)))
                return@onMain
            }
            VoipArmState.onReceiverTold(android.os.SystemClock.elapsedRealtime())   // #469: the user was asked about this call
            VoipRecordPrompt.show(context, label)
            host.afterAct()
        }
    }

    private fun noteReadability(read: CallAppIdentity.Verdict) {
        val blocked = read.modeBlockedPkg
        if (!read.capUnread && blocked != null) {
            val n = IdentityReadability.notePackage(context, blocked, blocked = true)
            if (n.justCrossed) {
                CallEndLog.record(context, SafeLine.of(VoipLines.EFX_MODE_OWNER_UNREADABLE, Arg.pkg(blocked), Arg.count(n.streak)))
            }
            return
        }
        val note = IdentityReadability.note(context, read.capUnread)
        if (note.justCrossed) {
            CallEndLog.record(context, SafeLine.of(VoipLines.EFX_CAPTURE_OWNER_UNREADABLE, Arg.count(note.streak)))
        }
    }

    /** The confirm trigger the flow names ("timer" or "change"), as words; anything else (it cannot be) reads "?". */
    private fun confirmTrigger(trigger: String?): SafeLine = SafeLine.of(
        when (trigger) {
            "timer" -> VoipLines.EFX_TRIGGER_TIMER
            "change" -> VoipLines.EFX_TRIGGER_CHANGE
            else -> VoipLines.EFX_TRIGGER_UNKNOWN
        },
    )

    companion object {
        const val TRIGGER_START = "start"
        const val TRIGGER_REVERSED = "skip reversed"
        const val TRIGGER_RECONNECT = "recorder reconnect"
        const val TRIGGER_RECORD_TAP = "record tap"
        /** The one extra start after a TOO_LATE refusal, on a new call-voice player (§5.1). */
        const val TRIGGER_NEW_PLAYER = "new player"
    }
}

/**
 * [VoipStartEffects.Host] for [VoipCallDetector]: reads through [VoipIdentityReader], starts through the coordinator, posts
 * to the detector's main handler. Its reads run on the start worker only.
 */
internal class VoipStartHost(
    private val context: Context,
    private val liveEpisode: () -> Int,
    private val mainHandler: Handler,
    private val micStart: VoipMicStart?,
    private val refresh: () -> Unit,
    private val tooLate: (Int) -> Unit = {},
) : VoipStartEffects.Host {
    override fun isLive(episode: Int): Boolean = episode != 0 && liveEpisode() == episode
    override fun onMain(work: Runnable) { mainHandler.post(work) }
    override fun afterAct() = refresh()
    override fun read(gate: DeepReadGate?): CallAppIdentity.Verdict = VoipIdentityReader.read(context, RecorderConnection.service, gate = gate)
    override fun start(request: StartRequest): VoipRecordingCoordinator.StartResult {
        val gate = DeepReadGate { android.os.SystemClock.elapsedRealtime() }
        val deferred = micStart?.start(request, { read(gate) }) { live ->
            val result = VoipRecordingCoordinator.startFromWorker(context, live)
            if (result == VoipRecordingCoordinator.StartResult.TOO_LATE) onTooLate(live.episode)
            onMain { afterAct() }
        }
        if (deferred == true) return VoipRecordingCoordinator.StartResult.DEFERRED
        return VoipRecordingCoordinator.startFromWorker(context, request)
    }
    override fun onTooLate(episode: Int) { mainHandler.post { tooLate(episode) } }
    override fun callerFor(pkg: String): String? {
        val service = RecorderConnection.service ?: return null
        return (BoundedCall.run(BoundedName.VOIP_CALLER, CALLER_READ_CAP_MS) { service.voipCallerName(pkg) } as? BoundedResult.Done)?.value
    }

    companion object {
        /** One caller-name read. TIMEOUT MEANING: no name, so the prompt is generic and the ignore list cannot match. */
        const val CALLER_READ_CAP_MS = 2_000L

        /**
         * The "Ask me" prompt's Record tap, on the worker (#255, M6): the episode's cached CONFIRMED read, else one fresh read
         * (a failed one is UNKNOWN, never an older cached read). A tap records whatever the per-app list says (N2-008), and
         * the identity job never discards it. False when the worker is not running.
         */
        fun recordTap(
            context: Context,
            worker: VoipStartWorker,
            cache: CallIdentityCache,
            host: VoipStartEffects.Host,
            episode: Int,
            viaNormalMode: Boolean,
            callDetectedAt: Long,
        ): Boolean {
            val endsAtPost = VoipRecordingCoordinator.callEndCount
            return worker.post {
                val t0 = android.os.SystemClock.elapsedRealtime()
                val verdict = cache.forRecordTap(episode, CallAppIdentity.UNKNOWN_VERDICT) {
                    host.read(null).takeIf { it.identity.kind != CallAppIdentity.Kind.UNKNOWN }
                }
                CallEndLog.record(context, SafeLine.of(VoipLines.EFX_RECORD_TAP, Arg.seq(episode), summaryOf(verdict)))
                val result = host.start(
                    StartRequest(
                        episode, verdict, endsAtPost, manual = true, viaNormalMode = viaNormalMode, callDetectedAt = callDetectedAt,
                        trigger = VoipStartEffects.TRIGGER_RECORD_TAP, readMs = android.os.SystemClock.elapsedRealtime() - t0, confirmMs = 0L,
                        isLive = { host.isLive(episode) },
                    ),
                )
                if (result == VoipRecordingCoordinator.StartResult.TOO_LATE) host.onTooLate(episode)
                host.onMain { host.afterAct() }
            }
        }
    }
}

/** The identity read's summary as an argument: the typed line when the read has one, else its text as a skeleton. */
internal fun summaryOf(read: CallAppIdentity.Verdict): Arg =
    Arg.line(read.summaryLine ?: SafeLine.of(VoipLines.ID_SUMMARY_TEXT, Arg.skeleton(read.summary)))

/** A start trigger ([VoipStartEffects.TRIGGER_START] and the others) as words; one that is none of them (it cannot be) reads `?`. */
internal fun startTriggerArg(trigger: String): Arg = Arg.line(
    SafeLine.of(
        when (trigger) {
            VoipStartEffects.TRIGGER_START -> VoipLines.TRIGGER_START
            VoipStartEffects.TRIGGER_REVERSED -> VoipLines.TRIGGER_REVERSED
            VoipStartEffects.TRIGGER_RECORD_TAP -> VoipLines.TRIGGER_RECORD_TAP
            VoipStartEffects.TRIGGER_RECONNECT -> VoipLines.TRIGGER_RECONNECT
            VoipStartEffects.TRIGGER_NEW_PLAYER -> VoipLines.TRIGGER_NEW_PLAYER
            else -> VoipLines.EFX_TRIGGER_UNKNOWN
        },
    ),
)
