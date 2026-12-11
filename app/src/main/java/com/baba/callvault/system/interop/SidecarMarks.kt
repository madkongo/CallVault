/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.interop

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.FolderOverlap
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.DurablePrefs
import com.baba.callvault.utils.runCatchingSuspend
import java.util.concurrent.TimeUnit

/**
 * Whether a transcript `.md` may exist beside a recording (G11-A r2, review M1), so that with the sidecar setting OFF (the
 * default) a note save, a transcription, a summary or a text delete does no folder listing at all, as R43 fixed it.
 *
 * Per recording, tri-state:
 * - [Mark.MAY_EXIST]: a sidecar was written for it here, or the one-time check found its `.md` (in the device folder or
 *   in Drive). Set BEFORE a file is created, so a crash in between leaves "may exist", never "none".
 * - [Mark.NONE]: the check positively listed both folders and found no `.md`, or [TranscriptSidecar.applyFor] cleared it on
 *   every side. With the setting off, `applyFor` then does no I/O.
 * - [Mark.UNKNOWN]: not settled yet: the first time after the update, after the folders changed, and on a new phone (the
 *   marks are prefs, which never ride the device transfer, while `transcripts.db` and old `.md` files can). `applyFor`
 *   never lists on the save path for it: it records the name and queues the one-time check ([SidecarMarkCheckWorker]),
 *   which lists each folder ONCE, settles every name, and then brings the names it skipped up to date.
 *
 * Stored by SIDECAR name (`x.md`), so a listing settles a name without mapping it back to its recording. Valid only for the
 * folders it was settled against (recording folder, Drive folder and target); any change reads as UNKNOWN. A failed
 * listing never settles anything.
 */
@DurablePrefs(offMain = "every committing caller runs off main: TranscriptSidecar.applyFor (switches to IO), the check worker (WorkManager thread), RecordingSidecars.renameFor and copyFor (withContext IO), DeviceFolderRescan.run's markFound (withContext IO), and scheduleIfOwed (ProcessScope, IO)")
object SidecarMarks {

    enum class Mark { UNKNOWN, NONE, MAY_EXIST }

    private const val PREFS = "sidecar_marks"
    private const val KEY_FOLDERS = "folders"
    private const val KEY_SETTLED = "settled"
    private const val MAY = "may:"
    private const val SKIPPED = "skip:"
    private const val TOLD = "told:"

    /** The folders the marks were settled against: a change of either folder or of the target reads as UNKNOWN. */
    private fun foldersKey(context: Context): String {
        val prefs = AppPreferences(context)
        return "${prefs.getRecordingFolderUri()}|${prefs.getDriveFolderUri()}|${prefs.getStorageTarget().key}"
    }

    private const val KEY_SEQ = "seq"

    fun markOf(context: Context, sidecarName: String): Mark {
        val p = prefs(context)
        if (p.getString(KEY_FOLDERS, null) != foldersKey(context)) return Mark.UNKNOWN
        if (p.contains(MAY + sidecarName)) return Mark.MAY_EXIST
        return if (p.getBoolean(KEY_SETTLED, false)) Mark.NONE else Mark.UNKNOWN
    }

    /**
     * A sidecar is about to be written, renamed or copied under [sidecarName], or was found. Committed; false when the commit
     * failed (the caller then does not create). Each mark carries a fresh sequence number, so a check that listed the folders
     * before this write can tell the mark is newer than its listing (r3, the settle race). Never touches the to-do marks.
     */
    @Synchronized
    fun markMayExist(context: Context, sidecarName: String): Boolean = markFound(context, listOf(sidecarName))

    /** [markMayExist] for many names in one commit (the rescan's listing). */
    @Synchronized
    fun markFound(context: Context, sidecarNames: Collection<String>): Boolean {
        if (sidecarNames.isEmpty()) return true
        val p = prefs(context)
        val key = foldersKey(context)
        val stale = p.getString(KEY_FOLDERS, null) != key
        var seq = p.getLong(KEY_SEQ, 0L)
        return commit(p) {
            if (stale) {
                // Other folders: their marks mean nothing here. The to-do marks stay (r3): they are work owed, not state.
                p.all.keys.filter { it.startsWith(MAY) }.forEach { remove(it) }
                remove(KEY_SETTLED)
                putString(KEY_FOLDERS, key)
            }
            sidecarNames.forEach { putLong(MAY + it, ++seq) }
            putLong(KEY_SEQ, seq)
        }
    }

    /** Every side was positively listed and holds no `.md` for it. Only meaningful once settled; before that UNKNOWN stays. */
    @Synchronized
    fun markNone(context: Context, sidecarName: String) {
        val p = prefs(context)
        if (p.getString(KEY_FOLDERS, null) != foldersKey(context)) return
        if (p.contains(MAY + sidecarName)) commit(p) { remove(MAY + sidecarName) }
    }

