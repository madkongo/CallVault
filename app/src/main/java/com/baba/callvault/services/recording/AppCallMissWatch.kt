/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.system.diagnostics.CallEndLog

/**
 * BabApps #469, review G06B1-R1-M1: whether to tell the user that an app call handed over at its start was not recorded is decided
 * at the call's END, never at the end of the hand-off's 3 s wait.
 *
 * The hand-off leaves a pending marker ("an app call at start, not yet proven taken"). At the call's end (the phone state's IDLE)
 * the notice is posted only when all of these hold:
 * - the app-call recorder never opened a capture for this call ([VoipArmState.Marks.recordingAtMs], at any time, also after 3 s);
 * - the user's rules say this call is recorded: no per-app rule or switch excluded it, and the settings record or offer app calls;
 * - the app-call path did not tell the user about it itself (its own missed-call notice, its not-ready report, its "Ask me" prompt).
 * - it was a call at all: a call-only capture ([CallEvidence], issue #29) was seen during it, or the evidence could not be read
 *   (review R2-M1). Sampled on every hand-off wait turn, then once a second until the call ends. An app that captures with plain MIC,
 *   or opens its capture late, gets no notice: the #29 trade, a missing warning and never a missing recording.
 *
 * Every other end is one always-on line and no notice. When the detector still holds the call at IDLE, the decision waits until it
 * lets go ([onReceiverLetGo]), so a start still being decided is never judged half-way.
 *
 * In-process only: a process killed between the hand-off and the call's end loses the marker, and with it the notice. The hand-off's
 * own line ("#469 hand-off not proven ...") is already in the always-on log by then.
 */
object AppCallMissWatch {

    /**
     * One hand-off waiting for its call's end. [token] is this hand-off's own number (never a time, so two hand-offs in the same
     * millisecond stay apart); [reason] is its cause, once known (null while it still waits).
     */
    private data class Pending(
        val token: Long,
        val context: Context,
        val sinceMs: Long,
        val reason: String?,
        val idleAtMs: Long?,
        val evidence: Samples = Samples(),
        val callSeq: Long = 0L,
        val callEndedBefore: Boolean = false,
    )

    /**
     * What the call-evidence samples showed (review R2-M1, issue #29's [CallEvidence]): any call-only capture seen, any sample that
     * could not be read, how many were taken, and (review R3-M1) WHEN: the last read's time and the longest stretch without one.
     * Sampled DURING the call, because at its end the capture is already closed. [noReader]: the repeating read never ran.
     */
    private data class Samples(
        val seen: Boolean = false,
        val unreadable: Boolean = false,
        val taken: Int = 0,
        val lastAtMs: Long? = null,
        val maxGapMs: Long = 0L,
        val noReader: Boolean = false,
    ) {
        /** One read taken at [atMs]; the first one's gap is measured from the hand-off's start [sinceMs]. */
        fun with(sources: List<Int>?, atMs: Long, sinceMs: Long): Samples = copy(
            seen = seen || CallEvidence.corroboratesCall(sources),
            unreadable = unreadable || sources == null,
            taken = taken + 1,
            lastAtMs = atMs,
            maxGapMs = maxOf(maxGapMs, atMs - (lastAtMs ?: sinceMs)),
        )

        /**
         * Seen once is a call. A read that failed, or none taken, is UNREADABLE. A history with a hole is INCOMPLETE (R3-M1): no reader
         * ran, or more than [MAX_EVIDENCE_GAP_MS] passed without a read (a frozen process, a stalled loop), including up to [endMs].
         * Only a complete, gap-free, clean history is NONE. Missing evidence is unknown, never "clean".
         */
        fun summary(endMs: Long): Pair<Evidence, String?> {
            val gap = maxOf(maxGapMs, lastAtMs?.let { endMs - it } ?: 0L)
            return when {
                seen -> Evidence.SEEN to null
                unreadable || taken == 0 -> Evidence.UNREADABLE to null
                noReader -> Evidence.INCOMPLETE to "no reader"
                gap > MAX_EVIDENCE_GAP_MS -> Evidence.INCOMPLETE to "gap $gap ms"
                else -> Evidence.NONE to null
            }
        }
    }

