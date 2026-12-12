/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.transcripts.db.FolderHealthEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/** What the app has learned about one configured folder from its own attempts. */
enum class FolderState { HEALTHY, TRANSIENT, PERSISTENT }

/**
 * Whether a folder that could not be read is merely offline or gone for good (BabApps #431 round 4). Pure: no IO, no clock of its own.
 *
 * TRANSIENT (offline, still loading, timed out, or any failure nobody can classify) keeps retrying with the existing backoff.
 * PERSISTENT needs a cause that does not heal by waiting (the grant is gone, the folder no longer exists), OR ALL of: no successful
 * read since the first failure, at least [MIN_ATTEMPTS] attempts spaced at least [MIN_SPACING_MS] apart, and at least
 * [PERSISTENT_AFTER_MS] since the first failure. A success resets everything. A clock that moves backwards restarts the timer
 * instead of firing, and an app that did not run for days has made no attempts, so it cannot trip this.
 */
object FolderHealthRules {
    const val MIN_ATTEMPTS = 4
    const val MIN_SPACING_MS = 6L * 60 * 60 * 1000
    const val PERSISTENT_AFTER_MS = 72L * 60 * 60 * 1000

    /** The row after an attempt at [now]; null = healthy (the row is removed). [persistentCause] is what the probe says right now. */
    fun next(prev: FolderHealthEntry?, folderUri: String, ok: Boolean, persistentCause: Boolean, now: Long): FolderHealthEntry? {
        if (ok) return null
        if (prev == null || now < prev.lastAttemptMs || now < prev.firstFailureMs) {
            // First failure, or the clock went backwards: a new episode, timer restarted, nothing announced for it yet.
            return FolderHealthEntry(folderUri, now, now, 1, now, persistentCause, 0L)
        }
        val counts = now - prev.lastCountedMs >= MIN_SPACING_MS
        return prev.copy(
            lastAttemptMs = now,
            countedAttempts = if (counts) prev.countedAttempts + 1 else prev.countedAttempts,
            lastCountedMs = if (counts) now else prev.lastCountedMs,
            persistentCause = persistentCause,
        )
    }

    fun stateOf(row: FolderHealthEntry?, now: Long): FolderState = when {
        row == null -> FolderState.HEALTHY
        row.persistentCause -> FolderState.PERSISTENT
        row.countedAttempts >= MIN_ATTEMPTS && now - row.firstFailureMs >= PERSISTENT_AFTER_MS && now >= row.lastAttemptMs -> FolderState.PERSISTENT
        else -> FolderState.TRANSIENT
    }
}

/** Looks for the causes of an unreadable folder that do not heal by waiting. Anything it cannot tell is "not persistent". */
fun interface FolderProbe {
    fun persistentCause(folder: Uri): Boolean
}

/**
 * A lost grant is a tree URI missing from [android.content.ContentResolver.getPersistedUriPermissions] (that list is what survives a
 * reboot; an account that was removed takes its provider's grants with it, so it reads as a lost grant). A gone folder is a FileNotFoundException or no row
 * from the tree document while the grant is present. A provider that throws, or answers null, is NOT a persistent cause.
 */
class SafFolderProbe(
    private val context: Context,
    private val grantPresent: (Uri) -> Boolean = { folder -> context.contentResolver.persistedUriPermissions.any { it.uri == folder && it.isReadPermission } },
    private val networkValidated: () -> Boolean = {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        cm?.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    },
) : FolderProbe {
    override fun persistentCause(folder: Uri): Boolean {
        if (!runCatching { grantPresent(folder) }.getOrDefault(true)) return true
        // The tree's own document is asked directly: DocumentFile.exists() turns every provider exception into "false", which would read
        // a glitch as "gone". Only a FileNotFoundException, or an answer with no rows, means gone; anything else (any other exception,
        // a null cursor, no answer) is a transient failure (round 5).
        // A cloud (non-local) provider answers "not found" when the phone is offline: that counts as gone only with a VALIDATED network.
        val gone = { !isLocalProvider(folder) && !runCatching { networkValidated() }.getOrDefault(false) }
        return try {
            val doc = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
            val cursor = context.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
                ?: return false
            cursor.use { it.count == 0 } && !gone()
        } catch (e: java.io.FileNotFoundException) {
            !gone()
        } catch (e: Exception) {
            false
        }
    }
}

