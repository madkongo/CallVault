/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.utils.PromotedWork
import com.baba.callvault.data.settings.FrozenConsumer
import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.baba.callvault.data.UserWrites
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.transcription.DeleteStamps
import com.baba.callvault.transcription.EngineRuns
import com.baba.callvault.transcription.Interrupt
import com.baba.callvault.transcription.RunKind
import com.baba.callvault.transcription.TranscriptionControl
import com.baba.callvault.transcription.TranscriptionDeferrals
import com.baba.callvault.transcription.TranscriptionKick
import com.baba.callvault.transcription.TranscriptionTags
import com.baba.callvault.transcription.TranscriptionWorkList
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.withLock

/**
 * Asks for a summary, and stops one.
 *
 * **There is no schedule here**, unlike [com.baba.callvault.transcription.TranscriptionScheduler].
 * Transcription has modes because it is something the user wants to happen to every call; a summary
 * is asked for one call at a time, when someone has decided to deal with that call. At about ninety
 * seconds of full CPU and gigabytes of memory each, a nightly sweep would be hours of heat for pages
 * nobody requested.
 *
 * **One queue entry per recording (G10 §6.1, #261, #300).** Each request is its own unique work,
 * `cv_summary_run:<displayName>` with KEEP, so one recording's failure or Stop never reaches another's.
 * The heavy-model permit, not a shared chain, keeps two from running at once: a summary that finds it
 * held returns retry before its notification, and the permit's release kicks it ([TranscriptionKick]).
 * Every request carries the tags a kick needs to build it again ([rebuildFrom]): its recording, its
 * model and the delete-stamp sequence it was requested with, never re-read.
 *
 * 2.5.1 queued summaries on one shared chain, [LEGACY_WORK_NAME]; such work drains on its own, and the
 * page flows and the page's Stop still read it (§3.10).
 */
object SummaryScheduler {

    private const val TAG = "CV:SummaryScheduler"

    /** What marks a job as ours. See [tagFor] and [displayNameOfTag]. */
    private const val TAG_PREFIX = "cv_summary:"

    /** Every summary request since 2.5.2 (§6.1): what the page flows, the kick and the app-start prune read. */
    const val TAG_ALL = "cv_summary_all"

    /** The model a request was made with, so a kick builds the same request (§6.1). */
    const val MODEL_TAG_PREFIX = "cv_summary_model:"

    /** The fallback back-off only: a kick, not the back-off, starts a waiting summary (§6.1, N2-133). */
    private const val BACKOFF_SECONDS = 60L

    private val requests = SummaryRequestGuard()

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() = requests.clear()

    /** The worker calls this when a run for [displayName] has ended, so a retry is not held back. */
    internal fun requestFinished(displayName: String) = requests.release(displayName)

    /** 2.5.1's one summary chain (§3.10): never enqueued any more, still read and still stopped by the page's Stop. */
    const val LEGACY_WORK_NAME = "cv_summary_now"

    /** The legacy chain's name, kept for the readers that name it. New work is per recording ([workNameFor]). */
    const val WORK_NAME = LEGACY_WORK_NAME

    /** [displayName]'s own unique work: the name [SummaryControl.cancelFor] cancels (G10 §2.7). */
    fun workNameFor(displayName: String): String = SummaryControl.RUN_WORK_PREFIX + displayName

    /**
     * The Summarise button (§3.6). The repeat-tap guard is decided here, synchronously, so no screen can race it (C175); the
     * sequence read and the enqueue then run on the process scope, so a sheet that closes cannot cut them off.
     */
    fun fromScreen(context: Context, displayName: String, model: SummaryModel = SummaryModel.DEFAULT): Job? {
        if (FreezeGate.heldForTap(context, FrozenConsumer.SUMMARY)) return null
        if (!requests.tryAcquire(displayName, System.currentTimeMillis())) {
            AppLogger.i(TAG, "Summary already requested a moment ago for this recording; ignoring the repeat tap")
            return null
        }
        val app = context.applicationContext
        return UserWrites.launchDurable(UserWrites.Kind.TRANSCRIBE) { requestAcquired(app, displayName, model) }
    }