    /** The call evidence at the decision. */
    enum class Evidence {
        /** A call-only capture (VOICE_COMMUNICATION, VOICE_CALL, UPLINK, DOWNLINK) was seen during the call: it was answered. */
        SEEN,

        /** Every read worked and none showed a call-only capture: an unanswered ring-out (or an app capturing with plain MIC). */
        NONE,

        /** A read failed, or none was taken: not known, so the user is told (a missing warning only when evidence says so). */
        UNREADABLE,

        /** The reads did not cover the call (a gap, or no repeating reader): not known, so the user is told (R3-M1). */
        INCOMPLETE,
    }

    enum class Verdict {
        /** The app-call recorder opened a capture after all: logged, no notice. */
        TAKEN_LATE,

        /** The user's own rule (an app switched off, an ignored caller, a master or app-call switch) kept it from being recorded. */
        EXCLUDED_BY_RULE,

        /** The user's settings neither record nor offer app calls (read at the call's end). */
        SETTINGS_DO_NOT_RECORD,

        /** The app-call path told the user itself (its own notice, its not-ready report, the prompt). No second notice. */
        RECEIVER_TOLD,

        /** The call ended before the hand-off's own wait was over: under 3 s, too short to judge (the recorder's own rule). */
        TOO_SHORT,

        /** No call-only capture was ever seen during the call: an unanswered ring-out, not a missed call (issue #29). No notice. */
        NO_CALL_EVIDENCE,

        /** The call's IDLE came before the hand-off began (its START was handled after the call ended). No notice. */
        ENDED_BEFORE_HAND_OFF,

        /** Nothing took the call and nobody told the user: the notice. */
        TELL,
    }

    data class Decision(val verdict: Verdict, val afterMs: Long?, val evidence: Evidence = Evidence.UNREADABLE, val incomplete: String? = null)

    /** Below this, a call that ended is not reported (the same 3 s as the hand-off's wait and the recorder's own rule). */
    const val TOO_SHORT_MS = AppCallHandOff.PROOF_WAIT_MS

    /**
     * The decision, from the stamps alone. [sinceMs] is when the hand-off began; a stamp counts only at or after it, so an earlier
     * call's stamps never decide this one.
     */
    fun decide(
        sinceMs: Long,
        endMs: Long,
        marks: VoipArmState.Marks,
        settingsRecord: Boolean,
        evidence: Evidence = Evidence.UNREADABLE,
        incomplete: String? = null,
    ): Decision {
        fun after(at: Long?): Long? = at?.takeIf { it >= sinceMs }?.let { it - sinceMs }
        after(marks.recordingAtMs)?.let { return Decision(Verdict.TAKEN_LATE, it) }
        after(marks.excludedAtMs)?.let { return Decision(Verdict.EXCLUDED_BY_RULE, it) }
        if (!settingsRecord) return Decision(Verdict.SETTINGS_DO_NOT_RECORD, null)
        after(marks.receiverToldAtMs)?.let { return Decision(Verdict.RECEIVER_TOLD, it) }
        if (endMs - sinceMs < TOO_SHORT_MS) return Decision(Verdict.TOO_SHORT, endMs - sinceMs)
        if (evidence == Evidence.NONE) return Decision(Verdict.NO_CALL_EVIDENCE, null, evidence)
        return Decision(Verdict.TELL, null, evidence, incomplete)
    }

    private val lock = Any()
    private var pending: Pending? = null
    private var lastToken = 0L

    /**
     * Review R2-L1: the phone call the marker belongs to. [callSeq] counts calls as the phone state opens them (the first RINGING or
     * OFFHOOK after an IDLE); a marker is decided only by its own call's IDLE, never by a later call's.
     */
    private var callSeq = 0L
    private var callOpen = false

