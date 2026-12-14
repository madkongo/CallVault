/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.services.recording.VoipRecordingCoordinator
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.transcription.AudioDecoder
import com.baba.callvault.transcription.TranscriptionInFlight
import com.baba.callvault.transcription.TranscriptionParking
import com.baba.callvault.transcription.TranscriptionScheduler
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Offers to join the two parts of an app call that a phone call cut in two (audit #7, review C1 interim).
 *
 * The recorder ends the app recording when a phone call is answered so the phone call can be recorded, and the app call
 * resumes in a new file. Nothing in the call path knows the two belong together, and none of it is touched here: a few
 * minutes after an app call is catalogued, this looks at the catalog alone ([AppCallResumeMatcher]) and, for a pair it is
 * sure of, posts a quiet notification. NOTHING is merged until the user taps Join ([AppCallJoin]): a merge replaces
 * recordings, so it is never done on a guess.
 *
 * Not offered while a call is being recorded, in Drive-only mode (an un-merge could not download the parts), for a part
 * whose audio is not on the phone, or for one that is waiting for its keep-or-delete answer or has any transcription
 * work queued, running, parked or waiting. A pair is offered once. Every decision goes to the always-on journal.
 */
object AppCallJoinSuggestion {

    private const val TAG = "CV:AppCallJoin"
    const val WORK_NAME = "cv_app_call_join_suggestion"
    private const val SUGGESTED_FILE = "cv_app_call_join_suggested"

    /** Wait before checking, so the second part's own end-of-call work (catalog, sidecars) is done first. */
    private const val CHECK_DELAY_MINUTES = 3L

    /** Calls seen by the matcher are those from the last day and a bit: enough for any resumption. */
    private const val LOOKBACK_MS = AppCallResumeMatcher.MAX_AGE_MS + 60 * 60_000L

    /** Most recordings whose length is read from the file in one run; the rest are read next time. */
    private const val MAX_PROBES_PER_RUN = 20

    private const val SECONDS_TO_MS = 1_000L
    private const val NAME_LOG_CHARS = 60

    /** What the notification offers: [first] and [then] are joined in that order. */
    data class Suggestion(val first: String, val then: String, val app: String, val contact: String)

    /** Posts the offer. A seam so a test can see it without a notification. */
    @androidx.annotation.VisibleForTesting
    internal var poster: (Context, Suggestion) -> Unit = { context, suggestion -> AppCallJoinNotifier.post(context, suggestion) }

    @androidx.annotation.VisibleForTesting
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /** True while a call is being recorded: nothing is offered then. */
    @androidx.annotation.VisibleForTesting
    internal var isBusy: () -> Boolean = { VoipRecordingCoordinator.isRecording }

    private fun journal(context: Context, line: SafeLine) {
        AppLogger.i(TAG, line.render())
        DriveCopyJournal.record(context, SafeLine.of(LibraryLines.APPJOIN_PREFIXED, Arg.line(line)))
    }

    /** Queues the check when [displayName] is an app-call recording. Never throws. */
    fun scheduleIfAppCall(context: Context, displayName: String) {
        runCatching {
            if (RecordingsRepository.parseName(displayName).voipApp == null) return
            val request = OneTimeWorkRequestBuilder<AppCallJoinSuggestionWorker>()
                .setInitialDelay(CHECK_DELAY_MINUTES, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }.onFailure { AppLogger.w(TAG, "Could not queue the app-call join check: ${it.message}") }
    }

    /** Looks for resumed app calls and offers each pair once. Returns how many offers were posted. */
    suspend fun run(context: Context): Int {
        // G09-A F2: no offer to join while the distribution is paused; the Home card has the question.
        if (FreezeGate.holds(context, FrozenConsumer.MERGE)) return 0
        val now = nowMs()
        val store = context.getSharedPreferences(SUGGESTED_FILE, Context.MODE_PRIVATE)
        pruneOld(store, now)
        if (isBusy()) {
            AppLogger.i(TAG, "A call is being recorded; the app-call join check waits")
            return 0
        }
        if (AppPreferences(context).getStorageTarget() == StorageTarget.DRIVE) {
            journal(context, SafeLine.of(LibraryLines.APPJOIN_NOT_OFFERED_DRIVE_ONLY))
            return 0
        }
        // A superseded 2.5.1 original (G02-E2) is never offered for a join; unknown means no offer this run.
        val entries = com.baba.callvault.data.recordings.SupersededOriginals.withoutOrNull(context, RecordingCatalog.all(context).filter { !RecordingCatalog.isSidecarFile(it.displayName) }) { it.displayName }
            ?: return 0
        var probes = 0
        val calls = entries.mapNotNull { entry ->
            callOf(context, entry, now) { probes++ < MAX_PROBES_PER_RUN }
        }
        if (calls.none { !it.isCarrier }) return 0

        val skip = skippedNames(context)
        var offered = 0
        for (pair in AppCallResumeMatcher.pairs(calls, now, skip)) {
            val key = "${pair.first}|${pair.then}"
            if (store.contains(key)) continue
            val busyWith = namesWithTranscriptionWork(context, listOf(pair.first, pair.then))
            if (busyWith.isNotEmpty()) {
                journal(context, SafeLine.of(LibraryLines.APPJOIN_NOT_OFFERED_YET))
                continue
            }
            val b = calls.first { it.name == pair.then }
            // Marked before posting: a crash while posting must not lead to the same offer every run. Committed: it must
            // survive a process kill, or the same pair is offered again.
            store.edit().putLong(key, now).commit()
            journal(context, SafeLine.of(LibraryLines.APPJOIN_OFFERING, Arg.recording(pair.first), Arg.recording(pair.then)))
            runCatching { poster(context, Suggestion(pair.first, pair.then, b.app.orEmpty(), b.contact.orEmpty())) }
                .onFailure { journal(context, SafeLine.of(LibraryLines.APPJOIN_OFFER_NOT_POSTED, Arg.cls(it))) }
            offered++
        }
        return offered
    }

    /** Offers older than the look-back can never match a recent resumption again; they are forgotten. */
    private fun pruneOld(store: android.content.SharedPreferences, now: Long) {
        val stale = store.all.filter { (_, v) -> (v as? Long ?: 0L) < now - LOOKBACK_MS }.keys
        if (stale.isNotEmpty()) store.edit().apply { stale.forEach { remove(it) } }.commit()
    }

    /** The recording as the matcher needs it, or null when it is no call, too old, not on the phone, or its length is unknown. */
    private suspend fun callOf(context: Context, entry: RecordingEntry, now: Long, mayProbe: () -> Boolean): AppCallResumeMatcher.Call? {
        val parsed = RecordingsRepository.parseName(entry.displayName)
        if (parsed.isImported) return null
        val start = parsed.startedAtMillis ?: return null
        if (now - start > LOOKBACK_MS) return null
        val isApp = parsed.voipApp != null
        val isCarrier = !isApp && parsed.direction != null
        if (!isApp && !isCarrier) return null
        // An app part must be on the phone: the join reads both files, and an un-merge needs them here.
        if (isApp && entry.localUri == null) return null
        val seconds = entry.durationSeconds ?: if (mayProbe()) probeSeconds(context, entry) else null
        if (seconds == null) {
            AppLogger.i(TAG, "Length of a recent call is unknown; it cannot take part in a join: ${entry.displayName.take(NAME_LOG_CHARS)}")
        }
        return AppCallResumeMatcher.Call(
            name = entry.displayName,
            startMs = start,
            endMs = seconds?.let { start + it * SECONDS_TO_MS },
            app = parsed.voipApp,
            contact = parsed.contactName,
            isCarrier = isCarrier,
        )
    }

    private suspend fun probeSeconds(context: Context, entry: RecordingEntry): Long? = withContext(Dispatchers.IO) {
        val uri: Uri = entry.localUri?.toUri() ?: return@withContext null
        val ms = runCatching { AudioDecoder.durationMs(context, uri) }.getOrDefault(0L)
        ms.takeIf { it > 0L }?.let { (it + 500L) / SECONDS_TO_MS }
    }

    /** Recordings that must not be joined now: waiting for an answer, being transcribed, hidden or merged already. */
    private suspend fun skippedNames(context: Context): Set<String> {
        val held = AfterCallDecisions.pendingNames(context)
        val hidden = HiddenMergeParts.now(context)
        val merged = runCatching { RecordingDatabase.get(context).mergePartDao().allMergedNames() }.getOrDefault(emptyList())
        return held + hidden + merged
    }

    /**
     * Which of [names] have transcription work of any kind: a queued or running transcript, a run in flight, a parked
     * run, or an after-call run in WorkManager that has not finished.
     */
    internal suspend fun namesWithTranscriptionWork(context: Context, names: List<String>): List<String> = withContext(Dispatchers.IO) {
        val states = runCatchingSuspend {
            if (!TranscriptDatabase.exists(context)) emptyList()
            else with(TranscriptDatabase.get(context).transcriptDao()) {
                displayNamesWithState(TranscriptState.QUEUED) + displayNamesWithState(TranscriptState.RUNNING)
            }
        }.getOrDefault(emptyList()).toSet()
        val parked = TranscriptionParking.all(context).mapNotNull { it.displayName }.toSet()
        names.filter { name ->
            name in states || name in parked || TranscriptionInFlight.isAmong(listOf(name)) || afterCallRunLive(context, name)
        }
    }

    private fun afterCallRunLive(context: Context, name: String): Boolean = runCatching {
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(TranscriptionScheduler.AFTER_CALL_WORK_PREFIX + name).get(WORK_QUERY_SECONDS, TimeUnit.SECONDS)
            .any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.BLOCKED }
    }.getOrDefault(false)

    private const val WORK_QUERY_SECONDS = 5L
}

/** Runs [AppCallJoinSuggestion.run] off the call path, a few minutes after an app call was catalogued. */
class AppCallJoinSuggestionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (AppCallJoinSuggestion.isBusy() && runAttemptCount < MAX_WAITS) return Result.retry()
        runCatchingSuspend { AppCallJoinSuggestion.run(applicationContext) }
            .onFailure { DriveCopyJournal.record(applicationContext, SafeLine.of(LibraryLines.APPJOIN_CHECK_FAILED, Arg.cls(it))) }
        return Result.success()
    }

    private companion object {
        const val MAX_WAITS = 5
    }
}

