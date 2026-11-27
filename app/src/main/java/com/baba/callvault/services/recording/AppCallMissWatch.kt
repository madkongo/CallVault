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
    private data class Pending(val token: Long, val context: Context, val sinceMs: Long, val reason: String?, val idleAtMs: Long?)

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

        /** Nothing took the call and nobody told the user: the notice. */
        TELL,
    }

    data class Decision(val verdict: Verdict, val afterMs: Long?)

    /** Below this, a call that ended is not reported (the same 3 s as the hand-off's wait and the recorder's own rule). */
    const val TOO_SHORT_MS = AppCallHandOff.PROOF_WAIT_MS

    /**
     * The decision, from the stamps alone. [sinceMs] is when the hand-off began; a stamp counts only at or after it, so an earlier
     * call's stamps never decide this one.
     */
    fun decide(sinceMs: Long, endMs: Long, marks: VoipArmState.Marks, settingsRecord: Boolean): Decision {
        fun after(at: Long?): Long? = at?.takeIf { it >= sinceMs }?.let { it - sinceMs }
        after(marks.recordingAtMs)?.let { return Decision(Verdict.TAKEN_LATE, it) }
        after(marks.excludedAtMs)?.let { return Decision(Verdict.EXCLUDED_BY_RULE, it) }
        if (!settingsRecord) return Decision(Verdict.SETTINGS_DO_NOT_RECORD, null)
        after(marks.receiverToldAtMs)?.let { return Decision(Verdict.RECEIVER_TOLD, it) }
        if (endMs - sinceMs < TOO_SHORT_MS) return Decision(Verdict.TOO_SHORT, endMs - sinceMs)
        return Decision(Verdict.TELL, null)
    }

    private val lock = Any()
    private var pending: Pending? = null
    private var lastToken = 0L

    private val postNotice: (Context) -> Unit = { context ->
        RecordingNotificationHelper(context).showErrorNotification(
            LocalizedContext.of(context).getString(R.string.voip_missed_handoff_not_taken),
        )
    }

    /** Posts the notice; replaced in tests only. */
    @Volatile
    internal var tell: (Context) -> Unit = postNotice

    /** A hand-off began for a START that looked like an app call. Main thread (the service's start). Returns its token. */
    fun onHandOffStarted(context: Context, atMs: Long): Long {
        var token = 0L
        val dropped = synchronized(lock) {
            val old = pending
            token = ++lastToken
            pending = Pending(token, context.applicationContext, atMs, reason = null, idleAtMs = null)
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
        synchronized(lock) {
            val p = pending?.takeIf { it.token == token } ?: return
            pending = when (outcome) {
                is AppCallHandOff.Outcome.Proven -> null
                is AppCallHandOff.Outcome.NotProven -> p.copy(reason = outcome.reason)
                is AppCallHandOff.Outcome.Stopped -> p
            }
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
        val due = synchronized(lock) {
            val p = pending ?: return
            if (arm.phase == VoipArmState.Phase.ARMED) {
                pending = p.copy(idleAtMs = nowMs)
                waits = true
                null
            } else {
                pending = null
                p
            }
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
        val d = decide(p.sinceMs, endMs, VoipArmState.marks(), settingsRecord.getOrDefault(true))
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
        Verdict.TELL -> "#469 call end: no app-call recorder took this call (${reason ?: "the hand-off had not finished"}); the user is told"
    }

    /** Test hook: no marker, the real notice. */
    internal fun resetForTest() {
        synchronized(lock) { pending = null }
        tell = postNotice
    }
}
