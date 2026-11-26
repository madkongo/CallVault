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
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The one writer of the user block in a recording's `.json` sidecar (BabApps #431), beside EACH copy.
 *
 * It reads what is there and keeps everything but the user block, opens the existing document truncating it (never
 * delete-then-create: no window with no file), and works under a per-name lock. It writes the database's state at the
 * ledger's revision, then marks the ledger clean at that revision only (a later change stays dirty).
 *
 * With details OFF the file holds only the user block, and only for a recording that carries user data; when the last of
 * it goes, a user-only file is deleted. A file with BCR keys is never deleted: only its user block is updated.
 */
class UserSidecar(
    private val context: Context,
    private val io: SidecarFolderIo = ioFactory(context),
    private val now: () -> Long = System::currentTimeMillis,
) {

    enum class Outcome { WRITTEN, NOTHING_TO_DO, FAILED }

    /** Brings the sidecars of [name] up to the ledger's revision. Never throws except for cancellation. */
    suspend fun writeFor(name: String): Outcome = locks.getOrPut(name) { Mutex() }.withLock {
        try {
            writeLocked(name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "A sidecar write failed: ${e.javaClass.simpleName}")
            runCatchingSuspend { TranscriptDatabase.get(context).userSyncDao().markError(name, e.javaClass.simpleName) }
            Outcome.FAILED
        }
    }

    private suspend fun writeLocked(name: String): Outcome {
        val tdb = TranscriptDatabase.get(context)
        val ledger = tdb.userSyncDao().find(name) ?: return Outcome.NOTHING_TO_DO
        val entry = RecordingDatabase.get(context).recordingDao().findByName(name)
        val prefs = AppPreferences(context)
        val folders = buildList {
            val device = prefs.getRecordingFolderUri()
            val drive = prefs.getDriveFolderUri()
            if (device != null && (entry == null || entry.localUri != null)) add(device)
            if (drive != null && entry?.driveUri != null) add(drive)
        }
        val starred = tdb.favouriteDao().isFavourite(name)
        val tags = tdb.tagDao().tagsFor(name)
        val manifest = RecordingDatabase.get(context).mergePartDao().partsOf(name)
        val key = contentKeyOf(name, entry, ledger.contentKey)
        if (key != null && ledger.contentKey != key) tdb.userSyncDao().setContentKey(name, key)
        val block = UserBlock(
            contentKey = key,
            starred = starred,
            tags = tags,
            rev = ledger.rev,
            updatedMs = now(),
            mergedFrom = manifest.map {
                MergedFrom(
                    name = it.partName,
                    contentKey = tdb.userSyncDao().find(it.partName)?.contentKey,
                    offsetMs = it.startTimeUs / 1000,
                    durationMs = it.durationUs / 1000,
                    frameStart = it.frameStart, frameCount = it.frameCount,
                    encoderDelayUs = it.encoderDelayUs, encoderPaddingUs = it.encoderPaddingUs,
                    originalLastModified = it.originalLastModified,
                )
            },
        )
        var failed = false
        var wrote = false
        for (folder in folders) {
            when (writeBeside(folder, name, block)) {
                Step.WROTE -> wrote = true
                Step.SKIPPED -> Unit
                Step.FAILED -> failed = true
            }
        }
        if (failed) {
            tdb.userSyncDao().markError(name, "IO")
            return Outcome.FAILED
        }
        tdb.userSyncDao().markWritten(name, ledger.rev)
        return if (wrote) Outcome.WRITTEN else Outcome.NOTHING_TO_DO
    }

    private enum class Step { WROTE, SKIPPED, FAILED }

    private fun writeBeside(folder: Uri, audioName: String, block: UserBlock): Step {
        val listing = io.list(folder) ?: return Step.FAILED
        // The audio must be in this folder, or the file would have nothing to be beside.
        if (audioName !in listing.names && block.isEmpty) return Step.SKIPPED
        val jsonName = MetadataSidecar.sidecarNameFor(audioName)
        val at = listing.names.indexOf(jsonName)
        val existingUri = listing.uris.getOrNull(at)?.takeIf { at >= 0 }
        val existingText = existingUri?.let { io.read(it) }
        if (existingUri != null && existingText == null) return Step.FAILED // unreadable right now: never overwrite blind

        if (existingText != null) {
            val read = UserBlockFormat.read(existingText)
            if (read is UserRead.Present && block.contentKey != null && read.block.contentKey != null && read.block.contentKey != block.contentKey) {
                // The file was replaced under this name: the old block describes other bytes and stays, as an orphan found by key.
                if (!(read.block.isEmpty) && !keepAsOrphan(existingUri!!, jsonName, read.block.contentKey)) return Step.FAILED
                return writeNew(folder, jsonName, null, block)
            }
        }
        if (block.isEmpty) {
            if (existingUri == null) return Step.SKIPPED
            if (UserBlockFormat.isUserOnly(existingText)) return if (io.delete(existingUri)) Step.WROTE else Step.FAILED
        }
        return writeNew(folder, jsonName, existingUri, block, existingText)
    }

    private fun writeNew(folder: Uri, jsonName: String, existing: Uri?, block: UserBlock, existingText: String? = null): Step {
        val text = UserBlockFormat.write(existingText?.takeIf { UserBlockFormat.read(it) !is UserRead.Unreadable }, block)
        return if (io.write(folder, jsonName, existing, text)) Step.WROTE else Step.FAILED
    }

    private fun keepAsOrphan(uri: Uri, jsonName: String, key: String): Boolean {
        val base = jsonName.removeSuffix(".json")
        val short = key.substringAfterLast(':').take(ORPHAN_KEY_CHARS)
        return io.rename(uri, "$base.$short.json")
    }

    private suspend fun contentKeyOf(name: String, entry: com.baba.callvault.data.recordings.db.RecordingEntry?, known: String?): String? {
        known?.let { return it }
        entry?.fingerprint?.let { FileFingerprint.parse(it)?.contentKey() }?.let { return it }
        val uri = entry?.localUri ?: return null
        val size = entry.localSizeBytes?.takeIf { it > 0L } ?: return null
        return runCatchingSuspend { FileFingerprint.of(context, Uri.parse(uri), size, 0L)?.contentKey() }.getOrNull()
    }

    companion object {
        private const val TAG = "CV:UserSidecar"
        private const val ORPHAN_KEY_CHARS = 12
        private val locks = ConcurrentHashMap<String, Mutex>()

        /** The storage behind every default-constructed writer; tests swap it for an in-memory folder. */
        @Volatile
        internal var ioFactory: (Context) -> SidecarFolderIo = { SafSidecarFolderIo(it) }
    }
}