    /**
     * Queues a summary of [displayName] as the app asks for it (G10 §2.7): the delete-stamp sequence is read NOW, off the
     * main thread and immediately before the enqueue, and travels with the request (input data and the `cv_tx_reqseq` tag).
     * A failed read is the explicit UNREAD flag, never 0: the worker then does not run it and says "tap again".
     */
    suspend fun requestNow(context: Context, displayName: String, model: SummaryModel = SummaryModel.DEFAULT) {
        if (FreezeGate.heldForTap(context, FrozenConsumer.SUMMARY)) return
        if (!requests.tryAcquire(displayName, System.currentTimeMillis())) {
            AppLogger.i(TAG, "Summary already requested a moment ago for this recording; ignoring the repeat tap")
            return
        }
        requestAcquired(context, displayName, model)
    }

    private suspend fun requestAcquired(context: Context, displayName: String, model: SummaryModel) {
        // Already waiting under a name this recording had before a rename: a second request would summarise it twice
        // (review G10-D r1, G-L2). An unread list does not block the tap (KEEP still holds per name).
        val older = TranscriptionControl.resolvedNames(context, listOf(displayName)) - displayName
        if (older.any { name -> TranscriptionWorkList.byUniqueName(context, workNameFor(name))?.any { !it.state.isFinished } == true }) {
            AppLogger.i(TAG, "A summary of this recording is already queued under its earlier name; not queueing another")
            requests.release(displayName)
            return
        }
        // The user's own ACCEPTED tap starts the store-failure count again (review G10-D r2). A tap skipped above is not one (row 118, #528).
        SummaryStoreFailures.clear(context, TranscriptionControl.resolvedNames(context, listOf(displayName)))
        val read = DeleteStamps.requestSeqNow(context)
        if (read.unread) CallEndLog.record(context, SafeLine.of(LibraryLines.SUMMARY_REQUEST_DELETE_SEQ_UNREAD))
        enqueue(context, displayName, model.id, requestSeq = if (read.unread) null else read.seq, requestSeqUnread = read.unread)
    }

    /**
     * Queues a summary of [displayName] with the sequence given (absent = 0, r3 R3-2). App code asks through [requestNow] or
     * [fromScreen], which read it; tests and older callers pass none.
     *
     * No network constraint — everything happens on the device — and no charging constraint either:
     * this is something the user asked for and is waiting on, so making it wait for a charger would
     * be answering a request with a condition they never agreed to.
     */
    fun runNow(
        context: Context,
        displayName: String,
        model: SummaryModel = SummaryModel.DEFAULT,
        requestSeq: Long? = null,
        requestSeqUnread: Boolean = false,
    ) {
        // A quick second tap arrives before WorkManager's flow has told the screen the first one is queued,
        // and would queue the same call twice (C175). Decided here, synchronously, so no screen can race it.
        if (!requests.tryAcquire(displayName, System.currentTimeMillis())) {
            AppLogger.i(TAG, "Summary already requested a moment ago for this recording; ignoring the repeat tap")
            return
        }
        SummaryStoreFailures.clear(context, listOf(displayName))
        enqueue(context, displayName, model.id, requestSeq, requestSeqUnread)
    }

    /** What one request was asked with, as its tags say (§6.1). */
    internal data class Request(val displayName: String, val modelId: String?, val requestSeq: Long?, val requestSeqUnread: Boolean)

    internal fun requestOf(tags: Set<String>): Request? {
        val name = tags.firstNotNullOfOrNull(::displayNameOfTag) ?: return null
        val parsed = TranscriptionTags.parse(tags)
        return Request(
            displayName = name,
            modelId = tags.firstOrNull { it.startsWith(MODEL_TAG_PREFIX) }?.removePrefix(MODEL_TAG_PREFIX),
            requestSeq = parsed.requestSeq,
            requestSeqUnread = parsed.requestSeqUnread,
        )
    }