/**
 * The user's tap on Join: the ordinary merge ([MergeService], with both inputs kept), after checking
 * again that both parts are still there and nothing is working on them.
 */
object AppCallJoin {

    private const val TAG = "CV:AppCallJoin"

    @androidx.annotation.VisibleForTesting
    internal var merger: suspend (Context, String, String) -> MergeService.Outcome =
        { context, first, then -> MergeService.merge(context, first, listOf(then)) }

    suspend fun join(context: Context, first: String, then: String): MergeService.Outcome {
        // G09-A F2: a tap on Join opens the card's dialog (or a toast when the app is not on screen), and nothing is merged.
        if (FreezeGate.heldForTap(context, FrozenConsumer.MERGE)) return MergeService.Outcome.Refused(MergeFailure.FROZEN)
        // The offer may be hours old: look at what is true now.
        val present = listOf(first, then).all { RecordingCatalog.contains(context, it) == true }
        if (!present) return refuse(context, LibraryLines.APPJOIN_REFUSED_PART_GONE)
        if (AfterCallDecisions.pendingNames(context).let { first in it || then in it }) return refuse(context, LibraryLines.APPJOIN_REFUSED_KEEP_OR_DELETE)
        if (TranscriptionInFlight.isAmong(listOf(first, then))) return refuse(context, LibraryLines.APPJOIN_REFUSED_TRANSCRIBING)
        // The same checks as the offer, at the moment of the tap: the offer may be hours old.
        if (AppPreferences(context).getStorageTarget() == StorageTarget.DRIVE) return refuse(context, LibraryLines.APPJOIN_NOT_OFFERED_DRIVE_ONLY)
        if (AppCallJoinSuggestion.namesWithTranscriptionWork(context, listOf(first, then)).isNotEmpty()) {
            return refuse(context, LibraryLines.APPJOIN_REFUSED_WORK_QUEUED)
        }
        val shownFirst = Arg.recording(first)
        val shownThen = Arg.recording(then)
        DriveCopyJournal.record(context, SafeLine.of(LibraryLines.APPJOIN_TAPPED, shownFirst, shownThen))
        val outcome = runCatchingSuspend { merger(context, first, then) }
            .getOrElse { MergeService.Outcome.Failed(MergeFailure.JOIN_FAILED, "${it.javaClass.simpleName}: ${it.message}") }
        DriveCopyJournal.record(context, SafeLine.of(LibraryLines.APPJOIN_RESULT, Arg.cls(outcome::class)))
        return outcome
    }