    private val postNotice: (Context) -> Unit = { context ->
        RecordingNotificationHelper(context).showErrorNotification(
            LocalizedContext.of(context).getString(R.string.voip_missed_handoff_not_taken),
        )
    }

    /** Posts the notice; replaced in tests only. */
    @Volatile
    internal var tell: (Context) -> Unit = postNotice

    /** One call-evidence read (one AudioService binder call); null when it cannot be read. Replaced in tests only. */
    @Volatile
    internal var readEvidence: (Context) -> List<Int>? = CallEvidence::activeCaptureSources

    /** How often the evidence is read after the hand-off's wait, until the call ends. */
    const val EVIDENCE_EVERY_MS = 1_000L

    /** Longer than this without a read (2.5 x the 1 s pace) and the history has a hole: INCOMPLETE, told (R3-M1). */
    const val MAX_EVIDENCE_GAP_MS = 2_500L

    /** Hard cap of the repeating read (R3-L1): a call whose IDLE never arrives does not read forever. */
    const val MAX_SAMPLING_MS = 4L * 60L * 60L * 1_000L

    /** The read clock (elapsedRealtime, the same as the hand-off's start and the call's end). Replaced in tests only. */
    @Volatile
    internal var clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    /**
     * Starts a repeating read on the call-session manager's scope (its owner: the calls' phone state, process-long; threading
     * policy, no thread of its own) and returns its cancel. Registered by the manager when it is created; null before that, when the
     * evidence is read only on the hand-off's wait turns (said in the line). Replaced in tests.
     */
    @Volatile
    internal var sampleEvery: ((Long, Runnable) -> (() -> Unit))? = null

    /** The cancel of the running repeating read, under [lock]; null when none runs. */
    private var stopSampling: (() -> Unit)? = null

    /** Stops the repeating read (under [lock]). */
    private fun stopSamplingLocked() {
        stopSampling?.let { runCatching { it() } }
        stopSampling = null
    }

    /**
     * One evidence read for the hand-off [token], from any thread except main: a hand-off wait turn (IO) or the repeating read. Only
     * while that hand-off's call is not over; the binder read runs outside the lock.
     */
    fun sample(token: Long) {
        var capped: Context? = null
        val context = synchronized(lock) {
            val p = pending?.takeIf { it.token == token && it.idleAtMs == null } ?: return
            if (clock() - p.sinceMs > MAX_SAMPLING_MS) {
                // R3-L1: the cap. The reads stop; the hole that follows makes the history INCOMPLETE (told), never "clean".
                if (stopSampling != null) capped = p.context
                stopSamplingLocked()
                null
            } else {
                p.context
            }
        }
        capped?.let { CallEndLog.record(it, "#469 the call-evidence reads stopped at their ${MAX_SAMPLING_MS / 3_600_000L} h cap (R3-L1)") }
        context ?: return
        val sources = readEvidence(context)
        val at = clock()
        synchronized(lock) {
            val p = pending?.takeIf { it.token == token && it.idleAtMs == null } ?: return
            pending = p.copy(evidence = p.evidence.with(sources, at, p.sinceMs))
        }
    }

    /** A hand-off began for a START that looked like an app call. Main thread (the service's start). Returns its token. */
    fun onHandOffStarted(context: Context, atMs: Long): Long {
        var token = 0L
        val dropped = synchronized(lock) {
            val old = pending
            stopSamplingLocked()
            token = ++lastToken
            // No call seen yet (callSeq 0): this process never got the call's phone state, so its next IDLE is taken as this call's.
            pending = Pending(
                token, context.applicationContext, atMs, reason = null, idleAtMs = null,
                callSeq = callSeq, callEndedBefore = callSeq != 0L && !callOpen,
            )
            old
        }
        if (dropped != null) {
            CallEndLog.record(context, "#469 an earlier hand-off never saw its call's end; it is dropped undecided (a new hand-off began)")
        }
        return token
    }