    /**
     * A kicked request built again from its tags (G10 §3.9), under its own unique name with REPLACE: the same recording, model
     * and sequence (never re-read), and WorkManager's back-off starts again from nothing.
     */
    internal fun rebuildFrom(context: Context, request: Request) {
        enqueue(context, request.displayName, request.modelId, request.requestSeq, request.requestSeqUnread, ExistingWorkPolicy.REPLACE)
    }

    private fun enqueue(
        context: Context,
        displayName: String,
        modelId: String?,
        requestSeq: Long?,
        requestSeqUnread: Boolean,
        policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP,
    ) {
        val model = SummaryModel.fromId(modelId) ?: SummaryModel.DEFAULT
        val request = OneTimeWorkRequestBuilder<SummaryWorker>()
            .setInputData(
                workDataOf(
                    SummaryWorker.KEY_DISPLAY_NAME to displayName,
                    SummaryWorker.KEY_MODEL_ID to model.id,
                    SummaryWorker.KEY_REQUEST_SEQ to requestSeq,
                    SummaryWorker.KEY_REQUEST_SEQ_UNREAD to requestSeqUnread,
                )
            )
            // Tagged, because a tag is the only thing that says which recording a job belongs to
            // once it has finished. See [tagFor].
            .addTag(tagFor(displayName))
            .addTag(TAG_ALL)
            .addTag(MODEL_TAG_PREFIX + model.id)
            .apply {
                TranscriptionTags.tagsFor(TranscriptionTags.Request(kind = null, name = null, requestSeq = requestSeq, requestSeqUnread = requestSeqUnread))
                    .forEach(::addTag)
            }
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()

        // KEEP: a second tap on a recording already waiting or running adds nothing; a finished one is replaced by the new request.
        PromotedWork.enqueueUnique(WorkManager.getInstance(context), workNameFor(displayName), policy, request)
        AppLogger.i(TAG, "Summary requested with ${model.id}")
    }

    /** A Stop button's launch (§3.6): on the process scope, so a sheet that closes cannot cut the clean-up short. */
    fun stopFromScreen(context: Context, displayName: String): Job {
        val app = context.applicationContext
        return UserWrites.launchDurable(UserWrites.Kind.STOP) { stopNow(app, displayName) }
    }

    /** The Summaries page's Stop, for everything being written or waiting (§3.6). */
    fun stopAllFromScreen(context: Context): Job {
        val app = context.applicationContext
        return UserWrites.launchDurable(UserWrites.Kind.STOP) { stopAll(app) }
    }

    /**
     * Stops [displayName]'s summary, and only it (G10 §6.1, L8, M2): the recording's own name and every older name that
     * forwards to it (a rename since it was queued, §3.2).
     *
     * The abort comes first, because it is the only thing that actually stops the work: cancelling
     * the worker does not interrupt a generate, which sits inside one long native call. It reaches the SUMMARY token whose
     * real name is in that set (never a `safeName` comparison), written BEFORE the work is cancelled so the worker's own
     * system stop cannot win (H5). Then each name's own unique work is cancelled, under the kick's order lock so a kick can
     * never rebuild it afterwards (r2 L2). The 2.5.1 shared chain cannot be split per recording and is never cancelled here
     * (§3.10); its run of this recording still meets the token. Returns how many runs were reached.
     */
    suspend fun stopNow(context: Context, displayName: String): Int {
        val names = TranscriptionControl.resolvedNames(context, listOf(displayName))
        val reached = EngineRuns.interruptFor(names, setOf(RunKind.SUMMARY), Interrupt.UserStop)
        val workManager = WorkManager.getInstance(context)
        TranscriptionKick.stopOrder.withLock {
            names.forEach { name ->
                // Only to clear the deferral counts of what is cancelled; an unread list leaves them to the app-start prune.
                TranscriptionWorkList.byUniqueName(context, workNameFor(name))?.forEach { TranscriptionDeferrals.clearSummary(context, it.id) }
                PromotedWork.cancelUniqueWork(workManager, workNameFor(name))
                requests.release(name)
            }
        }
        AppLogger.i(TAG, "A recording's summary stopped ($reached run(s) reached)")
        return reached
    }

