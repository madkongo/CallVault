/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.LibraryWords
import com.baba.callvault.data.calls.CallSim
import com.baba.callvault.data.calls.SimCard
import com.baba.callvault.data.calls.SimCards
import com.baba.callvault.data.calls.SimChoice
import com.baba.callvault.data.calls.SimHit
import com.baba.callvault.data.calls.SimId
import com.baba.callvault.data.calls.SimLabels
import com.baba.callvault.data.calls.SimMatch
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.delay

/**
 * "Transcribe after each call" limited to one SIM (issue #81).
 *
 * Asked by [TranscriptionWorker] at the start of an after-call run, before its run gate, so the wait for the
 * call-log row happens on the worker's thread: never on Main, in the call-end finalisation that queued the run,
 * or while holding the gate. The SIM comes from the
 * call log, the same way the opt-in SIM label does, and it is read whether or not that label is turned on.
 * Android writes the call-log row only after the call ends
 * ([CallLog.Calls](https://developer.android.com/reference/android/provider/CallLog.Calls)), so this waits briefly
 * for the row of THIS call. A previous call is not used.
 *
 * Anything uncertain transcribes, as "All SIMs" would: an unknown SIM, a chosen SIM that is not in the phone now
 * (eSIM re-downloaded, card swapped, settings imported from another phone), or any failure reading the SIMs or
 * the call log. Each of those is logged. A recording is never deleted from here.
 *
 * App calls are left alone: they are not in the call log, and a phone call at the same minute must not lend
 * them its SIM.
 */
object AfterCallSimGate {

    private const val TAG = "CV:AfterCallSim"

    /** A few tries while Android writes the call-log row, then give up and transcribe. */
    private const val ATTEMPTS = 8
    private const val RETRY_MS = 500L

    /** Where the SIMs and the call-log row come from; replaced in tests. */
    internal interface Sources {
        fun cards(context: Context): List<SimCard>
        fun canReadCallLog(context: Context): Boolean
        /** This call's call-log account, or null when its row is not there (yet). One read, no wait. */
        fun callAt(context: Context, startedAt: Long, allowRingTime: Boolean): CallSim?
        /** The recording's DECLARED container length in ms, or null when it is not declared or cannot be read (§3.8). */
        suspend fun recordingLengthMs(context: Context, displayName: String): Long? = null
        /** The merged-away originals (the shared [com.baba.callvault.data.recordings.SupersededOriginals] predicate); null = unread. */
        suspend fun supersededNames(context: Context): Set<String>? = emptySet()
    }

    internal object AndroidSources : Sources {
        override fun cards(context: Context): List<SimCard> =
            SimCards.list(context, context.getString(R.string.sim_label_word))
        override fun canReadCallLog(context: Context): Boolean =
            com.baba.callvault.system.permissions.PermissionChecks.hasCallLogPermission(context)
        override fun callAt(context: Context, startedAt: Long, allowRingTime: Boolean): CallSim? =
            SimLabels.forJustEnded(context, startedAt, context.getString(R.string.sim_label_word), allowRingTime)
        override suspend fun supersededNames(context: Context): Set<String>? =
            com.baba.callvault.data.recordings.SupersededOriginals.namesOrNull(context)

        override suspend fun recordingLengthMs(context: Context, displayName: String): Long? {
            val uri = com.baba.callvault.utils.runCatchingSuspend { com.baba.callvault.data.recordings.RecordingCatalog.all(context) }
                .getOrNull()?.firstOrNull { it.displayName == displayName }?.localUri ?: return null
            return com.baba.callvault.utils.runCatchingSuspend { AudioDecoder.length(context, android.net.Uri.parse(uri)) }.getOrNull()
                ?.takeIf { it.declared && it.ms > 0L }?.ms
        }
    }

    @androidx.annotation.VisibleForTesting
    internal var sources: Sources = AndroidSources

    /** Why a call was or was not transcribed. Only [OTHER] skips. */
    internal enum class Verdict(val skip: Boolean) {
        ALL(false),
        CHOSEN_ABSENT(false),
        CHOSEN(false),
        UNKNOWN(false),
        OTHER(true),
        /** A merged-away original: the merged recording is the one transcribed, never this one. */
        SUPERSEDED(true),
    }

