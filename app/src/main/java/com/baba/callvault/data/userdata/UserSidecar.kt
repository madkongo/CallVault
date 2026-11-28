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
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.RecordingUserSyncEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The one writer of the user block in a recording's `.json` sidecar (BabApps #431), beside EACH copy.
 *
 * It reads what is there and keeps everything but the user block, opens the existing document truncating it (never
 * delete-then-create: no window with no file), and works under a per-name lock (shared with the call-end rewrite). It writes
 * the database's state at the ledger's revision, then marks the ledger clean at that revision only.
 *
 * **A star on the file is never lost to a write.** Before it writes, a block that is readable, starred, for these bytes, and
 * whose revision is not the one this phone last wrote (another phone, or a reinstall not reconciled yet) is adopted into the
 * database first (rule 3: whichever side says starred wins). Only an explicit unstar intent in the ledger, made by the user in
 * the app, lets the star be cleared. A user-only file this phone did not write is not deleted by an empty block of ours.
 *
 * It never writes a folder that does not list the call's audio, never a parked (`forgotten:`) key or a hidden merge part, and
 * never over a sidecar from a newer schema or one it cannot read right now.
 *
 * With details OFF the file holds only the user block, and only for a recording that carries user data.
 */
class UserSidecar(
    private val context: Context,
    private val io: SidecarFolderIo = ioFactory(context),
    private val now: () -> Long = System::currentTimeMillis,
) {

    enum class Outcome { WRITTEN, NOTHING_TO_DO, FAILED }

    /** Which copies' folders to write: an unstar writes the device folder at once and leaves Drive to the worker. */
    enum class Scope { ALL, DEVICE_ONLY }

    /**
     * Folder listings shared across the writes of one batch: each folder is listed once, not once per recording (round 2, M3).
     * A name maps to the document of its `.json` and to which names have audio.
     */
    class Session {
        internal class Folder(val audio: MutableSet<String>, val json: MutableMap<String, Uri>)
        internal val folders = HashMap<Uri, Folder?>()
        internal var hidden: Set<String>? = null
        internal var superseded: Set<String>? = null
    }

    /** Brings the sidecars of [name] up to the ledger's revision. Never throws except for cancellation. */
    suspend fun writeFor(name: String, scope: Scope = Scope.ALL, session: Session = Session()): Outcome = withNameLock(name) {
        try {
            writeLocked(name, scope, session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "A sidecar write failed: ${e.javaClass.simpleName}")
            runCatchingSuspend { TranscriptDatabase.get(context).userSyncDao().markError(name, e.javaClass.simpleName) }
            Outcome.FAILED
        }
    }

    private class Seen(val folder: Uri, val uri: Uri?, val text: String?, val read: UserRead?)

    private suspend fun writeLocked(name: String, scope: Scope, session: Session): Outcome {
        val tdb = TranscriptDatabase.get(context)
        var ledger = tdb.userSyncDao().find(name) ?: return Outcome.NOTHING_TO_DO
        // A parked call's data and a hidden merge part have no file of their own to put a block beside. A 2.5.1 original a "(repaired)"
        // copy stands for keeps its old sidecar with its superseded_by mark (G02-E2): its data moved, and nothing is written over it.
        if (name.startsWith(UserDataStore.PARKED_PREFIX) || name in hiddenParts(session) || name in supersededNames(session)) {
            tdb.userSyncDao().markWritten(name, ledger.rev)
            return Outcome.NOTHING_TO_DO
        }
        val entry = RecordingDatabase.get(context).recordingDao().findByName(name)
        val prefs = AppPreferences(context)
        val device = prefs.getRecordingFolderUri()?.takeIf { entry == null || entry.localUri != null }
        val drive = prefs.getDriveFolderUri()?.takeIf { entry?.driveUri != null }
        val all = listOfNotNull(device, drive)
        val folders = if (scope == Scope.DEVICE_ONLY) listOfNotNull(device) else all
        val jsonName = MetadataSidecar.sidecarNameFor(name)

        // 1. What is on disk now, for every folder that holds this call's audio.
        val seen = ArrayList<Seen>()
        for (folder in folders) {
            val files = filesOf(folder, session) ?: return failed(tdb, name, "IO")
            if (name !in files.audio) continue // nothing for a file to be beside
            val uri = files.json[jsonName]
            val text = uri?.let { io.read(it) }
            if (uri != null && text == null) return failed(tdb, name, "IO") // unreadable right now: never overwrite blind
            val read = text?.let { UserBlockFormat.read(it) }
            if (read is UserRead.Unreadable && read.why == "schema") return failed(tdb, name, "newer-schema")
            seen += Seen(folder, uri, text, read)
        }

        val key = contentKeyOf(entry, ledger.contentKey)
        if (key != null && ledger.contentKey != key) tdb.userSyncDao().setContentKey(name, key)

        // 2. A star or tag a file holds that this phone has not seen is adopted before anything is written over it.
        val adopted = adoptFromFiles(tdb, name, ledger, key, seen)
        if (adopted) ledger = tdb.userSyncDao().find(name) ?: return Outcome.NOTHING_TO_DO

        val manifest = RecordingDatabase.get(context).mergePartDao().partsOf(name)
        val block = UserBlock(
            contentKey = key,
            starred = tdb.favouriteDao().isFavourite(name),
            tags = tdb.tagDao().tagsFor(name),
            rev = ledger.rev,
            updatedMs = now(),
            origin = UserOrigin.id(context),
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

        // 3. Write.
        var failedAny = false
        var wrote = false
        for (s in seen) {
            when (writeBeside(s, jsonName, block, ledger, session)) {
                Step.WROTE -> wrote = true
                Step.SKIPPED -> Unit
                Step.FAILED -> failedAny = true
            }
        }
        if (failedAny) return failed(tdb, name, "IO")
        // Only when every folder this call has was written is the row clean; a device-only write leaves Drive to the worker.
        val partial = scope == Scope.DEVICE_ONLY && drive != null
        if (!partial) tdb.userSyncDao().markWritten(name, ledger.rev)
        return if (wrote) Outcome.WRITTEN else Outcome.NOTHING_TO_DO
    }

    private suspend fun failed(tdb: TranscriptDatabase, name: String, why: String): Outcome {
        tdb.userSyncDao().markError(name, why)
        return Outcome.FAILED
    }

    private suspend fun hiddenParts(session: Session): Set<String> =
        session.hidden ?: runCatchingSuspend { RecordingDatabase.get(context).mergePartDao().hiddenPartNames().toSet() }
            .getOrDefault(emptySet()).also { session.hidden = it }

    /** Not caught: a failed read of the mark is UNKNOWN, so the write fails (tried later) instead of writing over a marked file. */
    private suspend fun supersededNames(session: Session): Set<String> =
        session.superseded ?: com.baba.callvault.data.recordings.SupersededOriginals.names(context).also { session.superseded = it }

    private fun filesOf(folder: Uri, session: Session): Session.Folder? = session.folders.getOrPut(folder) {
        val listing = io.list(folder) ?: return@getOrPut null
        val audio = HashSet<String>()
        val json = HashMap<String, Uri>()
        listing.names.forEachIndexed { i, n ->
            if (n.endsWith(".json", ignoreCase = true)) json[n] = listing.uris[i] else audio += n
        }
        Session.Folder(audio, json)
    }

    /**
     * Rule 3 at the moment of a write: what ANOTHER writer's block holds (a star, tags) is taken into the database before this phone
     * writes over it. A block is another writer's by its origin, not by its revision: this install's own block is never adopted
     * (the database is newer by definition, so a tag removed while Drive was offline stays removed), and another phone's block with
     * the same revision number still is. A block is adopted once ([RecordingUserSyncEntry.adoptedBlocks]), so what the user removes
     * here after adopting it does not come back from the same block. The user's own unstar waiting to be written holds back only
     * the star; tags are still taken.
     */
    private suspend fun adoptFromFiles(tdb: TranscriptDatabase, name: String, ledger: RecordingUserSyncEntry, key: String?, seen: List<Seen>): Boolean {
        val own = UserOrigin.id(context)
        val taken = ledger.adoptedBlocks.split(' ').filter { it.isNotEmpty() }
        val forThisFile = seen.mapNotNull { (it.read as? UserRead.Present)?.block }
            .filter { it.contentKey == null || key == null || it.contentKey == key }
        // This install's own block is never a source of tags (the database is newer), but a star on it is still kept unless the
        // user's own unstar is waiting: only that explicit act clears a star.
        // Only a block written AFTER the user's last unstar counts: an older one of ours (in a folder this phone did not write at the
        // unstar) describes a star the user removed (round 4, L3).
        val ownStar = !ledger.unstarIntent && forThisFile.any { it.origin == own && it.starred && it.rev > ledger.unstarredRev } &&
            !tdb.favouriteDao().isFavourite(name)
        val theirs = forThisFile.filter { it.origin != own }.filter { UserOrigin.keyOf(it) !in taken }
        if (theirs.isEmpty() && !ownStar) return false
        val star = ownStar || (!ledger.unstarIntent && theirs.any { it.starred } && !tdb.favouriteDao().isFavourite(name))
        val have = tdb.tagDao().tagsFor(name).toSet()
        val tags = theirs.flatMap { it.tags }.toSet() - have
        val remembered = (taken + theirs.map { UserOrigin.keyOf(it) }).distinct().takeLast(ADOPTED_KEYS_KEPT).joinToString(" ")
        tdb.withTransaction {
            if (star) tdb.favouriteDao().add(name)
            tags.forEach { tdb.tagDao().add(RecordingTagEntry(name, it)) }
            if (star || tags.isNotEmpty()) UserDataStore.bump(tdb, listOf(name))
            tdb.userSyncDao().setAdoptedBlocks(name, remembered)
        }
        if (!star && tags.isEmpty()) return false
        AppLogger.i(TAG, "Adopted what a sidecar held before writing over it")
        return true
    }

    private enum class Step { WROTE, SKIPPED, FAILED }

    private fun writeBeside(s: Seen, jsonName: String, block: UserBlock, ledger: RecordingUserSyncEntry, session: Session): Step {
        val existing = s.uri
        val read = s.read
        if (read is UserRead.Present && block.contentKey != null && read.block.contentKey != null && read.block.contentKey != block.contentKey) {
            // The file was replaced under this name: the old block describes other bytes and stays, as an orphan found by key.
            if (!read.block.isEmpty && !keepAsOrphan(existing!!, jsonName, read.block.contentKey)) return Step.FAILED
            session.folders[s.folder]?.json?.remove(jsonName)
            return writeNew(s.folder, jsonName, null, block, session = session)
        }
        if (block.isEmpty) {
            if (existing == null) return Step.SKIPPED
            if (UserBlockFormat.isUserOnly(s.text)) {
                // Ours to delete only when our own unstar says so, or the file is the one this phone wrote last. A user-only file
                // another phone wrote (a shared Drive folder) stays.
                val ours = ledger.unstarIntent || (read as? UserRead.Present)?.block?.origin == UserOrigin.id(context)
                if (!ours) return Step.SKIPPED
                val gone = io.delete(existing)
                if (gone) session.folders[s.folder]?.json?.remove(jsonName)
                return if (gone) Step.WROTE else Step.FAILED
            }
        }
        return writeNew(s.folder, jsonName, existing, block, s.text, session)
    }

    private fun writeNew(folder: Uri, jsonName: String, existing: Uri?, block: UserBlock, existingText: String? = null, session: Session): Step {
        val text = UserBlockFormat.write(existingText?.takeIf { UserBlockFormat.read(it) !is UserRead.Unreadable }, block)
        val written = io.put(folder, jsonName, existing, text) ?: return Step.FAILED
        // A file this run just made is known to the run's listing: a second write of the same call finds it and writes IN it,
        // instead of asking the provider for the name again and getting "name (1).json" (round 3, N4).
        session.folders[folder]?.json?.put(jsonName, written)
        return Step.WROTE
    }

    private fun keepAsOrphan(uri: Uri, jsonName: String, key: String): Boolean {
        val base = jsonName.removeSuffix(".json")
        val short = key.substringAfterLast(':').take(ORPHAN_KEY_CHARS)
        return io.rename(uri, "$base.$short.json")
    }

    /** The fingerprint's content key first (it is the file as it is now), then the ledger's, then a read of the file. */
    private suspend fun contentKeyOf(entry: RecordingEntry?, known: String?): String? {
        entry?.fingerprint?.let { FileFingerprint.parse(it)?.contentKey() }?.let { return it }
        known?.let { return it }
        val uri = entry?.localUri ?: return null
        val size = entry.localSizeBytes?.takeIf { it > 0L } ?: return null
        return runCatchingSuspend { FileFingerprint.of(context, Uri.parse(uri), size, 0L)?.contentKey() }.getOrNull()
    }

    companion object {
        private const val TAG = "CV:UserSidecar"
        private const val ORPHAN_KEY_CHARS = 12
        private const val STRIPES = 64
        private const val ADOPTED_KEYS_KEPT = 8

        /** A fixed set of locks chosen by name: bounded memory (no map to trim); two names sharing a stripe only wait for each other. */
        private val stripes = Array(STRIPES) { Mutex() }

        /** The lock every writer of one call's `.json` takes: this writer and the call-end rewrite ([MetadataSidecar.writeFile]). */
        suspend fun <T> withNameLock(name: String, block: suspend () -> T): T =
            stripes[(name.hashCode() and Int.MAX_VALUE) % STRIPES].withLock { block() }

        /** The storage behind every default-constructed writer; tests swap it for an in-memory folder. */
        @Volatile
        internal var ioFactory: (Context) -> SidecarFolderIo = { SafSidecarFolderIo(it) }
    }
}

/** How long a failing sidecar write waits before it is tried again: 15 min, doubling to 6 h, then daily. */
object UserSidecarBackoff {
    private const val FIRST_MINUTES = 15L
    private const val CAP_MINUTES = 6L * 60
    private const val DAILY_MINUTES = 24L * 60
    private const val STATE_FILE = "cv_user_sidecar_backoff"
    private const val KEY_STREAK = "streak"

    fun delayMinutes(streak: Int): Long {
        if (streak <= 0) return FIRST_MINUTES
        val doubled = FIRST_MINUTES shl streak.coerceAtMost(10)
        return if (doubled <= CAP_MINUTES) doubled else if (streak >= 8) DAILY_MINUTES else CAP_MINUTES
    }

    internal fun streak(context: Context): Int =
        context.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE).getInt(KEY_STREAK, 0)

    /** Records a run's result and returns the state change worth a log line (null when the state did not change). */
    internal fun record(context: Context, failed: Boolean): SafeLine? {
        val prefs = context.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE)
        val before = prefs.getInt(KEY_STREAK, 0)
        val after = if (failed) before + 1 else 0
        prefs.edit().putInt(KEY_STREAK, after).commit()
        return when {
            before == 0 && after > 0 -> SafeLine.of(LibraryLines.USERSIDECAR_FAILING)
            before > 0 && after == 0 -> SafeLine.of(LibraryLines.USERSIDECAR_WORKING_AGAIN)
            after > 0 && delayMinutes(after) != delayMinutes(before) -> SafeLine.of(LibraryLines.USERSIDECAR_STILL_FAILING, Arg.count(delayMinutes(after).toInt()))
            else -> null
        }
    }
}

