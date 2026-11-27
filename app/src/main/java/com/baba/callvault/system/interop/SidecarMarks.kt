/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.interop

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
@DurablePrefs(offMain = "every caller runs on Dispatchers.IO: TranscriptSidecar.applyFor switches to it, and the check worker runs on a WorkManager thread")
object SidecarMarks {

    enum class Mark { UNKNOWN, NONE, MAY_EXIST }

    private const val PREFS = "sidecar_marks"
    private const val KEY_FOLDERS = "folders"
    private const val KEY_SETTLED = "settled"
    private const val MAY = "may:"
    private const val SKIPPED = "skip:"

    /** The folders the marks were settled against: a change of either folder or of the target reads as UNKNOWN. */
    private fun foldersKey(context: Context): String {
        val prefs = AppPreferences(context)
        return "${prefs.getRecordingFolderUri()}|${prefs.getDriveFolderUri()}|${prefs.getStorageTarget().key}"
    }

    fun markOf(context: Context, sidecarName: String): Mark {
        val p = prefs(context)
        if (p.getString(KEY_FOLDERS, null) != foldersKey(context)) return Mark.UNKNOWN
        if (p.getBoolean(MAY + sidecarName, false)) return Mark.MAY_EXIST
        return if (p.getBoolean(KEY_SETTLED, false)) Mark.NONE else Mark.UNKNOWN
    }

    /** A sidecar is about to be written, or was found. Committed; false when the commit failed (the caller then does not create). */
    fun markMayExist(context: Context, sidecarName: String): Boolean {
        val p = prefs(context)
        if (p.getString(KEY_FOLDERS, null) != foldersKey(context)) return commit(p) { clear(); putString(KEY_FOLDERS, foldersKey(context)); putBoolean(MAY + sidecarName, true) }
        return commit(p) { putBoolean(MAY + sidecarName, true) }
    }

    /** Every side was positively listed and holds no `.md` for it. Only meaningful once settled; before that UNKNOWN stays. */
    fun markNone(context: Context, sidecarName: String) {
        val p = prefs(context)
        if (p.getString(KEY_FOLDERS, null) != foldersKey(context)) return
        if (p.contains(MAY + sidecarName)) commit(p) { remove(MAY + sidecarName) }
    }

    /** A name skipped while UNKNOWN: brought up to date by the check once it is settled. */
    fun noteSkipped(context: Context, displayName: String) {
        val p = prefs(context)
        if (!p.getBoolean(SKIPPED + displayName, false)) commit(p) { putBoolean(SKIPPED + displayName, true) }
    }

    /**
     * The one-time check: lists the recording folder and (when it is in use) the Drive folder ONCE, marks every `.md` found
     * MAY_EXIST, and every other name NONE. Returns the skipped names to bring up to date, or null when a listing failed
     * (nothing is settled; the worker retries with backoff).
     */
    suspend fun settle(context: Context): List<String>? = runCatchingSuspend {
        val prefs = AppPreferences(context)
        val found = HashSet<String>()
        prefs.getRecordingFolderUri()?.let { folder ->
            found += TranscriptSidecar.files.list(context, folder)?.keys ?: return@runCatchingSuspend null
        }
        val drive = prefs.getDriveFolderUri()
        if (drive != null && prefs.getStorageTarget() != StorageTarget.LOCAL && !FolderOverlap.overlaps(prefs.getRecordingFolderUri(), drive)) {
            found += TranscriptSidecar.files.list(context, drive)?.keys ?: return@runCatchingSuspend null
        }
        val p = prefs(context)
        val keys = p.all.keys
        val skipped = keys.filter { it.startsWith(SKIPPED) }.map { it.removePrefix(SKIPPED) }
        val ok = commit(p) {
            // Only what was read is replaced: a name skipped while the folders were being listed keeps its skip mark.
            keys.filter { it.startsWith(MAY) }.forEach { remove(it) }
            skipped.forEach { remove(SKIPPED + it) }
            putString(KEY_FOLDERS, foldersKey(context))
            putBoolean(KEY_SETTLED, true)
            found.filter { TranscriptSidecar.isSidecarName(it) }.forEach { putBoolean(MAY + it, true) }
        }
        if (!ok) null else skipped
    }.getOrElse {
        val failureClass = it.javaClass.simpleName
        CallEndLog.record(context, "text sidecar marks: check failed ($failureClass)")
        null
    }

    /** Queues the one-time check. A seam for tests; WorkManager in the app. */
    @androidx.annotation.VisibleForTesting
    internal var scheduleCheck: (Context) -> Unit = { context ->
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(
                SidecarMarkCheckWorker.WORK_NAME, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<SidecarMarkCheckWorker>().setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build(),
            )
        }.onFailure { AppLogger.w("CV:SidecarMarks", "Could not queue the sidecar check: ${it.javaClass.simpleName}") }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @SuppressLint("ApplySharedPref") // Deliberate: a mark must survive process death; callers are on IO.
    private inline fun commit(p: SharedPreferences, block: SharedPreferences.Editor.() -> Unit): Boolean =
        runCatching { p.edit().apply(block).commit() }.getOrDefault(false)
}

/** The one-time sidecar check (see [SidecarMarks]); a failed listing retries with backoff, never settles. */
class SidecarMarkCheckWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val skipped = SidecarMarks.settle(applicationContext) ?: return Result.retry()
        skipped.forEach { TranscriptSidecar.applyFor(applicationContext, it) }
        return Result.success()
    }

    companion object {
        const val WORK_NAME = "cv_text_sidecar_mark_check"
    }
}