    /**
     * True when this after-call run should not transcribe [displayName]. Never throws: a failure reads as
     * "All SIMs" (transcribe) and is logged. The file name is not logged.
     */
    suspend fun skipTranscription(context: Context, displayName: String, workId: java.util.UUID? = null): Boolean =
        runCatching { evaluate(context, displayName, workId).verdict.skip }
            .onFailure {
                if (it is kotlin.coroutines.cancellation.CancellationException) throw it
                AppLogger.w(TAG, "SIM check failed; transcribing as for all SIMs: ${it.javaClass.simpleName}: ${it.message}")
            }
            .getOrDefault(false)

    /** Why the SIM rule transcribed or skipped; logged, and read by tests. */
    internal enum class Reason { SUPERSEDED, ALL_SIMS, NOT_AFTER_CALL_MODE, CHOSEN_ABSENT, NO_CALL_LOG_PERMISSION, APP_CALL, NO_START_TIME, NO_ROW, ROW_WITHOUT_ACCOUNT, UNRECOGNISED_ACCOUNT, RING_TIME_ONLY, ZERO_DURATION_ROW, CHOSEN, OTHER }

    internal data class Outcome(val verdict: Verdict, val reason: Reason)

    /**
     * The verdict for [displayName]. With [workId] (the after-call work request), a full verdict is cached as `sim:<id>`
     * and reused on that request's later attempts (§3.8.1), so the call-log wait happens once per work; it is cleared with
     * the request's deferral entry. UNKNOWN(NO_ROW) is never reused: the row may be written by the next attempt.
     */
    internal suspend fun evaluate(context: Context, displayName: String, workId: java.util.UUID? = null): Outcome {
        supersededOutcome(context, displayName)?.let { return it }
        val prefs = AppPreferences(context)
        if (!prefs.getTranscriptionMode().transcribesOnCallEnd) return Outcome(Verdict.ALL, Reason.NOT_AFTER_CALL_MODE)
        val raw = prefs.getTranscriptionAutoSim()
        if (raw == SimChoice.All) return Outcome(Verdict.ALL, Reason.ALL_SIMS)
        // Keyed by the choice it was made under (r2 L3): a change of SIM choice between attempts asks again.
        val choiceId = raw.toString().hashCode().toString()
        workId?.let { cached(context, it, choiceId) }?.let { return it }
        val cards = sources.cards(context)
        val choice = SimMatch.stabilize(raw, cards).also { if (it != raw) prefs.setTranscriptionAutoSim(it) }
        val outcome = outcomeFor(context, displayName, choice, cards)
        log(context, outcome, choice, cards.size)
        if (workId != null && outcome.reason != Reason.NO_ROW) {
            com.baba.callvault.utils.runCatchingSuspend { TranscriptionDeferrals.storeSimVerdict(context, workId, "${outcome.verdict.name}|${outcome.reason.name}|$choiceId") }
        }
        return outcome
    }

    /**
     * The shared superseded predicate, before any SIM rule (gate fix, 2026-11-27): a merged-away original never gets an
     * after-call transcription of its own. An unreadable answer cannot prove that, so the run goes on (as every other
     * unknown here does), with a line.
     */
    private suspend fun supersededOutcome(context: Context, displayName: String): Outcome? {
        val superseded = sources.supersededNames(context)
        if (superseded == null) {
            com.baba.callvault.system.diagnostics.CallEndLog.record(context, SafeLine.of(LibraryLines.AFTER_CALL_SUPERSEDED_UNREADABLE))
            return null
        }
        if (displayName !in superseded) return null
        com.baba.callvault.system.diagnostics.CallEndLog.record(context, SafeLine.of(LibraryLines.AFTER_CALL_SKIPPED_SUPERSEDED))
        return Outcome(Verdict.SUPERSEDED, Reason.SUPERSEDED)
    }

    private fun cached(context: Context, workId: java.util.UUID, choiceId: String): Outcome? {
        val parts = TranscriptionDeferrals.simVerdict(context, workId)?.split('|') ?: return null
        if (parts.size != 3 || parts[2] != choiceId) return null
        val verdict = Verdict.entries.firstOrNull { it.name == parts[0] } ?: return null
        val reason = Reason.entries.firstOrNull { it.name == parts[1] } ?: return null
        return Outcome(verdict, reason).takeIf { reason != Reason.NO_ROW }
    }

