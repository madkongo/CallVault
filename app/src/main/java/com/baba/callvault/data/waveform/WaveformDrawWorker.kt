/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.waveform

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.baba.callvault.transcription.TranscriptionEngine
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import java.util.concurrent.TimeUnit

/**
 * Draws one recording's waveform in the background and caches it.
 *
 * Drawing means decoding every sample, and Android's Opus decoder runs at roughly 12-15x real time
 * on an OnePlus 9 — about 3.5 minutes for a 45-minute call (issue #63, measured 2026-10-28). Run
 * from a coroutine, that work died with whatever owned it: leaving the recording's page cancelled
 * it, and the call-end draw ran in a bare scope that Android kills with the process once the call
 * service stops. A long call therefore never got its bars. As a WorkManager job it survives both,
 * and the open page shows the bars the moment they are saved ([RecordingExtrasRepository.observeWaveform]).
 *
 * The background draws share ONE queue and run one at a time: this is background work behind whatever the user
 * is doing, and several decodes at once would compete with playback and transcription for the cores. A page the user
 * opens has its own work ([enqueuePage]) and takes precedence through [WaveformDecodePermit], which also keeps two decodes
 * from ever running at once.
 */
class WaveformDrawWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val name = inputData.getString(KEY_NAME) ?: return Result.success()
        val uri = inputData.getString(KEY_URI)?.let(Uri::parse) ?: return Result.success()

        val audio = applicationContext.getSystemService(AudioManager::class.java)
        val decision = WaveformDrawPolicy.decide(
            callInProgress = audio != null && audio.mode != AudioManager.MODE_NORMAL,
            transcribing = TranscriptionEngine.isRunning,
        )
        if (decision == WaveformDrawPolicy.Decision.WAIT) {
            if (WaveformDrawPolicy.shouldGiveUp(runAttemptCount)) {
                // The audio mode can stay on "in a call" for hours after the call (Honor #53, POCO #68). Retrying
                // every 30 s for ever is job churn for nothing; the next Home visit queues the draw again (R40).
                AppLogger.i(TAG, "Giving up on '$name' for now after $runAttemptCount waits (call or transcription still reported)")
                return Result.success()
            }
            AppLogger.i(TAG, "Waiting to draw '$name': a call or a transcription is running")
            return Result.retry()
        }

        val result = if (inputData.getBoolean(KEY_USER_ASKED, false)) {
            val file = inputData.getLong(KEY_SIZE, -1L).takeIf { it >= 0 }?.let {
                RecordingExtrasRepository.DrawFile(it, inputData.getLong(KEY_MTIME, -1L))
            }
            RecordingExtrasRepository.draw(applicationContext, name, uri, RecordingExtrasRepository.DrawRequest.PAGE, file)
        } else {
            RecordingExtrasRepository.precomputeWaveform(applicationContext, name, uri)
        }
        return when (result) {
            // Another decode holds the process-wide right, or a page took it from this one: try again later, as a wait does.
            RecordingExtrasRepository.DrawResult.BUSY, RecordingExtrasRepository.DrawResult.YIELDED ->
                if (WaveformDrawPolicy.shouldGiveUp(runAttemptCount)) Result.success() else Result.retry()
            else -> Result.success()
        }
    }

    companion object {
        private const val TAG = "CV:WaveformDraw"
        private const val QUEUE_NAME = "waveform_draws"
        private const val KEY_NAME = "display_name"
        private const val KEY_URI = "uri"
        private const val KEY_USER_ASKED = "user_asked"
        private const val KEY_SIZE = "size"
        private const val KEY_MTIME = "mtime"
        private const val RETRY_BACKOFF_SECONDS = 30L
        private const val PAGE_RETRY_BACKOFF_SECONDS = 10L
        private const val PAGE_WORK_PREFIX = "waveform_page_"

        /** The unique work of the page that shows [displayName]: one per name, so opening B never waits for A's. */
        internal fun pageWorkName(displayName: String) = PAGE_WORK_PREFIX + displayName

        /**
         * Queues a draw of [displayName]. Cheap to call more than once: the job checks the cache
         * first, so a recording already drawn costs one indexed lookup.
         */
        fun enqueue(context: Context, displayName: String, uri: Uri) {
            runCatching {
                val request = OneTimeWorkRequestBuilder<WaveformDrawWorker>()
                    .setInputData(workDataOf(KEY_NAME to displayName, KEY_URI to uri.toString()))
                    .setBackoffCriteria(BackoffPolicy.LINEAR, RETRY_BACKOFF_SECONDS, TimeUnit.SECONDS)
                    // Background work behind the user's own: not on a low battery (R40).
                    .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                    .build()
                // APPEND_OR_REPLACE: one queue, one draw at a time; a failed or cancelled job ahead
                // of this one does not leave the queue stuck.
                WorkManager.getInstance(context)
                    .enqueueUniqueWork(QUEUE_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
            }.onFailure { AppLogger.w(TAG, "Could not queue the drawing of '$displayName': ${it.message}") }
        }

        /**
         * Queues the draw of the recording whose page the user just opened (G11-C §4.1, N2-135): its own unique work per name, KEEP, no
         * battery constraint, a 10 s backoff. It does not wait behind the Home pre-draws in [QUEUE_NAME]; it takes the process-wide
         * decode right as soon as the decode in hand yields it, and it ignores a failed-draw marker the first time in this run.
         */
        fun enqueuePage(context: Context, displayName: String, uri: Uri, sizeBytes: Long, modifiedAt: Long) {
            runCatching {
                val request = OneTimeWorkRequestBuilder<WaveformDrawWorker>()
                    .setInputData(
                        workDataOf(
                            KEY_NAME to displayName, KEY_URI to uri.toString(), KEY_USER_ASKED to true,
                            KEY_SIZE to sizeBytes, KEY_MTIME to modifiedAt,
                        )
                    )
                    .setBackoffCriteria(BackoffPolicy.LINEAR, PAGE_RETRY_BACKOFF_SECONDS, TimeUnit.SECONDS)
                    .build()
                WorkManager.getInstance(context)
                    .enqueueUniqueWork(pageWorkName(displayName), ExistingWorkPolicy.KEEP, request)
            }.onFailure { AppLogger.w(TAG, SafeLine.of(UiLines.WAVEFORM_PAGE_QUEUE_FAILED, Arg.failure(it)).render()) }
        }

        /** The user left that recording's page: its draw stops at its next window and writes nothing (not on a rotation). */
        fun cancelPage(context: Context, displayName: String) {
            runCatching { WorkManager.getInstance(context).cancelUniqueWork(pageWorkName(displayName)) }
                .onFailure { AppLogger.w(TAG, SafeLine.of(UiLines.WAVEFORM_PAGE_CANCEL_FAILED, Arg.failure(it)).render()) }
        }
    }
}

/** When a background draw may run. Pure, so it can be tested without a phone. */
internal object WaveformDrawPolicy {

    enum class Decision { DRAW, WAIT }

    /**
     * Never during a call: the one job this app must not disturb is the recording happening now.
     * Never during a transcription: it owns the CPU, and drawing alongside it inflates the time its
     * estimate learns from.
     */
    fun decide(callInProgress: Boolean, transcribing: Boolean): Decision =
        if (callInProgress || transcribing) Decision.WAIT else Decision.DRAW

    /**
     * How many times a draw may wait before it stops retrying. Backoff is linear (30 s, 60 s, ...), so this is
     * roughly an hour and a half of waiting, longer than any real call; it never draws sooner than before.
     */
    const val MAX_WAIT_ATTEMPTS = 12

    fun shouldGiveUp(runAttemptCount: Int): Boolean = runAttemptCount >= MAX_WAIT_ATTEMPTS
}