/** Writes every dirty ledger row's sidecar, coalescing changes; a follow-up carries on if rows remain. */
class UserSidecarWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val dao = TranscriptDatabase.get(applicationContext).userSyncDao()
        val writer = UserSidecar(applicationContext)
        val started = System.currentTimeMillis()
        // Rows that failed this run: skipped, so sixty failing rows cannot starve the ones behind them. The run ends when
        // nothing NEW is left to try.
        val failedNames = HashSet<String>()
        while (true) {
            val next = dao.dirtyNames().filterNot { it in failedNames }.take(BATCH)
            if (next.isEmpty()) break
            val session = UserSidecar.Session()
            for (name in next) {
                if (isStopped || System.currentTimeMillis() - started > BUDGET_MS) { followUp(UserSidecarBackoff.delayMinutes(0)); return Result.success() }
                if (writer.writeFor(name, session = session) == UserSidecar.Outcome.FAILED) failedNames += name
            }
        }
        val change = UserSidecarBackoff.record(applicationContext, failed = failedNames.isNotEmpty())
        if (change != null) {
            // Once per state change, not once per run.
            val line: SafeLine = change
            DriveCopyJournal.record(applicationContext, line)
        }
        if (failedNames.isNotEmpty()) followUp(UserSidecarBackoff.delayMinutes(UserSidecarBackoff.streak(applicationContext)))
        return Result.success()
    }

    private fun followUp(delayMinutes: Long) {
        runCatching {
            val request = OneTimeWorkRequestBuilder<UserSidecarWorker>()
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES).build()
            WorkManager.getInstance(applicationContext)
                .enqueueUniqueWork(UserDataStore.SIDECAR_WORK + "_cont", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }.onFailure { AppLogger.w("CV:UserSidecar", "Could not queue the follow-up: ${it.javaClass.simpleName}") }
    }

    private companion object {
        const val BATCH = 50
        const val BUDGET_MS = 8L * 60 * 1000
    }
}