    /** Checked in order of cost: nothing that can be told without the call log waits for it. */
    private suspend fun outcomeFor(context: Context, displayName: String, choice: SimChoice, cards: List<SimCard>): Outcome {
        if (chosenAbsent(choice, cards)) return Outcome(Verdict.CHOSEN_ABSENT, Reason.CHOSEN_ABSENT)
        if (!RecordingsRepository.isCarrierCall(displayName)) return Outcome(Verdict.UNKNOWN, Reason.APP_CALL)
        val startedAt = RecordingsRepository.parseName(displayName).startedAtMillis
            ?: return Outcome(Verdict.UNKNOWN, Reason.NO_START_TIME)
        if (!sources.canReadCallLog(context)) return Outcome(Verdict.UNKNOWN, Reason.NO_CALL_LOG_PERMISSION)
        val (call, ringTimeOnly) = waitForRow(context, startedAt) ?: return Outcome(Verdict.UNKNOWN, Reason.NO_ROW)
        // A row found only through the ring-time allowance may be a previous call. It counts only when it positively
        // describes THIS recording (§3.8.2); otherwise it can confirm the chosen SIM, never skip.
        val describesThisCall = ringTimeOnly && ringTimeRowDescribes(call, startedAt, sources.recordingLengthMs(context, displayName))
        if (call.accountId == null && call.slot == null) return Outcome(Verdict.UNKNOWN, Reason.ROW_WITHOUT_ACCOUNT)
        if (!SimMatch.recognised(call, cards)) return Outcome(Verdict.UNKNOWN, Reason.UNRECOGNISED_ACCOUNT)
        return when (verdict(choice, cards, call)) {
            // A row found only through the ring-time allowance may be a previous call: it can confirm, never skip.
            // A row with duration 0 was never answered: likely a dial cancelled and redialled on the other SIM, found
            // before this call's own row is written. It can confirm, never skip.
            Verdict.OTHER -> when {
                call.durationSeconds == 0L -> Outcome(Verdict.UNKNOWN, Reason.ZERO_DURATION_ROW)
                ringTimeOnly && !describesThisCall -> Outcome(Verdict.UNKNOWN, Reason.RING_TIME_ONLY)
                else -> Outcome(Verdict.OTHER, Reason.OTHER)
            }
            else -> Outcome(Verdict.CHOSEN, Reason.CHOSEN)
        }
    }

    /**
     * The three-field rule (§3.8.2, M11): a ring-time-only row describes this recording only when all three hold:
     * (a) its talk time matches the recording's declared length within [MATCH_MS];
     * (b) it started at most [RING_WINDOW_MS] before the recording (and not after);
     * (c) the call it describes was still connected [MATCH_MS] after the recording began.
     * A previous call ended before this recording started (`date + ring + talk <= start`, so `date + talk <= start`): it
     * always fails (c), however equal the lengths. An undeclared or unreadable length fails (a). For an incoming call the
     * call-log DURATION is the connected time ([CallLog.Calls.DURATION](https://developer.android.com/reference/android/provider/CallLog.Calls#DURATION)).
     */
    internal fun ringTimeRowDescribes(call: CallSim, recordingStart: Long, recordingLengthMs: Long?): Boolean {
        val date = call.dateMillis ?: return false
        val talkMs = (call.durationSeconds ?: return false) * 1000L
        val length = recordingLengthMs?.takeIf { it > 0L } ?: return false
        val a = kotlin.math.abs(talkMs - length) <= MATCH_MS
        val b = recordingStart in date..(date + RING_WINDOW_MS)
        val c = date + talkMs > recordingStart + MATCH_MS
        return a && b && c
    }

    private const val MATCH_MS = 3_000L
    private const val RING_WINDOW_MS = 120_000L