    /**
     * The hand-off with [token] ended its wait. Proven: nothing to decide later. Not proven or stopped: the decision waits for
     * the call's end. A marker of another hand-off (or one already decided) is left alone.
     */
    fun onHandOffEnded(token: Long, outcome: AppCallHandOff.Outcome) {
        var endedBefore: Pending? = null
        var noRepeat: Context? = null
        synchronized(lock) {
            val p = pending?.takeIf { it.token == token } ?: return
            if (outcome is AppCallHandOff.Outcome.Proven) {
                pending = null
                return
            }
            val now = if (outcome is AppCallHandOff.Outcome.NotProven) p.copy(reason = outcome.reason) else p
            if (now.callEndedBefore) {
                // R2-L1: its call ended before the hand-off began; no later call's IDLE may decide it.
                pending = null
                endedBefore = now
                return@synchronized
            }
            stopSamplingLocked()
            if (now.idleAtMs != null) {
                // R3-L1: the call already ended (its decision waits for the detector): never start reading after the end.
                pending = now
                return
            }
            // R2-M1: keep reading the call evidence, once a second, until the call ends (IDLE stops it).
            stopSampling = sampleEvery?.invoke(EVIDENCE_EVERY_MS, Runnable { sample(token) })
            if (stopSampling == null) {
                noRepeat = now.context
                pending = now.copy(evidence = now.evidence.copy(noReader = true))   // R3-M1: the history cannot cover the call
            } else {
                pending = now
            }
        }
        noRepeat?.let {
            CallEndLog.record(it, "#469 hand-off: no call-session owner to read the call evidence after the wait; the evidence is incomplete (told at the end)")
        }
        endedBefore?.let { CallEndLog.record(it.context, line(Decision(Verdict.ENDED_BEFORE_HAND_OFF, null), it.reason)) }
    }

    /**
     * The phone state left IDLE (RINGING or OFFHOOK). The first such state after an IDLE opens a new call; a marker of an earlier
     * call that its own IDLE never decided is dropped with a line (R2-L1). Main thread (the phone-state broadcast).
     */
    fun onPhoneNonIdle(context: Context) {
        val dropped = synchronized(lock) {
            if (callOpen) return
            callOpen = true
            callSeq++
            // A marker of an earlier call, or one made when no call was known yet (callSeq 0), is never this new call's.
            pending?.takeIf { it.idleAtMs == null && it.callSeq != callSeq }?.also {
                pending = null
                stopSamplingLocked()
            }
        }
        if (dropped != null) {
            CallEndLog.record(context, "#469 a hand-off marker of an earlier call was never decided by that call's end; dropped undecided (R2-L1)")
        }
    }

    /**
     * The phone state went IDLE: the call is over. Decided now, unless the detector still holds an armed call, in which case the
     * decision waits for it to let go. Called on the main thread (the phone-state broadcast).
     */
    fun onPhoneIdle(
        context: Context,
        nowMs: Long = android.os.SystemClock.elapsedRealtime(),
        arm: VoipArmState.Snapshot = VoipArmState.snapshot(),
    ) {
        var waits = false
        var foreign = false
        val due = synchronized(lock) {
            stopSamplingLocked()   // the call is over: its evidence is what was seen during it
            val endingCall = callSeq
            callOpen = false
            val p = pending ?: return
            if (p.idleAtMs == null && p.callSeq != 0L && p.callSeq != endingCall) {
                // R2-L1: another call's IDLE never decides this marker.
                pending = null
                foreign = true
                return@synchronized null
            }
            if (arm.phase == VoipArmState.Phase.ARMED) {
                pending = p.copy(idleAtMs = nowMs)
                waits = true
                null
            } else {
                pending = null
                p
            }
        }
        if (foreign) {
            CallEndLog.record(context, "#469 a hand-off marker of an earlier call was never decided by that call's end; dropped undecided (R2-L1)")
            return
        }
        if (waits) {
            CallEndLog.record(context, "#469 call end: the app-call detector still holds the call; decided when it lets go")
            return
        }
        due?.let { conclude(it, nowMs) }
    }

