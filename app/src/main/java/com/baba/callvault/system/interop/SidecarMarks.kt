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

    private const val KEY_SEQ = "seq"
    private const val KEY_GAVE_UP_BOOT = "gaveUpBoot"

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
        return p.getBoolean(SKIPPED + displayName, false) || commit(p) { putBoolean(SKIPPED + displayName, true) }
    }

    fun skippedNames(context: Context): List<String> =
        prefs(context).all.keys.filter { it.startsWith(SKIPPED) }.map { it.removePrefix(SKIPPED) }

    @Synchronized
    fun clearSkip(context: Context, displayName: String) {
        val p = prefs(context)
        if (p.contains(SKIPPED + displayName)) commit(p) { remove(SKIPPED + displayName) }
    }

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
        val failureClass = it.javaClass.simpleName
        CallEndLog.record(context, "text sidecar marks: check failed ($failureClass)")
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

    /** At app start: queues the check when to-dos are owed, unless it already gave up during this boot. */
    fun scheduleIfOwed(context: Context) {
        if (skippedNames(context).isEmpty()) return
        if (prefs(context).getInt(KEY_GAVE_UP_BOOT, -1) == bootCount(context) && bootCount(context) >= 0) return
        scheduleCheck(context)
    }

    /** The check gave up for this boot: the to-dos stay for the next one (never "success"). */
    @Synchronized
    fun gaveUpThisBoot(context: Context) {
        val p = prefs(context)
        commit(p) { putInt(KEY_GAVE_UP_BOOT, bootCount(context)) }
    }

    private fun bootCount(context: Context): Int =
        runCatching { android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)

    /** Queues the one-time check. A seam for tests; WorkManager in the app. */
    @androidx.annotation.VisibleForTesting
    internal var scheduleCheck: (Context) -> Unit = { context ->
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(
                SidecarMarkCheckWorker.WORK_NAME, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<SidecarMarkCheckWorker>().setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build(),
            )
        }.onFailure {
            val failureClass = it.javaClass.simpleName
            CallEndLog.record(context, "text sidecar marks: check not queued ($failureClass); the next save queues it again")
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @SuppressLint("ApplySharedPref") // Deliberate: a mark must survive process death; callers are on IO.
    private inline fun commit(p: SharedPreferences, block: SharedPreferences.Editor.() -> Unit): Boolean =
        runCatching { p.edit().apply(block).commit() }.getOrDefault(false)
}

/**
 * The one-time sidecar check (see [SidecarMarks]) and the owed to-dos. Settles the folders when needed, then runs `applyFor` for
 * every skipped name and clears a name's to-do only after its run did not fail. A failure keeps the to-do and retries with
 * backoff, at most [MAX_ATTEMPTS] runs; then it gives up for this boot with a logged line (never "success") and the next app
 * start in a new boot queues it again. Names skipped while it runs are picked up in a further pass.
 */
class SidecarMarkCheckWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        if (!SidecarMarks.isSettled(context) && !SidecarMarks.settle(context)) return retryOrGiveUp("folders unread")
        repeat(MAX_PASSES) {
            val todo = SidecarMarks.skippedNames(context)
            if (todo.isEmpty()) return Result.success()
            var failed = 0
            todo.forEach { name ->
                if (TranscriptSidecar.applyFor(context, name) == TranscriptSidecar.SidecarApply.FAILED_KEPT) failed++
                else SidecarMarks.clearSkip(context, name)
            }
            if (failed > 0) return retryOrGiveUp("$failed to-do(s) failed")
        }
        return if (SidecarMarks.skippedNames(context).isEmpty()) Result.success() else retryOrGiveUp("to-dos keep arriving")
    }

    private fun retryOrGiveUp(why: String): Result {
        if (runAttemptCount + 1 < MAX_ATTEMPTS) return Result.retry()
        CallEndLog.record(applicationContext, "text sidecar marks: gave up for this boot after $MAX_ATTEMPTS runs ($why); to-dos kept")
        SidecarMarks.gaveUpThisBoot(applicationContext)
        return Result.failure()
    }

    companion object {
        const val WORK_NAME = "cv_text_sidecar_mark_check"
        const val MAX_ATTEMPTS = 5
        private const val MAX_PASSES = 3
    }
}
