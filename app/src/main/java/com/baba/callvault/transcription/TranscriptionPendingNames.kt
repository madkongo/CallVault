/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.data.LibraryWords
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.AfterCallPending
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The real [AfterCallPending] (G16-C's seam, bound by G10-F at app start): the names a Drive-only move (T4) must not take the device
 * copy from, because a transcription that CAN progress still needs to decode it (none of them downloads from Drive, G10 §7.5).
 *
 * | Source | Gives |
 * |---|---|
 * | live `cv_transcription_run` work with a name tag (after-call, tap, a parked rebuild) | that name, while its engine is ready |
 * | live name-less sweep work (the nightly sweep, its retry, the queue drain), live untagged 2.5.1 work (r2 G-M2: its name is unreadable, but it can only be for a row not yet settled), a parked queue drain | while the sweep's engine is ready: every row the sweep may still pick (no DONE or FAILED transcript, not deleted by the user) |
 * | a parked run ([TranscriptionParking]) with a name, read BEFORE and AFTER the work list (r2 G-M3: a release enqueues then clears) | that name, while its engine is ready |
 * | every name above | plus the names it was renamed to ([RenameForwarding]) |
 *
 * **Can progress (r2 G-M1):** work whose engine is not ready ([TranscriptionCanRun]: no speech model, a cloud service not set up)
 * waits for the user, maybe for ever, so it holds nothing: its recordings may move. Each change of that cause writes one always-on
 * line, and the transcription settings say it where the user looks (TranscriptionModeNote).
 *
 * Unknown is null, never an empty set (T4 then keeps every copy), ONLY when a source cannot be read: WorkManager, the parking
 * file, the forwarding file, or the transcript states when a sweep counts. Summaries are not sources (they read the transcript).
 *
 * Cost per call (once per Drive sweep, and once per delete for [pendingNow]; never on a call path): one bounded WorkManager read
 * (5 s), two reads of the parking file, the forwarding file, one engine check per engine, and with a sweep three indexed queries. On IO.
 */
internal object TranscriptionPendingNames : AfterCallPending {

    override suspend fun names(context: Context, rows: List<RecordingEntry>, now: Long): Set<String>? =
        withContext(Dispatchers.IO) { read(context, rows) }

    /** One name, right before its delete (r2 G-M3): pending now, or unknown, keeps it this run. */
    override suspend fun pendingNow(context: Context, name: String, now: Long): Boolean {
        val row = RecordingEntry(name, origin = com.baba.callvault.data.recordings.db.RecordingOrigin.RECORDED)
        return names(context, listOf(row), now)?.contains(name) ?: true
    }

    private suspend fun read(context: Context, rows: List<RecordingEntry>): Set<String>? {
        val parkedBefore = parkedRuns(context) ?: return unknown(context, LibraryLines.UNKNOWN_PARKED_UNREAD)
        val work = TranscriptionWorkList.byTag(context, TranscriptionScheduler.TAG_RUN) ?: return unknown(context, LibraryLines.UNKNOWN_WORK_LIST_UNREAD)
        afterWorkReadForTest()
        val parkedAfter = parkedRuns(context) ?: return unknown(context, LibraryLines.UNKNOWN_PARKED_UNREAD)
        val engines = Engines(context)
        val named = HashSet<String>()
        var sweepLive = false
        for (info in work) {
            if (info.state.isFinished) continue
            val request = TranscriptionTags.parse(info.tags)
            val name = request.name
            // A named run is a run of that recording; anything else (a sweep, the queue drain, 2.5.1 work whose name only its
            // input data holds) drains the queue's rows.
            if (name != null) { if (engines.ready(named = true, service = request.service, language = request.language)) named += name } else sweepLive = true
        }
        for (held in parkedBefore + parkedAfter) {
            val name = held.displayName
            if (name != null) { if (engines.ready(named = true, service = held.service, language = held.language)) named += name } else sweepLive = true
        }
        if (sweepLive && engines.ready(named = false, service = null)) {
            named += sweepCandidates(context, rows) ?: return unknown(context, LibraryLines.UNKNOWN_STATES_UNREAD)
        }
        tellBlockers(context, engines.blocking, engines.anyReady)
        return RenameForwarding.withForwardedNames(context, named) ?: unknown(context, LibraryLines.UNKNOWN_FORWARDING_UNREAD)
    }

    private suspend fun parkedRuns(context: Context): List<TranscriptionParking.Parked>? =
        runCatchingSuspend { TranscriptionParking.all(context) }.getOrNull()

    /**
     * The engine check per run shape, asked once per read; [blocking] collects the causes that kept work from counting. Only a
     * [TranscriptionCanRun.Answer.Ready] answer sets [anyReady] (r3 L1, r4): a model still arriving, or a check that could not be
     * made, keeps the work held but never ends a hold in the log.
     */
    private class Engines(private val context: Context) {
        private val answers = HashMap<Triple<Boolean, String?, String?>, TranscriptionCanRun.Answer>()
        val blocking = HashSet<TranscriptionCanRun.Blocker>()
        var anyReady = false
        fun ready(named: Boolean, service: String?, language: String? = null): Boolean {
            val modelLanguage = TranscriptionRouting.languageForModel(context, service, language)
            val answer = answers.getOrPut(Triple(named, service, modelLanguage)) {
                TranscriptionCanRun.check(context, named, service?.let { TranscriptionService.fromKey(it) }, modelLanguage)
            }
            return when (answer) {
                TranscriptionCanRun.Answer.Ready -> { anyReady = true; true }
                TranscriptionCanRun.Answer.Arriving, TranscriptionCanRun.Answer.Unknown -> true
                is TranscriptionCanRun.Answer.Blocked -> { blocking += answer.blocker; false }
            }
        }
    }

    /** The causes last told, so each change is told once, not each run. Null: nothing told in this process yet. */
    private val told = java.util.concurrent.atomic.AtomicReference<Set<TranscriptionCanRun.Blocker>?>(null)

    /**
     * One line per change of the causes that hold work back. The hold ends ("can run again") only when live work was checked and
     * found ready (r3 L1); no live work at all says nothing, and the last cause stays the one told.
     */
    private fun tellBlockers(context: Context, now: Set<TranscriptionCanRun.Blocker>, anyReady: Boolean) {
        if (now.isEmpty() && !anyReady) return
        val before = told.getAndSet(now)
        if (before == now || (before == null && now.isEmpty())) return
        val blockers = Arg.list(now.sortedBy { it.ordinal }.map { LibraryWords.word(it.template) }, ListSep.COMMA)
        val line: SafeLine = if (now.isEmpty()) SafeLine.of(LibraryLines.DRIVE_MOVE_CAN_RUN_AGAIN) else SafeLine.of(LibraryLines.DRIVE_MOVE_CANNOT_RUN, blockers)
        CallEndLog.record(context, line)
    }

    /** The [rows] a name-less sweep may still transcribe ([TranscriptionQueue.pending]'s states); null when they cannot be read. */
    private suspend fun sweepCandidates(context: Context, rows: List<RecordingEntry>): Set<String>? {
        val names = rows.mapTo(HashSet()) { it.displayName }
        if (!TranscriptDatabase.exists(context)) return names
        return runCatchingSuspend {
            val db = TranscriptDatabase.get(context)
            val settled = db.transcriptDao().displayNamesWithState(TranscriptState.DONE) +
                db.transcriptDao().displayNamesWithState(TranscriptState.FAILED) +
                db.textDeleteDao().allUserDeleted()
            names - settled.toSet()
        }.getOrNull()
    }

    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var afterWorkReadForTest: () -> Unit = {}

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        afterWorkReadForTest = {}
        told.set(null)
    }

    private fun unknown(context: Context, why: LibraryLines): Set<String>? {
        CallEndLog.record(context, SafeLine.of(LibraryLines.DRIVE_MOVE_UNKNOWN, LibraryWords.word(why)))
        return null
    }
}