    /** The detector let go of its call (from [VoipArmState]). A decision that waited for it runs now; otherwise nothing. */
    internal fun onReceiverLetGo() {
        val due = synchronized(lock) {
            stopSamplingLocked()   // R3-L1: the detector let go; no read outlives that
            val p = pending ?: return
            if (p.idleAtMs == null) return
            pending = null
            p
        }
        conclude(due, due.idleAtMs ?: return)
    }

    private fun conclude(p: Pending, endMs: Long) {
        val context = p.context
        val settingsRecord = runCatching {
            val prefs = AppPreferences(context)
            AppCallHandOff.shouldHaveBeenRecorded(
                recordingAllowed = prefs.getRecordingState().isRecordingAllowed,
                voipEnabled = prefs.isVoipRecordingEnabled(),
                autoStart = prefs.isVoipAutoStartEnabled(),
            )
        }
        // Unreadable settings are not "the user said no": decided as if they record (checklist 1), and said so.
        val unreadable = settingsRecord.isFailure
        val (evidence, incomplete) = p.evidence.summary(endMs)
        val d = decide(p.sinceMs, endMs, VoipArmState.marks(), settingsRecord.getOrDefault(true), evidence, incomplete)
        CallEndLog.record(context, line(d, p.reason) + if (unreadable) " (the settings could not be read; taken as recording)" else "")
        if (d.verdict != Verdict.TELL) return
        runCatching { tell(context) }
            .onFailure { CallEndLog.record(context, "#469 could not post the missed-app-call notice: ${CallEndLog.describe(it)}") }
    }

    private fun line(d: Decision, reason: String?): String = when (d.verdict) {
        Verdict.TAKEN_LATE -> "#469 app-call recorder took the call after ${d.afterMs} ms; no notice"
        Verdict.EXCLUDED_BY_RULE -> "#469 call end: the user's own rule kept this app call from being recorded (after ${d.afterMs} ms); logged only, no notice"
        Verdict.SETTINGS_DO_NOT_RECORD -> "#469 call end: the user's settings do not record this app call; no notice"
        Verdict.RECEIVER_TOLD -> "#469 call end: the app-call path reported this call itself (after ${d.afterMs} ms); no second notice"
        Verdict.TOO_SHORT -> "#469 call end: the call ended ${d.afterMs} ms after the hand-off began, under ${TOO_SHORT_MS} ms; no notice"
        Verdict.ENDED_BEFORE_HAND_OFF -> "#469 call end: the call had already ended when the hand-off began (${reason ?: "no reason yet"}); no notice"
        Verdict.NO_CALL_EVIDENCE -> "#469 no notice: unanswered (no call capture seen)"
        Verdict.TELL -> if (d.evidence == Evidence.INCOMPLETE) {
            "#469 notice: evidence incomplete (${d.incomplete}); no app-call recorder took this call (${reason ?: "the hand-off had not finished"})"
        } else {
            "#469 call end: no app-call recorder took this call (${reason ?: "the hand-off had not finished"}); the user is told (" +
                (if (d.evidence == Evidence.SEEN) "call capture seen" else "evidence unreadable") + ")"
        }
    }

    /** Test hook: no marker, the real notice. */
    internal fun resetForTest() {
        synchronized(lock) {
            pending = null
            stopSamplingLocked()
            callSeq = 0L
            callOpen = false
        }
        tell = postNotice
        readEvidence = CallEvidence::activeCaptureSources
        sampleEvery = null
        clock = { android.os.SystemClock.elapsedRealtime() }
    }
}