/** Writes every dirty ledger row's sidecar, coalescing changes; a follow-up carries on if rows remain. */
class UserSidecarWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val dao = TranscriptDatabase.get(applicationContext).userSyncDao()
        val writer = UserSidecar(applicationContext)
        var failed = 0
        val started = System.currentTimeMillis()
        while (true) {
            val batch = dao.dirty(BATCH)
            if (batch.isEmpty()) break
            var progressed = false
            for (row in batch) {
                if (isStopped || System.currentTimeMillis() - started > BUDGET_MS) { followUp(); return Result.success() }
                when (writer.writeFor(row.displayName)) {
                    UserSidecar.Outcome.FAILED -> failed++
                    else -> progressed = true
                }
            }
            if (!progressed) break
        }
        if (failed > 0) {
            DriveCopyJournal.record(applicationContext, "user sidecar: $failed write(s) failed; retried later")
            followUp()
        }
        return Result.success()
    }

    private fun followUp() {
        runCatching {
            val request = OneTimeWorkRequestBuilder<UserSidecarWorker>()
                .setInitialDelay(RETRY_MINUTES, TimeUnit.MINUTES).build()
            WorkManager.getInstance(applicationContext)
                .enqueueUniqueWork(UserDataStore.SIDECAR_WORK + "_cont", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }.onFailure { AppLogger.w("CV:UserSidecar", "Could not queue the follow-up: ${it.javaClass.simpleName}") }
    }

    private companion object {
        const val BATCH = 50
        const val BUDGET_MS = 8L * 60 * 1000
        const val RETRY_MINUTES = 15L
    }
}