    /** [SimChoice.logKey] as a typed argument: `all`, `icc`, or the subscription or slot number (an ICCID is never written). */
    private fun choiceKeyArg(choice: SimChoice): Arg = when (choice) {
        SimChoice.All -> LibraryWords.word(LibraryLines.SIMKEY_ALL)
        is SimChoice.Only -> when (val id = choice.id) {
            is SimId.Icc -> LibraryWords.word(LibraryLines.SIMKEY_ICC)
            is SimId.Sub -> Arg.line(SafeLine.of(LibraryLines.SIMKEY_SUB, Arg.id(id.value.toLong())))
            is SimId.Slot -> Arg.line(SafeLine.of(LibraryLines.SIMKEY_SLOT, Arg.count(id.value)))
        }
    }

    private fun log(context: Context, outcome: Outcome, choice: SimChoice, cardCount: Int) {
        val key = choice.logKey()
        val line = when (outcome.reason) {
            Reason.OTHER -> "Not transcribing: the call was on another SIM (choice=$key)"
            Reason.CHOSEN -> "Transcribing: the call was on the chosen SIM (choice=$key)"
            Reason.CHOSEN_ABSENT -> "Chosen SIM is not in this phone ($cardCount SIM(s) seen); transcribing (choice=$key)"
            Reason.APP_CALL -> "App call, not in the call log; transcribing (choice=$key)"
            Reason.NO_START_TIME -> "No start time in the file name; transcribing (choice=$key)"
            Reason.NO_CALL_LOG_PERMISSION -> "No call-log permission, so the SIM cannot be told; transcribing (choice=$key)"
            Reason.NO_ROW -> "No call-log row for this call after $ATTEMPTS tries; transcribing (choice=$key)"
            Reason.ROW_WITHOUT_ACCOUNT -> "Call-log row has no phone account; transcribing (choice=$key)"
            Reason.UNRECOGNISED_ACCOUNT -> "Call-log account matches no SIM in this phone; transcribing (choice=$key)"
            Reason.ZERO_DURATION_ROW -> "Call-log row has duration 0 (maybe a cancelled dial); not skipping on it, transcribing (choice=$key)"
            Reason.RING_TIME_ONLY -> "Only an older ring-time row found; not skipping on a guess, transcribing (choice=$key)"
            Reason.ALL_SIMS, Reason.NOT_AFTER_CALL_MODE, Reason.SUPERSEDED -> return
        }
        AppLogger.i(TAG, line)
        // Every verdict on the always-on log (§3.8.3): a code and the choice key, never a name or number.
        com.baba.callvault.system.diagnostics.CallEndLog.record(context, SafeLine.of(LibraryLines.AFTER_CALL_SIM, Arg.code(outcome.reason), choiceKeyArg(choice)))
    }

    internal fun chosenAbsent(choice: SimChoice, installed: List<SimCard>): Boolean =
        choice is SimChoice.Only && !SimMatch.present(choice, installed)

    /** The rule, without Android: [call] is the call-log account of this call, or null when it could not be told. */
    internal fun verdict(choice: SimChoice, installed: List<SimCard>, call: CallSim?): Verdict {
        if (choice == SimChoice.All) return Verdict.ALL
        if (chosenAbsent(choice, installed)) return Verdict.CHOSEN_ABSENT
        return when (SimMatch.afterCall(choice, call, installed)) {
            SimHit.CHOSEN -> Verdict.CHOSEN
            SimHit.UNKNOWN -> Verdict.UNKNOWN
            SimHit.OTHER -> Verdict.OTHER
        }
    }

    /**
     * This call's call-log account, waiting briefly while Android writes the row, and whether it was found only
     * through the ring-time allowance (start more than 25 s before the recording). Every try asks for a row near the
     * recording start; only the last also accepts an older ring-time row, because until this call's own row is
     * written an older row may be a previous call on another SIM (re-review #A). Null when no row is found.
     */
    private suspend fun waitForRow(context: Context, startedAt: Long): Pair<CallSim, Boolean>? {
        repeat(ATTEMPTS) { attempt ->
            sources.callAt(context, startedAt, allowRingTime = false)?.let { return it to false }
            if (attempt == ATTEMPTS - 1) return sources.callAt(context, startedAt, allowRingTime = true)?.let { it to true }
            delay(RETRY_MS)
        }
        return null
    }
}