    private fun refuse(context: Context, why: LibraryLines): MergeService.Outcome {
        val reason = SafeLine.of(why)
        AppLogger.w(TAG, "Join refused: ${reason.render()}")
        DriveCopyJournal.record(context, SafeLine.of(LibraryLines.APPJOIN_REFUSED_LOGGED, Arg.line(reason)))
        return MergeService.Outcome.Refused(MergeFailure.NOT_AVAILABLE, reason.render())
    }

}

/** Carries out a tap on Join off the broadcast thread. */
class AppCallJoinWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val first = inputData.getString(KEY_FIRST) ?: return Result.success()
        val then = inputData.getString(KEY_THEN) ?: return Result.success()
        val outcome = AppCallJoin.join(applicationContext, first, then)
        MergeOffers.deliver(outcome)
        val held = outcome is MergeService.Outcome.Refused && outcome.failure == MergeFailure.FROZEN
        if (held) AppCallJoinNotifier.postPaused(applicationContext, first)
        else if (outcome !is MergeService.Outcome.Merged) AppCallJoinNotifier.postFailed(applicationContext, first, then,
            (outcome as? MergeService.Outcome.Failed)?.failure ?: (outcome as? MergeService.Outcome.Refused)?.failure ?: MergeFailure.JOIN_FAILED)
        return Result.success()
    }

    companion object {
        const val KEY_FIRST = "first"
        const val KEY_THEN = "then"

        fun enqueue(context: Context, first: String, then: String) {
            val request = OneTimeWorkRequestBuilder<AppCallJoinWorker>()
                .setInputData(workDataOf(KEY_FIRST to first, KEY_THEN to then))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("cv_app_call_join:$first", ExistingWorkPolicy.KEEP, request)
        }
    }
}
