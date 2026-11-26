/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.userdata

import android.content.Context
import androidx.room.withTransaction
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import java.util.concurrent.TimeUnit

/**
 * The one door for changing a star or a tag (BabApps #431): the database write and the ledger revision go in the SAME
 * transaction, then the sidecar beside the recording is brought up to date.
 *
 * An UNSTAR writes its sidecar at once (best effort; a failure leaves the ledger dirty, and the database wins, so the
 * next clean-up still does not undo it). Everything else is coalesced: a worker writes every dirty row about
 * [DEBOUNCE_SECONDS] after the last change.
 */
object UserDataStore {

    private const val TAG = "CV:UserData"
    const val SIDECAR_WORK = "cv_user_sidecar"
    const val DEBOUNCE_SECONDS = 30L

    /** Stars or unstars [name]; throws when the write fails (after logging), so a caller can say the star is still there. */
    suspend fun setStar(context: Context, name: String, starred: Boolean) {
        val db = TranscriptDatabase.get(context)
        db.withTransaction {
            if (starred) db.favouriteDao().add(name) else db.favouriteDao().deleteFor(name)
            bump(db, listOf(name))
        }
        if (!starred) {
            // The sidecar must stop protecting the file now, not in half a minute: write it before anything else can sweep.
            runCatchingSuspend { UserSidecar(context).writeFor(name) }
                .onFailure { AppLogger.w(TAG, "The unstar is saved; its sidecar will be written later: ${it.javaClass.simpleName}") }
        }
        requestWrite(context)
    }

    suspend fun addTag(context: Context, name: String, tag: String) {
        val db = TranscriptDatabase.get(context)
        db.withTransaction {
            db.tagDao().add(RecordingTagEntry(name, tag))
            bump(db, listOf(name))
        }
        requestWrite(context)
    }

    suspend fun removeTag(context: Context, name: String, tag: String) {
        val db = TranscriptDatabase.get(context)
        db.withTransaction {
            db.tagDao().remove(name, tag)
            bump(db, listOf(name))
        }
        requestWrite(context)
    }

    suspend fun renameTagEverywhere(context: Context, from: String, to: String) {
        val db = TranscriptDatabase.get(context)
        db.withTransaction {
            val affected = db.tagDao().namesTaggedWith(from)
            db.tagDao().renameEverywhere(from, to)
            bump(db, affected)
        }
        requestWrite(context)
    }

    suspend fun deleteTagEverywhere(context: Context, tag: String) {
        val db = TranscriptDatabase.get(context)
        db.withTransaction {
            val affected = db.tagDao().namesTaggedWith(tag)
            db.tagDao().deleteEverywhere(tag)
            bump(db, affected)
        }
        requestWrite(context)
    }

    /** The prefix of a parked (forgotten) call's data key. See [com.baba.callvault.data.recordings.ForgottenRecordings]. */
    internal const val PARKED_PREFIX = "forgotten:"

    /**
     * A recording's data moved to a new name (rename in the app, rescan re-link, attach, parking): its ledger row follows
     * and is dirty, so the sidecar is written under the new name. Data parked under a forgotten key has no sidecar of its
     * own: the old sidecar stays as an orphan that a file with the same content key adopts.
     */
    suspend fun onRenamed(context: Context, from: String, to: String) {
        if (from == to || !TranscriptDatabase.exists(context)) return
        val db = TranscriptDatabase.get(context)
        db.withTransaction {
            val dao = db.userSyncDao()
            val old = dao.find(from)
            if (to.startsWith(PARKED_PREFIX)) {
                dao.deleteFor(from)
                return@withTransaction
            }
            dao.deleteFor(to)
            if (old != null) {
                dao.rename(from, to)
                dao.bump(to, System.currentTimeMillis())
                if (old.contentKey != null) dao.setContentKey(to, old.contentKey)
            } else {
                // Data arrived under [to] from a name the ledger never knew (an attach): the ledger starts here.
                bump(db, listOf(to))
            }
        }
        requestWrite(context)
    }

    /** One more revision for each of [names], in the caller's transaction. */
    internal suspend fun bump(db: TranscriptDatabase, names: Collection<String>) {
        val now = System.currentTimeMillis()
        names.distinct().forEach {
            db.userSyncDao().ensure(it, now)
            db.userSyncDao().bump(it, now)
        }
    }

    /** Asks for the sidecars to be written, coalescing every change made in the next [DEBOUNCE_SECONDS]. Never throws. */
    fun requestWrite(context: Context) {
        runCatching {
            val request = OneTimeWorkRequestBuilder<UserSidecarWorker>()
                .setInitialDelay(DEBOUNCE_SECONDS, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(SIDECAR_WORK, ExistingWorkPolicy.KEEP, request)
        }.onFailure { AppLogger.w(TAG, "Could not queue the sidecar writer: ${it.javaClass.simpleName}") }
    }
}