    /**
     * A to-do: [displayName] was skipped while UNKNOWN. Committed BEFORE the save returns, cleared only by the check worker after
     * that name's own run succeeded ([clearSkip]). False when even the commit failed; the caller then logs it.
     */
    @Synchronized
    fun noteSkipped(context: Context, displayName: String): Boolean {
        val p = prefs(context)
        // A fresh sequence number every time: a run that started before this skip can tell its to-do changed (r4 CAS).
        val seq = p.getLong(KEY_SEQ, 0L) + 1
        return commit(p) { putLong(SKIPPED + displayName, seq); putLong(KEY_SEQ, seq) }
    }

    fun skippedNames(context: Context): List<String> = skipped(context).keys.toList()

    /** Every owed to-do with its sequence number (the value a run compares before clearing it). */
    fun skipped(context: Context): Map<String, Long> =
        prefs(context).all.filterKeys { it.startsWith(SKIPPED) }.entries
            .associate { (k, v) -> k.removePrefix(SKIPPED) to ((v as? Long) ?: -1L) }

    /** Clears [displayName]'s to-do only if it is still the one the run started with ([stamp]); a newer skip stays (r4). */
    @Synchronized
    fun clearSkipIf(context: Context, displayName: String, stamp: Long): Boolean {
        val p = prefs(context)
        val now = p.all[SKIPPED + displayName] ?: return true
        if (now != stamp) return false
        return commit(p) { remove(SKIPPED + displayName) }
    }

    /**
     * Whether the user should be told that [displayName]'s file may still hold deleted text (r5): true once per to-do
     * stamp, so a failing to-do is told once however often it retries, and a new to-do (a new stamp) is told again.
     */
    @Synchronized
    fun firstTellFor(context: Context, displayName: String, stamp: Long): Boolean {
        val p = prefs(context)
        if (p.getLong(TOLD + displayName, Long.MIN_VALUE) == stamp) return false
        commit(p) { putLong(TOLD + displayName, stamp) }
        return true
    }

    /** The folders and target the marks are valid for, as one value: a run compares it before and after (r4 stand-down). */
    fun foldersNow(context: Context): String = foldersKey(context)


    fun isSettled(context: Context): Boolean {
        val p = prefs(context)
        return p.getString(KEY_FOLDERS, null) == foldersKey(context) && p.getBoolean(KEY_SETTLED, false)
    }

    /**
     * The one-time check: lists the recording folder and (when it is in use) the Drive folder ONCE. Compare-and-set per name
     * (r3): a mark that existed when the listing began and whose `.md` was not found is removed only if it has not been set
     * again since; marks set during the listing are never touched; every `.md` found is marked. Returns false when a listing
     * failed or the folders changed meanwhile (nothing settled; the worker retries, bounded).
     */
    suspend fun settle(context: Context): Boolean = runCatchingSuspend {
        val key = foldersKey(context)
        val before: Map<String, Any?> = prefs(context).all.filterKeys { it.startsWith(MAY) }
        val prefs = AppPreferences(context)
        val found = HashSet<String>()
        prefs.getRecordingFolderUri()?.let { folder ->
            found += TranscriptSidecar.files.list(context, folder)?.keys ?: return@runCatchingSuspend false
        }
        val drive = prefs.getDriveFolderUri()
        if (drive != null && prefs.getStorageTarget() != StorageTarget.LOCAL && !FolderOverlap.overlaps(prefs.getRecordingFolderUri(), drive)) {
            found += TranscriptSidecar.files.list(context, drive)?.keys ?: return@runCatchingSuspend false
        }
        commitSettle(context, key, before, found.filter { TranscriptSidecar.isSidecarName(it) }.toSet())
    }.getOrElse {
        CallEndLog.record(context, SafeLine.of(SystemLines.SM_CHECK_FAILED, Arg.cls(it)))
        false
    }

    @Synchronized
    private fun commitSettle(context: Context, key: String, before: Map<String, Any?>, found: Set<String>): Boolean {
        val p = prefs(context)
        if (foldersKey(context) != key) return false // the folders changed while listing: this listing proves nothing
        val sameFolders = p.getString(KEY_FOLDERS, null) == key
        var seq = p.getLong(KEY_SEQ, 0L)
        val now = p.all
        return commit(p) {
            if (!sameFolders) {
                now.keys.filter { it.startsWith(MAY) && it !in before.keys }.forEach { remove(it) }
                putString(KEY_FOLDERS, key)
            }
            // Gone since the listing began, and not marked again meanwhile: NONE.
            before.forEach { (k, stamp) -> if (k.removePrefix(MAY) !in found && now[k] == stamp) remove(k) }
            found.forEach { if (!now.containsKey(MAY + it)) putLong(MAY + it, ++seq) }
            putLong(KEY_SEQ, seq)
            putBoolean(KEY_SETTLED, true)
        }
    }

    /**
     * At every app start (r4): while any to-do is owed, the check is queued again (KEEP, so a waiting run keeps its backoff),
     * and the count is logged. There is no per-boot stop: real failures back off (WorkManager caps the delay at about 5 h),
     * offline time waits on the network constraint and is never counted.
     */
    fun scheduleIfOwed(context: Context) {
        val owed = skippedNames(context).size
        if (owed == 0) return
        CallEndLog.record(context, SafeLine.of(SystemLines.SM_PENDING, Arg.count(owed)))
        enqueueCheck(context, ExistingWorkPolicy.KEEP)
    }

