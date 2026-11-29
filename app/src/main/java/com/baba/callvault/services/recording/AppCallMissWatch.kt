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
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.VoipLines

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
        val reason: AppCallHandOff.NotProvenWhy?,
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
        fun summary(endMs: Long): Pair<Evidence, Incomplete?> {
            val gap = maxOf(maxGapMs, lastAtMs?.let { endMs - it } ?: 0L)
            return when {
                seen -> Evidence.SEEN to null
                unreadable || taken == 0 -> Evidence.UNREADABLE to null
                noReader -> Evidence.INCOMPLETE to Incomplete.NoReader
                gap > MAX_EVIDENCE_GAP_MS -> Evidence.INCOMPLETE to Incomplete.Gap(gap)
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

    /** Why the call evidence has a hole (#484 R2: a closed set, so the always-on line takes no free text). */
    sealed interface Incomplete {
        /** No repeating reader ran. */
        data object NoReader : Incomplete

        /** More than [MAX_EVIDENCE_GAP_MS] passed without a read. */
        data class Gap(val ms: Long) : Incomplete

        /** The process restarted during the call: the in-memory evidence was lost with it. */
        data object Restarted : Incomplete
    }

    data class Decision(val verdict: Verdict, val afterMs: Long?, val evidence: Evidence = Evidence.UNREADABLE, val incomplete: Incomplete? = null)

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
        incomplete: Incomplete? = null,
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

    // ---- Round 4b: the marker on disk (HandOffRecordStore), so a restart during the call is still told. ----

    /** Drawn once per process: a record from another process (a restart, a reboot) is told apart from this one's. */
    @Volatile
    private var processId = kotlin.random.Random.nextLong()

    /** A leftover record older than this is stale: cleared with a line, no notice. */
    const val STALE_RECORD_MS = 24L * 60L * 60L * 1_000L

    /** Two clocks agreeing within this mean the record is from this boot (its elapsedRealtime can be compared). */
    private const val SAME_BOOT_SLACK_MS = 60_000L


    /** Runs disk work off the main thread: the call-session manager's IO scope, registered by it; inline when unset (tests). */
    @Volatile
    internal var io: ((() -> Unit) -> Unit)? = null

    /** Wall clock, for the record's age. Replaced in tests only. */
    @Volatile
    internal var wallClock: () -> Long = { System.currentTimeMillis() }

    /** Whether a phone call is up now (the device call state); at a process start a record is left for the IDLE while it is. */
    @Volatile
    internal var callUp: (Context) -> Boolean = { ctx -> deviceCallUp(ctx) }

    private fun deviceCallUp(ctx: Context): Boolean = run {
        runCatching {
            @Suppress("DEPRECATION")
            ctx.getSystemService(android.telephony.TelephonyManager::class.java)?.callState != android.telephony.TelephonyManager.CALL_STATE_IDLE
        }.getOrDefault(false)
    }

    private fun runIo(block: () -> Unit) {
        val runner = io
        if (runner == null) runCatching(block) else runner { runCatching(block) }
    }

    /**
     * Writes the record of hand-off [token] BEFORE its wait begins. Called on the hand-off's IO coroutine, never on main. A failed
     * write is said: a restart during this call would then not be told.
     */
    fun persistStarted(context: Context, token: Long, sinceMs: Long) {
        // R4-L1: a record from an earlier call is never silently overwritten: decided first (a gone process's: the notice).
        runCatching { checkLeftover(context, atStart = false) }
            .onFailure { CallEndLog.record(context, SafeLine.of(VoipLines.MISS_RECORD_CHECK_FAILED, Arg.failure(it))) }
        val ok = runCatching {
            HandOffRecordStore(context).write(HandOffRecordStore.Record(token, processId, sinceMs, wallClock()))
        }.getOrDefault(false)
        if (!ok) CallEndLog.record(context, SafeLine.of(VoipLines.MISS_RECORD_WRITE_FAILED))
    }

    /** Clears this process's record of [token] once it is decided (or dropped). Off main. */
    private fun forget(context: Context, token: Long) {
        val pid = processId
        runIo { HandOffRecordStore(context).clearIf(token, pid) }
    }

    /**
     * A leftover record: at every main-process start ([atStart], on the app-start thread) and at every IDLE (on the call-session
     * manager's IO scope). Never on main.
     * - this process's own record whose marker is gone (decided here, cleared late): cleared quietly;
     * - older than [STALE_RECORD_MS]: cleared, a line, no notice;
     * - at a start while a phone call is still up: left for that call's IDLE;
     * - otherwise its call ended in a process that is gone: decided as unknown, so the notice, "#469 notice: process restarted
     *   during the call" (unless a stamp of this boot or the user's settings decide it otherwise), then cleared.
     */
    fun checkLeftover(context: Context, atStart: Boolean) {
        val store = HandOffRecordStore(context)
        val r = runCatching { store.read() }.getOrNull() ?: return
        if (r.processId == processId) {
            val live = synchronized(lock) { pending?.token == r.token }
            if (!live) store.clearIf(r.token, r.processId)
            return
        }
        val wallNow = wallClock()
        val age = wallNow - r.wallMs
        if (age > STALE_RECORD_MS || age < 0) {
            store.clear()
            CallEndLog.record(context, SafeLine.of(VoipLines.MISS_RECORD_STALE))
            return
        }
        if (atStart && callUp(context)) {
            CallEndLog.record(context, SafeLine.of(VoipLines.MISS_RECORD_GONE_PROCESS))
            return
        }
        val now = clock()
        val sameBoot = now >= r.sinceElapsedMs && kotlin.math.abs((now - r.sinceElapsedMs) - age) < SAME_BOOT_SLACK_MS
        // Another boot: its elapsed stamps cannot be compared, so none count, and its length is unknown (never "too short").
        val since = if (sameBoot) r.sinceElapsedMs else Long.MAX_VALUE - TOO_SHORT_MS
        val end = if (sameBoot) now else Long.MAX_VALUE
        finish(context, since, end, reason = null, evidence = Evidence.INCOMPLETE, incomplete = Incomplete.Restarted)
        store.clear()
    }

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
        capped?.let { CallEndLog.record(it, SafeLine.of(VoipLines.MISS_SAMPLING_CAP, Arg.count((MAX_SAMPLING_MS / 3_600_000L).toInt()))) }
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
            CallEndLog.record(context, SafeLine.of(VoipLines.MISS_EARLIER_NEVER_SAW_END))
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
                forget(p.context, token)
                return
            }
            val now = if (outcome is AppCallHandOff.Outcome.NotProven) p.copy(reason = outcome.why) else p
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
            CallEndLog.record(it, SafeLine.of(VoipLines.MISS_NO_SESSION_OWNER))
        }
        endedBefore?.let {
            CallEndLog.record(it.context, line(Decision(Verdict.ENDED_BEFORE_HAND_OFF, null), it.reason))
            forget(it.context, it.token)
        }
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
            CallEndLog.record(context, SafeLine.of(VoipLines.MISS_MARKER_DROPPED))
            forget(context, dropped.token)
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
        var foreign: Long? = null
        val due = synchronized(lock) {
            stopSamplingLocked()   // the call is over: its evidence is what was seen during it
            val endingCall = callSeq
            callOpen = false
            val p = pending ?: return
            if (p.idleAtMs == null && p.callSeq != 0L && p.callSeq != endingCall) {
                // R2-L1: another call's IDLE never decides this marker.
                pending = null
                foreign = p.token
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
        foreign?.let {
            CallEndLog.record(context, SafeLine.of(VoipLines.MISS_MARKER_DROPPED))
            forget(context, it)
            return
        }
        if (waits) {
            CallEndLog.record(context, SafeLine.of(VoipLines.MISS_DETECTOR_HOLDS))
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
        val (evidence, incomplete) = p.evidence.summary(endMs)
        finish(p.context, p.sinceMs, endMs, p.reason, evidence, incomplete)
        forget(p.context, p.token)
    }

    private fun finish(context: Context, sinceMs: Long, endMs: Long, reason: AppCallHandOff.NotProvenWhy?, evidence: Evidence, incomplete: Incomplete?) {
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
        val d = decide(sinceMs, endMs, VoipArmState.marks(), settingsRecord.getOrDefault(true), evidence, incomplete)
        val restarted = if (incomplete == Incomplete.Restarted && d.verdict != Verdict.TELL) VoipLines.MISS_RESTARTED_SUFFIX else CallLines.WORD_EMPTY
        val unreadableSuffix = if (unreadable) VoipLines.MISS_SETTINGS_UNREADABLE_SUFFIX else CallLines.WORD_EMPTY
        CallEndLog.record(context, SafeLine.of(VoipLines.MISS_FINISH, Arg.line(line(d, reason)), Arg.line(SafeLine.of(restarted)), Arg.line(SafeLine.of(unreadableSuffix))))
        if (d.verdict != Verdict.TELL) return
        runCatching { tell(context) }
            .onFailure { CallEndLog.record(context, SafeLine.of(VoipLines.MISS_NOTICE_POST_FAILED, Arg.failure(it))) }
    }

    private fun line(d: Decision, reason: AppCallHandOff.NotProvenWhy?): SafeLine {
        fun ms(v: Long?): Arg = v?.let { Arg.ms(it) } ?: Arg.line(SafeLine.of(CallLines.WORD_NULL))
        val why = Arg.line(SafeLine.of(reason?.let { AppCallHandOff.whyTemplate(it) } ?: VoipLines.MISS_WORD_NOT_FINISHED))
        return when (d.verdict) {
            Verdict.TAKEN_LATE -> SafeLine.of(VoipLines.MISS_TAKEN_LATE, ms(d.afterMs))
            Verdict.EXCLUDED_BY_RULE -> SafeLine.of(VoipLines.MISS_EXCLUDED_BY_RULE, ms(d.afterMs))
            Verdict.SETTINGS_DO_NOT_RECORD -> SafeLine.of(VoipLines.MISS_SETTINGS_DO_NOT_RECORD)
            Verdict.RECEIVER_TOLD -> SafeLine.of(VoipLines.MISS_RECEIVER_TOLD, ms(d.afterMs))
            Verdict.TOO_SHORT -> SafeLine.of(VoipLines.MISS_TOO_SHORT, ms(d.afterMs), Arg.ms(TOO_SHORT_MS))
            Verdict.ENDED_BEFORE_HAND_OFF -> SafeLine.of(
                VoipLines.MISS_ENDED_BEFORE_HAND_OFF,
                Arg.line(SafeLine.of(reason?.let { AppCallHandOff.whyTemplate(it) } ?: VoipLines.MISS_WORD_NO_REASON_YET)),
            )
            Verdict.NO_CALL_EVIDENCE -> SafeLine.of(VoipLines.MISS_NO_CALL_EVIDENCE)
            Verdict.TELL -> when {
                d.incomplete == Incomplete.Restarted -> SafeLine.of(VoipLines.MISS_TELL_RESTARTED, Arg.line(SafeLine.of(VoipLines.MISS_WORD_RESTARTED)))
                d.evidence == Evidence.INCOMPLETE -> SafeLine.of(VoipLines.MISS_TELL_INCOMPLETE, Arg.line(incompleteWord(d.incomplete)), why)
                else -> SafeLine.of(
                    VoipLines.MISS_TELL, why,
                    Arg.line(SafeLine.of(if (d.evidence == Evidence.SEEN) VoipLines.MISS_WORD_CAPTURE_SEEN else VoipLines.MISS_WORD_EVIDENCE_UNREADABLE)),
                )
            }
        }
    }

    /** The hole's words. A null hole on an INCOMPLETE verdict cannot happen (summary sets both), and reads as "null" as it always did. */
    private fun incompleteWord(incomplete: Incomplete?): SafeLine = when (incomplete) {
        Incomplete.NoReader -> SafeLine.of(VoipLines.MISS_WORD_NO_READER)
        is Incomplete.Gap -> SafeLine.of(VoipLines.MISS_WORD_GAP, Arg.ms(incomplete.ms))
        Incomplete.Restarted -> SafeLine.of(VoipLines.MISS_WORD_RESTARTED)
        null -> SafeLine.of(CallLines.WORD_NULL)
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
        io = null
        wallClock = { System.currentTimeMillis() }
        callUp = { ctx -> deviceCallUp(ctx) }
    }

    /** Test hook: the process is gone and a new one starts (the in-memory marker is lost; the record on disk stays). */
    internal fun simulateRestartForTest() {
        resetForTest()
        processId = kotlin.random.Random.nextLong()
    }
}
