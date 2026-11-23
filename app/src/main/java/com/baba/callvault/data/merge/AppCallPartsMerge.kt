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
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.services.recording.VoipRecordingCoordinator
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.transcription.AudioDecoder
import com.baba.callvault.transcription.TranscriptionInFlight
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.TimeUnit

/**
 * Joins the two parts of an app call that a phone call cut in two (audit #7, review C1 interim).
 *
 * The recorder ends the app recording when a phone call is answered so the phone call can be recorded, and the app call
 * resumes in a new file. Nothing in the call path knows the two belong together, and none of it is touched here: after the
 * second part is catalogued, this looks at the catalog alone ([AppCallResumeMatcher]) and, for a pair it is sure of, runs
 * the ordinary merge ([MergeService]: verify, then retire the originals, un-merge always possible). Whatever else stays
 * as it is: the phone call keeps its own file, a part waiting for its keep-or-delete answer or being transcribed is not
 * touched, and a pair is tried once.
 *
 * Every decision is logged on the always-on log: a merge replaces files, so the reason must be on record.
 */
object AppCallPartsMerge {

    private const val TAG = "CV:AppCallMerge"
    const val WORK_NAME = "cv_app_call_parts_merge"
    private const val ATTEMPTS_FILE = "cv_app_call_parts_merge"

    /** Wait before checking, so the second part's own end-of-call work (catalog, sidecars) is done first. */
    private const val CHECK_DELAY_MINUTES = 3L

    /** Phone calls and app calls seen by the matcher are those from the last day and a bit: enough for any resumption. */
    private const val LOOKBACK_MS = AppCallResumeMatcher.MAX_AGE_MS + 60 * 60_000L

    private const val SECONDS_TO_MS = 1_000L

    /** The merge itself. A seam so a test can see the call without audio. */
    @androidx.annotation.VisibleForTesting
    internal var merger: suspend (Context, String, String) -> MergeService.Outcome =
        { context, first, then -> MergeService.merge(context, first, listOf(then)) }

    @androidx.annotation.VisibleForTesting
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /** True while a call is being recorded: a merge waits, so it never competes with a live call for the phone. */
    @androidx.annotation.VisibleForTesting
    internal var isBusy: () -> Boolean = { VoipRecordingCoordinator.isRecording }

    /** Queues the check when [displayName] is an app-call recording. Never throws. */
    fun scheduleIfAppCall(context: Context, displayName: String) {
        runCatching {
            if (RecordingsRepository.parseName(displayName).voipApp == null) return
            val request = OneTimeWorkRequestBuilder<AppCallPartsMergeWorker>()
                .setInitialDelay(CHECK_DELAY_MINUTES, TimeUnit.MINUTES)
                .build()
            // Appended, not replaced: a check that is merging right now must never be cancelled halfway.
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }.onFailure { AppLogger.w(TAG, "Could not queue the app-call parts check: ${it.message}") }
    }

    /** Looks for resumed app calls and joins each pair once. Returns how many pairs were merged. */
    suspend fun run(context: Context): Int {
        if (isBusy()) {
            AppLogger.i(TAG, "A call is being recorded; the app-call parts check waits")
            return 0
        }
        val now = nowMs()
        val entries = RecordingCatalog.all(context).filter { !RecordingCatalog.isSidecarFile(it.displayName) }
        val calls = entries.mapNotNull { callOf(context, it, now) }
        if (calls.none { !it.isCarrier }) return 0

        val skip = skippedNames(context)
        val pairs = AppCallResumeMatcher.pairs(calls, now, skip)
        var merged = 0
        for (pair in pairs) {
            if (wasTried(context, pair)) continue
            // Marked before, not after: a crash inside the merge must never lead to the same merge being tried in a loop.
            markTried(context, pair)
            AppLogger.i(TAG, "Joining the parts of one app call around a phone call: ${pair.first} + ${pair.then}")
            val outcome = runCatching { merger(context, pair.first, pair.then) }
                .getOrElse { MergeService.Outcome.Failed("${it.javaClass.simpleName}: ${it.message}") }
            when (outcome) {
                is MergeService.Outcome.Merged -> {
                    merged++
                    AppLogger.i(TAG, "Joined into ${outcome.mergedName} (${outcome.partCount} parts)")
                }
                is MergeService.Outcome.Refused -> AppLogger.w(TAG, "Not joined (refused): ${outcome.reason}")
                is MergeService.Outcome.Failed -> AppLogger.w(TAG, "Not joined (failed, nothing deleted): ${outcome.reason}")
                is MergeService.Outcome.UnMerged -> Unit
            }
        }
        return merged
    }

    /** The recording as the matcher needs it, or null when it is no call, too old, or its length is unknown. */
    private suspend fun callOf(context: Context, entry: RecordingEntry, now: Long): AppCallResumeMatcher.Call? {
        val parsed = RecordingsRepository.parseName(entry.displayName)
        if (parsed.isImported) return null
        val start = parsed.startedAtMillis ?: return null
        if (now - start > LOOKBACK_MS) return null
        val isApp = parsed.voipApp != null
        val isCarrier = !isApp && parsed.direction != null
        if (!isApp && !isCarrier) return null
        val seconds = entry.durationSeconds ?: probeSeconds(context, entry)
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

    private fun probeSeconds(context: Context, entry: RecordingEntry): Long? {
        val uri: Uri = entry.localUri?.toUri() ?: return null
        val ms = runCatching { AudioDecoder.durationMs(context, uri) }.getOrDefault(0L)
        return ms.takeIf { it > 0L }?.let { (it + 500L) / SECONDS_TO_MS }
    }

    /** Recordings that must not be joined now: waiting for an answer, being transcribed, hidden or merged already. */
    private suspend fun skippedNames(context: Context): Set<String> {
        val held = AfterCallDecisions.pendingNames(context)
        val hidden = com.baba.callvault.data.merge.HiddenMergeParts.now(context)
        val merged = runCatching { RecordingDatabase.get(context).mergePartDao().allMergedNames() }.getOrDefault(emptyList())
        val transcribing = RecordingCatalog.all(context).map { it.displayName }.filter { TranscriptionInFlight.isAmong(listOf(it)) }
        return held + hidden + merged + transcribing
    }

    private fun key(pair: AppCallResumeMatcher.Pair) = "${pair.first}|${pair.then}"

    private fun wasTried(context: Context, pair: AppCallResumeMatcher.Pair): Boolean =
        context.getSharedPreferences(ATTEMPTS_FILE, Context.MODE_PRIVATE).contains(key(pair))

    private fun markTried(context: Context, pair: AppCallResumeMatcher.Pair) {
        context.getSharedPreferences(ATTEMPTS_FILE, Context.MODE_PRIVATE).edit().putLong(key(pair), nowMs()).commit()
    }

    private const val NAME_LOG_CHARS = 60
}

/** Runs [AppCallPartsMerge.run] off the call path, a few minutes after an app call was catalogued. */
class AppCallPartsMergeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (AppCallPartsMerge.isBusy() && runAttemptCount < MAX_WAITS) return Result.retry()
        AppCallPartsMerge.run(applicationContext)
        return Result.success()
    }

    private companion object {
        const val MAX_WAITS = 5
    }
}