    /** Queues the one-time check. A seam for tests; WorkManager in the app. */
    @androidx.annotation.VisibleForTesting
    internal var scheduleCheck: (Context) -> Unit = { context ->
        // KEEP (r5): one check queued or waiting is enough; a save while one runs is picked up by the worker's own re-check of
        // the to-dos before it finishes, and every app start re-enqueues while any is owed. No chain grows per save.
        enqueueCheck(context, ExistingWorkPolicy.KEEP)
    }

    /** The app-start enqueue. A seam for tests; WorkManager in the app. */
    @androidx.annotation.VisibleForTesting
    internal var enqueueCheck: (Context, ExistingWorkPolicy) -> Unit = { context, policy ->
        runCatching {
            val prefs = AppPreferences(context)
            val driveInUse = prefs.getDriveFolderUri() != null && prefs.getStorageTarget() != StorageTarget.LOCAL
            // Offline never burns a run: with Drive in use the check waits for a network (r4).
            val constraints = androidx.work.Constraints.Builder()
                .setRequiredNetworkType(if (driveInUse) androidx.work.NetworkType.CONNECTED else androidx.work.NetworkType.NOT_REQUIRED)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                SidecarMarkCheckWorker.WORK_NAME, policy,
                OneTimeWorkRequestBuilder<SidecarMarkCheckWorker>().setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build(),
            )
        }.onFailure {
            CallEndLog.record(context, SafeLine.of(SystemLines.SM_NOT_QUEUED, Arg.cls(it)))
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @SuppressLint("ApplySharedPref") // Deliberate: a mark must survive process death; callers are on IO.
    private inline fun commit(p: SharedPreferences, block: SharedPreferences.Editor.() -> Unit): Boolean =
        runCatching { p.edit().apply(block).commit() }.getOrDefault(false)
}

/**
 * The one-time sidecar check (see [SidecarMarks]) and the owed to-dos. Settles the folders when needed, then runs `applyFor` for
 * every owed name. A to-do is cleared only after a real result (WROTE, CLEARED, or nothing to do) AND only if it is unchanged
 * since this run began (compare and set). A stand-down (STOOD_DOWN: unsettled again, or the folders or target changed during
 * the run) and a failure keep it. It re-checks for to-dos before finishing, so one noted during the run is not left behind.
 * Anything left → `retry()` with exponential backoff, for as long as to-dos exist (r4: no give-up; offline waits on the network
 * constraint and is never a run). Each retry is logged with the count left.
 */
class SidecarMarkCheckWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        if (!SidecarMarks.isSettled(context) && !SidecarMarks.settle(context)) return retry(SystemLines.SM_W_FOLDERS_UNREAD)
        repeat(MAX_PASSES) {
            val todo = SidecarMarks.skipped(context)
            if (todo.isEmpty()) return Result.success()
            var left = 0
            todo.forEach { (name, stamp) ->
                when (TranscriptSidecar.applyFor(context, name)) {
                    TranscriptSidecar.SidecarApply.STOOD_DOWN -> left++
                    TranscriptSidecar.SidecarApply.FAILED_KEPT -> {
                        left++
                        // The delete itself was not told (it stood down): say it now, once per to-do (r5); retries go on.
                        if (SidecarMarks.firstTellFor(context, name, stamp)) {
                            teller(context, com.baba.callvault.R.string.library_text_file_kept)
                        }
                    }
                    else -> if (!SidecarMarks.clearSkipIf(context, name, stamp)) left++ // a newer skip arrived: run it again
                }
            }
            if (left > 0 && !SidecarMarks.isSettled(context)) return retry(SystemLines.SM_W_FOLDERS_CHANGED)
        }
        return if (SidecarMarks.skippedNames(context).isEmpty()) Result.success() else retry(SystemLines.SM_W_TODOS_LEFT)
    }

    private fun retry(why: SystemLines): Result {
        val left = SidecarMarks.skippedNames(applicationContext).size
        CallEndLog.record(applicationContext, SafeLine.of(SystemLines.SM_RETRIES, Arg.line(SafeLine.of(why)), Arg.count(left)))
        return Result.retry()
    }

    companion object {
        const val WORK_NAME = "cv_text_sidecar_mark_check"

        /** Tells the user (a notification, R5-L2). A seam for tests. */
        @androidx.annotation.VisibleForTesting
        internal var teller: (Context, Int) -> Unit = { context, text ->
            // R5-L2: a notification, not a toast. The first run can wait for the network and fire with the screen off, where a toast is missed.
            com.baba.callvault.services.recording.RecordingNotificationHelper(context)
                .showTextNotice(com.baba.callvault.R.string.library_text_file_kept_title, text, TEXT_KEPT_TAG)
        }
        private const val TEXT_KEPT_TAG = "text-file-kept"
        private const val MAX_PASSES = 3
    }
}