    /**
     * The Summaries page's Stop: every summary being written or waiting, the 2.5.1 chain included (§3.10). Tokens first, then
     * the work by its tag, under the kick's order lock.
     */
    suspend fun stopAll(context: Context): Int {
        requests.clear()
        val reached = EngineRuns.interruptKinds(setOf(RunKind.SUMMARY), Interrupt.UserStop)
        val workManager = WorkManager.getInstance(context)
        TranscriptionKick.stopOrder.withLock {
            TranscriptionWorkList.byTag(context, TAG_ALL)?.filterNot { it.state.isFinished }
                ?.forEach { TranscriptionDeferrals.clearSummary(context, it.id) }
            PromotedWork.cancelAllWorkByTag(workManager, TAG_ALL)
            PromotedWork.cancelUniqueWork(workManager, LEGACY_WORK_NAME)
        }
        AppLogger.i(TAG, "Every summary stopped ($reached run(s) reached)")
        return reached
    }

    /**
     * The tag identifying the job for [displayName].
     *
     * **Tags outlive the run; progress does not.** The card used to work out which recording a job
     * belonged to by reading the name out of `WorkInfo.progress` — and WorkManager clears progress
     * the moment a worker finishes. So the instant a run ended, success or failure, the job stopped
     * being recognised and the card fell back to offering the summary again as though nothing had
     * happened. It also made the failed state unreachable: the worker reported the failure and
     * nothing could see it.
     */
    fun tagFor(displayName: String): String = TAG_PREFIX + displayName

    /**
     * The recording [tag] belongs to, or null when it is not one of ours.
     *
     * The inverse of [tagFor], and the only way a **list** can find out what the queue is doing:
     * every job carries WorkManager's own tags too (the worker's class name, and the unique-work
     * name), so a caller reading tags has to be able to say which ones mean nothing to it.
     *
     * Split from the queue itself because the Summaries page reads one flow of work infos for the
     * whole list rather than one observer per row, and this is the step that turns them back into
     * recordings.
     */
    fun displayNameOfTag(tag: String): String? =
        tag.removePrefix(TAG_PREFIX).takeIf { it.length != tag.length && it.isNotEmpty() }

    /** The recording a *running* summary is for, or null. Only meaningful mid-run. */
    fun displayNameOf(progress: Data): String? = progress.getString(SummaryWorker.KEY_DISPLAY_NAME)

    /** How far through, 0-100, or null when nothing has been reported yet. */
    fun percentOf(progress: Data): Int? =
        progress.getInt(SummaryWorker.KEY_PERCENT, -1).takeIf { it >= 0 }
}

/**
 * Remembers which recordings were just asked to be summarised, so a repeat tap inside [WINDOW_MS] is dropped.
 *
 * In memory and time-limited on purpose: a stale entry can never block a summary for longer than the window,
 * and it is cleared when the run ends or is stopped. The screens hide the button once WorkManager reports the
 * job, so the window only has to cover the gap before that.
 */
internal class SummaryRequestGuard {
    private val askedAt = HashMap<String, Long>()

    /** True if this request should go ahead; false for a repeat inside the window. */
    @Synchronized
    fun tryAcquire(displayName: String, now: Long): Boolean {
        val previous = askedAt[displayName]
        if (previous != null && now - previous in 0 until WINDOW_MS) return false
        askedAt[displayName] = now
        return true
    }

    @Synchronized
    fun release(displayName: String) {
        askedAt.remove(displayName)
    }

    @Synchronized
    fun clear() = askedAt.clear()

    companion object {
        const val WINDOW_MS = 30_000L
    }
}