private fun isLocalProvider(folder: Uri) = folder.authority == "com.android.externalstorage.documents"

/** A folder whose unreadability holds [openCalls] queued calls' clean-up back, and is persistent. */
data class PausedFolder(val folderUri: String, val isDriveFolder: Boolean, val openCalls: Int, val episode: Long)

/** The persisted per-folder state: records attempts, answers what is paused, removes what is no longer configured. */
object FolderHealth {
    private const val TAG = "CV:FolderHealth"

    suspend fun record(context: Context, folder: Uri, ok: Boolean, probe: FolderProbe, now: Long = System.currentTimeMillis()) {
        val dao = TranscriptDatabase.get(context).folderStateDao()
        val key = folder.toString()
        val cause = !ok && probe.persistentCause(folder)
        val next = FolderHealthRules.next(dao.allHealth().firstOrNull { it.folderUri == key }, key, ok, cause, now)
        if (next == null) dao.deleteHealth(key) else dao.putHealth(next)
    }

    /** Persistent folders that are still configured AND hold at least one queued call back. */
    suspend fun paused(context: Context, now: Long = System.currentTimeMillis()): List<PausedFolder> {
        if (!TranscriptDatabase.exists(context)) return emptyList()
        val prefs = AppPreferences(context)
        val configured = listOfNotNull(prefs.getRecordingFolderUri()?.let { it.toString() to false }, prefs.getDriveFolderUri()?.let { it.toString() to true }).toMap()
        val dao = TranscriptDatabase.get(context).folderStateDao()
        return dao.allHealth()
            .filter { it.folderUri in configured && FolderHealthRules.stateOf(it, now) == FolderState.PERSISTENT }
            .mapNotNull { row ->
                val open = dao.openCount(row.folderUri)
                if (open > 0) PausedFolder(row.folderUri, configured.getValue(row.folderUri), open, row.firstFailureMs) else null
            }
    }

    /**
     * Drops the state of folders that are no longer configured (removed or replaced in Settings), then brings the notice in line:
     * one notice per folder episode, none when nothing is paused any more. Counts only in the always-on line.
     */
    suspend fun refresh(context: Context, now: Long = System.currentTimeMillis()) {
        runCatchingSuspend {
            if (!TranscriptDatabase.exists(context)) return@runCatchingSuspend
            val prefs = AppPreferences(context)
            val configured = listOfNotNull(prefs.getRecordingFolderUri(), prefs.getDriveFolderUri()).map { it.toString() }.toSet()
            val dao = TranscriptDatabase.get(context).folderStateDao()
            dao.allHealth().filter { it.folderUri !in configured }.forEach { dao.deleteHealth(it.folderUri) }
            val paused = paused(context, now)
            val unannounced = paused.filter { p -> dao.allHealth().firstOrNull { it.folderUri == p.folderUri }?.notifiedFirstFailureMs != p.episode }
            if (paused.isEmpty()) {
                FolderPausedNotice.cancel(context)
                return@runCatchingSuspend
            }
            if (unannounced.isEmpty()) return@runCatchingSuspend
            val posted = FolderPausedNotice.post(context)
            unannounced.forEach { dao.markNotified(it.folderUri, it.episode) } // announced once per episode, posted or not
            val openCalls = paused.sumOf { it.openCalls }
            DriveCopyJournal.record(context, SafeLine.of(LibraryLines.USERDATA_CLEANUP_PAUSED, Arg.count(openCalls), Arg.count(paused.size), Arg.flag(posted)))
        }.onFailure { AppLogger.w(TAG, "Could not update the paused-folder state: ${it.javaClass.simpleName}") }
    }
}
