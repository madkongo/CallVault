/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.userdata.UserDataReconciler
import com.baba.callvault.transcription.TranscriptionInFlight
import com.baba.callvault.transcription.TranscriptionScheduler
import com.baba.callvault.data.transcripts.TranscriptRekey
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException

/**
 * Brings the catalog in line with the device folder, for pull-to-refresh on the Recordings page.
 *
 * The list reads the catalog, never the folder, so a file copied into the folder by hand never showed and one
 * deleted with a file manager stayed listed until playback failed. This compares the two once, when asked:
 *
 * - **Added**: an audio file in the folder that the catalog has no device copy of, under the same rule as the
 *   first-run seed ([RecordingsRepository.seedsFromDevice]), so in Drive mode only imports come back.
 * - **Forgotten**: a device copy that is missing from the listing AND whose own document says it does not exist.
 *   Two proofs, as for Drive ([DriveCatalogRepair.goneCopies]); an unreadable folder forgets nothing.
 *
 * Only the device folder: listing Drive adds the "phantom" files its cache still shows. Drive copies are checked
 * by [DriveCatalogRepair.forgetDeleted] instead.
 */
object DeviceFolderRescan {

    /**
     * Catalogues a file the rescan found (G16 §4.2): FOUND, or UNKNOWN when the own-publish [ledger] (hashed names, read once per
     * rescan) says an own writer published it and its catalog write failed. Null [ledger]: read it now.
     */
    internal suspend fun recordFound(
        context: Context, name: String, uri: android.net.Uri, sizeBytes: Long, lastModified: Long,
        ledger: Set<String>? = null,
    ) {
        val inLedger = OwnPublishLedger.hashOf(name) in (ledger ?: OwnPublishLedger.hashedNames(context).orEmpty())
        RecordingCatalog.recordLocal(
            context, name, uri, sizeBytes, lastModified,
            if (inLedger) com.baba.callvault.data.recordings.db.RecordingOrigin.UNKNOWN else com.baba.callvault.data.recordings.db.RecordingOrigin.FOUND,
        )
    }

    private const val TAG = "CV:FolderRescan"

    /** How recent a copy may be and still be left alone: long enough for a finishing call to be published. */
    private const val SETTLE_MS = 2 * 60 * 1000L

    data class Result(val added: Int, val forgotten: Int)

    /** A file the folder listing returned, reduced to what the plan needs. */
    data class Listed(val name: String, val uri: String, val sizeBytes: Long, val lastModified: Long)

    data class Plan(
        val add: List<Listed>,
        val forgetCandidates: List<String>,
        val renames: List<RenameMatcher.Rename> = emptyList(),
        val ambiguousUris: List<String> = emptyList(),
    )

    /**
     * What to add and which device copies may be gone, before any document is asked.
     *
     * @param audio the usable audio files in the folder.
     * @param allNames every name in the folder, audio or not; null when it could not be listed.
     * @param inFolder whether a device copy's URI lies in the current folder. Copies elsewhere (a folder used before,
     *   an SD card since removed) are never candidates: this folder's listing says nothing about them.
     * @param now for [SETTLE_MS]: a copy written in the last moments may be mid-publish and is left alone.
     * @param isHeld whether a merge or un-merge holds a call (by name): it is not added, not a forget candidate and not part of a rename.
     */
    internal fun plan(
        target: StorageTarget,
        audio: List<Listed>,
        allNames: Set<String>?,
        catalog: List<RecordingEntry>,
        inFolder: (String) -> Boolean,
        now: Long,
        isHeld: (String) -> Boolean = { false },
        fingerprintOf: (Listed) -> FileFingerprint? = { null },
    ): Plan {
        val knownLocal = catalog.filter { it.localUri != null }
        val knownNames = knownLocal.map { it.displayName }.toSet()
        // A call a merge or un-merge holds stays in the catalog (so its file is still "known" and is never added as new, which would reset
        // its date or recreate a row deleted meanwhile), and is neither forgotten nor renamed; the next rescan sees it again.
        val add = audio.filter { it.name !in knownNames && !isHeld(it.name) && RecordingsRepository.seedsFromDevice(target, it.name) }
        // No listing proves nothing, so then nothing is a candidate. An empty listing is still a listing: the
        // per-document check below decides each one.
        val missing = if (allNames == null) emptyList()
        else knownLocal
            .filter { it.displayName !in allNames && !isHeld(it.displayName) && now - it.lastModified > SETTLE_MS }
            .filter { it.localUri != null && inFolder(it.localUri) }
        // A missing copy that matches a new file only by what the catalog remembers of it is a RENAME (C100); one
        // that might be is left alone. Neither is forgotten here.
        // Only files that have settled can be the other half of a rename: one still being written is not a file yet.
        val settled = add.filter { now - it.lastModified > SETTLE_MS }
        val paired = RenameMatcher.pair(
            missing.map { RenameMatcher.Gone(it.displayName, it.localUri!!, it.localSizeBytes, it.lastModified, FileFingerprint.parse(it.fingerprint)) },
            settled,
            fingerprintOf,
        )
        val ambiguous = paired.ambiguous.map { it.uri }.toSet()
        val candidates = missing.mapNotNull { it.localUri }.filter { it !in ambiguous }
        return Plan(add, candidates, paired.renames, ambiguous.toList())
    }

    /** Runs the rescan. Off the main thread; never throws. */
    suspend fun run(context: Context): Result = withContext(Dispatchers.IO) {
        // A pending delete is also finished here, not only at app start, so a whole-recording record does not wait out its 24 h
        // (the drain is a unique worker; this queues it only when a record exists).
        if (RecordingDeleter.pendingNames(context).isNotEmpty()) RecordingDeleter.scheduleDrain(context)
        runCatching {
            val prefs = AppPreferences(context)
            val folder = prefs.getRecordingFolderUri()
            if (!SafHelper.isFolderValid(context, folder)) {
                AppLogger.i(TAG, "Device folder not readable; nothing rescanned")
                return@withContext Result(0, 0)
            }
            val audio = RecordingsRepository.enumerateFolder(context, folder).map {
                Listed(it.displayName, it.uri.toString(), it.sizeBytes, it.lastModified)
            }
            // The device folder's own listing of a copy marked in place in the trash (by name or by document) is not a new file.
            val inTrash = { file: Listed, trash: com.baba.callvault.data.trash.TrashedKeys.Snapshot ->
                trash.holdsName(file.name) || trash.holdsDocument(file.uri.toUri())
            }
            val treeId = DocumentsContract.getTreeDocumentId(folder)
            val inFolder = { uri: String -> isUnderTree(uri, folder.authority, treeId) }
            // Rows that have no fingerprint yet get one in the background, for the next rename.
            FingerprintBackfill.schedule(context, delayMinutes = 0L)
            val fingerprintOf = { file: Listed -> FileFingerprint.of(context, file.uri.toUri(), file.sizeBytes, file.lastModified) }
            // #539 F3: a call in the trash is never added back, parked or forgotten here. An unreadable trash is UNKNOWN: no rescan.
            val trash = com.baba.callvault.data.trash.TrashedKeys.snapshotOrNull(context) ?: run {
                com.baba.callvault.system.storage.TrashStampGate.unknown(context, com.baba.callvault.system.storage.TrashStampGate.Reader.RESCAN)
                return@withContext Result(0, 0)
            }
            val catalog = RecordingCatalog.all(context).filterNot { trash.holdsName(it.displayName) }
            val names = listedNames(context, folder)
            // Any transcript `.md` in the folder (ours, copied in by hand, or restored) may hold text a later delete must clear (r3).
            names?.filter { com.baba.callvault.system.interop.TranscriptSidecar.isSidecarName(it) }?.let {
                com.baba.callvault.system.interop.SidecarMarks.markFound(context, it)
            }
            val mergeHeld = com.baba.callvault.data.merge.MergeGuard.heldPredicate(context) // BabApps #582: held, or unknown (keep)
            val plan = plan(
                prefs.getStorageTarget(), audio.filterNot { inTrash(it, trash) }, names, catalog,
                inFolder, System.currentTimeMillis(), fingerprintOf = fingerprintOf, isHeld = mergeHeld,
            )
            // Rows outside today's folder (a folder used before) are checked against their OWN folder, with the same two proofs (#557).
            val elsewhere = goneElsewhere(context, catalog.filterNot { mergeHeld(it.displayName) }, inFolder, System.currentTimeMillis())
            val gone = plan.forgetCandidates.filter { isGone(context, it.toUri()) }.toSet() + elsewhere.gone
            // Renamed in the folder (C100): the call moves to its new name with its transcript and notes. Only for a
            // copy proven gone. A pair that could not be linked now (being transcribed, or the move failed) is neither
            // renamed nor forgotten, and its new file is not added: the next rescan tries again.
            val relinked = mutableSetOf<String>()
            val renamedTo = mutableSetOf<String>()
            val heldBack = mutableSetOf<String>()
            val heldBackTo = mutableSetOf<String>()
            plan.renames.filter { it.from.uri in gone }.forEach { rename ->
                when (applyRename(context, rename)) {
                    RenameResult.RELINKED -> { relinked += rename.from.uri; renamedTo += rename.to.name }
                    RenameResult.DEFERRED, RenameResult.NOT_LINKED -> { heldBack += rename.from.uri; heldBackTo += rename.to.name }
                }
            }
            val ledger = OwnPublishLedger.hashedNames(context).orEmpty()
            // Adds and forgets run under the one delete lock with the trash read again there: a trash that ran while this rescan
            // listed and probed (seconds) is seen, so its file is not added back and its name is not parked (F3). Unknown: neither runs.
            val acted = RecordingDeleter.withDeleteLock {
                val now = com.baba.callvault.data.trash.TrashedKeys.snapshotOrNull(context) ?: return@withDeleteLock null
                val heldNow = com.baba.callvault.data.merge.MergeGuard.heldPredicate(context) // asked again under the lock a claim is taken in (UNKNOWN holds every name)
                // Looked at again here, under the lock a merge or un-merge takes its claim through: a call claimed since the plan was made is left.
                val newNames = plan.add.filter { it.name !in renamedTo && it.name !in heldBackTo && !inTrash(it, now) && !heldNow(it.name) }
                    .filter { com.baba.callvault.data.merge.AdoptionGuard.mayAddFound(context, it.name, it.uri.toUri()) } // F5: a hidden part only when whole
                newNames.forEach { recordFound(context, it.name, it.uri.toUri(), it.sizeBytes, it.lastModified, ledger) }
                // Only the catalog row is forgotten: a rescan never deletes a transcript, note, summary or tag (data goes on a
                // user's delete only). A forgotten call's data stays, and a later rename or restore finds it again.
                val trashedNow = catalog.filter { now.holdsName(it.displayName) }.mapNotNull { it.localUri }.toSet()
                val busyNow = catalog.filter { heldNow(it.displayName) }.mapNotNull { it.localUri }.toSet()
                val forgotten = gone - relinked - heldBack - trashedNow - busyNow
                forgetRows(context, catalog, forgotten)
                newNames to forgotten
            } ?: run {
                com.baba.callvault.system.storage.TrashStampGate.unknown(context, com.baba.callvault.system.storage.TrashStampGate.Reader.RESCAN)
                return@withContext Result(0, 0)
            }
            val (newNames, forgotten) = acted
            // A file met under a new name brings its star and tags with it, from the user block beside it, whether it was renamed
            // outside the app (matched by content key) or copied in from another phone (N2-004, #247; BabApps #431).
            runCatchingSuspend { UserDataReconciler.reconcile(context, newNames.map { it.name }) }
                .onFailure { AppLogger.w(TAG, "Could not read the user data beside new files: ${it.javaClass.simpleName}") }
            // A catalogued file that looks like a call forgotten earlier, whenever it arrived: offered once, attached only on
            // a tap. From the catalog, so it does not depend on the file being new in this scan.
            val offers = ForgottenRecordings.offerCandidates(context, RecordingCatalog.all(context))
            if (offers.isNotEmpty()) ForgottenAttachNotifier.offer(context, offers)
            ForgottenRecordings.reportSafeLine(context)?.let { DriveCopyJournal.record(context, SafeLine.of(LibraryLines.FORGOTTEN_CALLS_PREFIXED, Arg.line(it))) }
            plan.ambiguousUris.forEach {
                journal(context, SafeLine.of(LibraryLines.RESCAN_AMBIGUOUS_COPY, Arg.recording(Uri.decode(it).substringAfterLast('/'))))
            }
            journal(
                context,
                SafeLine.of(
                    LibraryLines.RESCAN_DONE,
                    Arg.count(plan.add.size - renamedTo.size - heldBackTo.size), Arg.count(relinked.size),
                    Arg.count(heldBack.size), Arg.count(forgotten.size), Arg.count(plan.forgetCandidates.size + elsewhere.candidates),
                    Arg.line(RemovedStamps.of(catalog.filter { it.localUri in forgotten }.map { it.displayName })),
                ),
            )
            Result(plan.add.size - renamedTo.size - heldBackTo.size, forgotten.size)
        }.getOrElse {
            AppLogger.w(TAG, "Rescan failed: ${it.message}")
            Result(0, 0)
        }
    }

    /** What [goneElsewhere] found: the URIs proven gone, and how many rows were missing from their folder's listing. */
    internal data class Elsewhere(val gone: Set<String>, val candidates: Int)

    /**
     * Device copies OUTSIDE today's recordings folder (a folder used before), checked against their OWN folder (BabApps #557), with
     * the two proofs of [DeviceCopyCheck]: the folder lists without the name AND the document says it is missing. Each folder is listed
     * once; only a name absent from its listing is probed, so a large old folder costs one listing per refresh, not one query per row.
     * A folder that cannot be listed (a released grant, a removed card) forgets nothing. Cloud folders and copies that are not tree
     * documents are never judged here. Settled copies only ([SETTLE_MS]). Never throws.
     */
    internal fun goneElsewhere(context: Context, catalog: List<RecordingEntry>, inFolder: (String) -> Boolean, now: Long): Elsewhere =
        runCatching {
            val rows = catalog.filter { r ->
                val local = r.localUri ?: return@filter false
                !inFolder(local) && now - r.lastModified > SETTLE_MS && !SafHelper.isCloudFolder(local.toUri()) && treeOf(local.toUri()) != null
            }
            if (rows.isEmpty()) return Elsewhere(emptySet(), 0)
            val check = DeviceCopyCheck(context)
            val byTree = rows.groupBy { treeOf(it.localUri!!.toUri())!! }
            var unreadable = 0
            var candidates = 0
            val gone = HashSet<String>()
            byTree.forEach { (tree, inTree) ->
                val listed = check.listingOf(tree) ?: run { unreadable++; return@forEach }
                inTree.filter { it.displayName !in listed }.forEach { row ->
                    candidates++
                    val uri = row.localUri!!.toUri()
                    if (check.judge(uri, row.displayName, com.baba.callvault.system.storage.DocumentProbe.probe(context, uri)) == DeviceCopyState.GONE) gone += row.localUri!!
                }
            }
            check.flush() // why a candidate was kept (or judged gone) reaches the always-on log, as on the delete path
            journal(context, SafeLine.of(LibraryLines.RESCAN_ELSEWHERE, Arg.count(byTree.size), Arg.count(unreadable), Arg.count(candidates)))
            Elsewhere(gone, candidates)
        }.getOrElse {
            AppLogger.w(TAG, "Could not check the rows outside the recordings folder: ${it.javaClass.simpleName}")
            Elsewhere(emptySet(), 0)
        }

    /** To the debug log and to the always-on journal: a re-link or a forget changes what the user sees of a call. */
    private fun journal(context: Context, line: SafeLine) {
        AppLogger.i(TAG, line.render())
        DriveCopyJournal.record(context, SafeLine.of(LibraryLines.FOLDER_RESCAN_PREFIXED, Arg.line(line)))
    }

    /**
     * Forgets the catalog rows of the device copies at [uris] (proven gone). Their transcript, summary, notes and tags are
     * NOT deleted and NOT left under the old name: they are set aside under a key of their own ([ForgottenRecordings]), so a
     * new file that reuses the name never shows or counts another call's data.
     */
    internal suspend fun forgetRows(context: Context, catalog: List<RecordingEntry>, uris: Set<String>) {
        val byUri = catalog.filter { it.localUri != null }.associateBy { it.localUri!! }
        // A name the user deleted whose clean-up a process death interrupted is finished as a USER delete, never parked (#258).
        // What each pending delete covers: a missing copy is a USER delete only if the user chose that copy (round 3, C1).
        val pending = RecordingDeleter.pendingScopes(context)
        uris.forEach { uri ->
            val entry = byUri[uri]
            if (entry != null && pending[entry.displayName]?.let { RecordingDeleter.covers(it, uri, entry) } == true) {
                RecordingCatalog.removeCopyByUri(context, uri.toUri(), CascadeReason.USER_DELETE)?.let { RecordingSidecars.deleteOrphanedFor(context, listOf(it)) }
                return@forEach
            }
            if (entry != null && ForgottenRecordings.park(context, entry) == null && TranscriptRekey.hasData(context, entry.displayName)) {
                // The data is still under the name and could not be set aside: forgetting the row now would leave it where a new
                // file of that name could pick it up. The row stays; the next rescan tries again.
                journal(context, SafeLine.of(LibraryLines.RESCAN_DATA_NOT_SET_ASIDE, Arg.recording(entry.displayName)))
                return@forEach
            }
            RecordingCatalog.removeCopyByUri(context, uri.toUri(), reason = null)
        }
    }

    enum class RenameResult { RELINKED, NOT_LINKED, DEFERRED }

    /**
     * Moves a renamed recording's data and catalog row to its new name, all or nothing across the two databases:
     * the old row must exist, the data moves first, and if the row then cannot move the data goes back. A file that is
     * being transcribed is [RenameResult.DEFERRED] (its run names the old file). Nothing is ever deleted here.
     */
    internal suspend fun applyRename(
        context: Context,
        rename: RenameMatcher.Rename,
        catalogRename: suspend (Context, String, String, Uri, Long, Long) -> Boolean = RecordingCatalog::renameLocal,
    ): RenameResult {
        val from = rename.from.displayName
        val to = rename.to.name
        val shownFrom = Arg.recording(from)
        // BabApps #582 D14: the check and every database write of the rename run in ONE delete-lock section, the one a merge or un-merge
        // takes its claim in, so a call claimed meanwhile is never renamed under its run. Provider I/O (the re-route, sidecars) follows it.
        val linked = RecordingDeleter.withDeleteLock { relinkLocked(context, rename, from, to, shownFrom, catalogRename) }
        if (linked != RenameResult.RELINKED) return linked
        // The Drive copy could not be renamed with the call: the row tracks it under the old name, and one upload of the new name is queued
        // (the router follows the chosen target and schedule), which settles it (N2-003, BabApps #431).
        // Never for a file CallVault did not write (round 2, L8, T5): Immediate mode never uploads one; the stale reference just stays.
        if (RecordingCatalog.all(context).firstOrNull { it.displayName == to }?.driveNameStale == true &&
            com.baba.callvault.system.storage.FileOwnership.classOfOne(context, to) != com.baba.callvault.system.storage.Ownership.FOREIGN
        ) {
            val mime = if (to.endsWith(".ogg", ignoreCase = true)) "audio/ogg" else "audio/mp4"
            runCatchingSuspend { com.baba.callvault.system.storage.StorageRouter.route(context, rename.to.uri.toUri(), to, mime) }
                .onFailure { AppLogger.w(TAG, "Could not queue the upload of a renamed call: ${it.javaClass.simpleName}") }
        }
        val sidecars = runCatchingSuspend { RecordingSidecars.renameFor(context, from, to) }.getOrDefault(0)
        journal(context, SafeLine.of(LibraryLines.RESCAN_RELINKED, shownFrom, Arg.recording(to), Arg.count(sidecars)))
        return RenameResult.RELINKED
    }

    /** Part (a) of [applyRename]: runs inside the delete lock; database and in-memory work only, no provider I/O (D14). */
    private suspend fun relinkLocked(
        context: Context, rename: RenameMatcher.Rename, from: String, to: String, shownFrom: Arg,
        catalogRename: suspend (Context, String, String, Uri, Long, Long) -> Boolean,
    ): RenameResult {
        if (com.baba.callvault.data.merge.MergeGuard.refuse(context, from, com.baba.callvault.data.merge.MergeGuard.Act.RENAME) ||
            com.baba.callvault.data.merge.MergeGuard.refuse(context, to, com.baba.callvault.data.merge.MergeGuard.Act.RENAME)
        ) return RenameResult.DEFERRED
        if (TranscriptionInFlight.isAmong(listOf(from, to))) {
            journal(context, SafeLine.of(LibraryLines.RESCAN_RENAME_TRANSCRIBING, shownFrom))
            return RenameResult.DEFERRED
        }
        if (RecordingCatalog.contains(context, from) != true) {
            journal(context, SafeLine.of(LibraryLines.RESCAN_RENAME_NO_ROW, shownFrom))
            return RenameResult.NOT_LINKED
        }
        if (!TranscriptRekey.rename(context, from, to)) {
            journal(context, SafeLine.of(LibraryLines.RESCAN_RENAME_DATA_NOT_MOVED, shownFrom))
            return RenameResult.NOT_LINKED
        }
        val moved = runCatchingSuspend {
            catalogRename(context, from, to, rename.to.uri.toUri(), rename.to.sizeBytes, rename.to.lastModified)
        }.getOrDefault(false)
        if (!moved) {
            val back = TranscriptRekey.rename(context, to, from)
            journal(context, SafeLine.of(LibraryLines.RESCAN_RENAME_ROW_NOT_MOVED, Arg.flag(back), shownFrom))
            return RenameResult.NOT_LINKED
        }
        // What else is keyed by the name. Each is best effort and logged; the call itself is already re-linked.
        runCatchingSuspend { RecordingDatabase.get(context).mergePartDao().renamePart(from, to) }
            .onFailure { AppLogger.w(TAG, "Could not re-key a renamed part in its merge manifest: ${it.message}") }
        runCatching { TranscriptionScheduler.renameParked(context, from, to) }
            .onFailure { AppLogger.w(TAG, "Could not re-key a parked transcription run: ${it.message}") }
        // Work queued under the old name follows the recording (G10 §3.2, N2-104): its run, claim and both Stops resolve it.
        if (!runCatchingSuspend { com.baba.callvault.transcription.RenameForwarding.commit(context, from, to) }.getOrDefault(false)) {
            journal(context, SafeLine.of(LibraryLines.RESCAN_RENAME_FORWARDING_NOT_SAVED))
        }
        // The old name's finished passes (G10 §3.2, §4.4): their key holds the old name, so nothing can ever resume from them.
        com.baba.callvault.transcription.PassCheckpoint.deleteFor(context, listOf(from))
        return RenameResult.RELINKED
    }

    /**
     * Whether the recording at [uri], which just failed to play, is proven gone and may be forgotten (review C5).
     *
     * The same two proofs as the rescan: [uri] must be a catalogued DEVICE copy whose own folder is still readable,
     * and the document itself must answer "file not found". A revoked grant or a removed SD card fails the folder
     * proof, and a Drive copy is never judged here: [DriveCatalogRepair.forgetDeleted] does that with its own two
     * proofs. Forgetting the row also deletes its transcript, notes, tags and star, so any doubt keeps it.
     * Off the main thread; never throws.
     */
    suspend fun isProvenMissingDeviceCopy(context: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val s = uri.toString()
            if (RecordingCatalog.all(context).none { it.localUri == s }) {
                AppLogger.i(TAG, "Playback failed on a copy that is not a catalogued device copy; kept")
                return@withContext false
            }
            val folder = treeOf(uri)
            if (!SafHelper.isFolderValid(context, folder)) {
                AppLogger.i(TAG, "Playback failed and the copy's folder is not readable (grant lost or card removed); kept")
                return@withContext false
            }
            isGone(context, uri).also { gone ->
                if (!gone) AppLogger.i(TAG, "Playback failed but the file is still there; kept")
            }
        }.getOrElse {
            AppLogger.w(TAG, "Could not check a recording that failed to play; kept: ${it.message}")
            false
        }
    }

    /** The tree a document URI was granted under, or null when it is not a tree document. Never throws. */
    internal fun treeOf(uri: Uri): Uri? = runCatching {
        if (!DocumentsContract.isTreeUri(uri)) null
        else DocumentsContract.buildTreeDocumentUri(uri.authority, DocumentsContract.getTreeDocumentId(uri))
    }.getOrNull()

    /** Whether [uri] is a document of the tree [treeId] on [authority]. Never throws. */
    private fun isUnderTree(uri: String, authority: String?, treeId: String): Boolean = runCatching {
        val u = uri.toUri()
        u.authority == authority && DocumentsContract.isTreeUri(u) && DocumentsContract.getTreeDocumentId(u) == treeId
    }.getOrDefault(false)

    /**
     * Whether the provider's IllegalArgumentException is its way of saying "no such file".
     *
     * Never for "No root for …" (BabApps #557): Android's storage provider says that when the VOLUME is gone (an SD card removed or
     * not mounted yet), wrapped the same way ("…: java.io.FileNotFoundException: No root for 1234-5678"). The file may be on the card.
     */
    internal fun isMissingFileReport(e: IllegalArgumentException): Boolean {
        val chain = generateSequence<Throwable>(e) { it.cause }.toList()
        if (chain.any { it.message?.contains(NO_ROOT) == true }) return false
        return chain.any { it is FileNotFoundException } || e.message?.contains("FileNotFoundException") == true
    }

    /** ExternalStorageProvider's words for a volume it cannot find (an SD card not mounted): never a missing file. */
    private const val NO_ROOT = "No root for"

    /** Names in the folder, or null when the query failed (DocumentFile.listFiles would say "empty"). */
    private fun listedNames(context: Context, folder: Uri): Set<String>? = runCatching { listedNamesOrThrow(context, folder, null) }.getOrNull()

    /**
     * Names in [folder], or null when the provider gave no full answer: no cursor, or one that says it is still loading or had an
     * error (a partial listing must never read as "the name is absent"). Throws what the provider throws.
     */
    internal fun listedNamesOrThrow(
        context: Context, folder: Uri, signal: android.os.CancellationSignal?, parentId: String = DocumentsContract.getTreeDocumentId(folder),
    ): Set<String>? = (listFolderOrThrow(context, folder, signal, parentId) as? FolderListing.Names)?.names

    /** One folder listing: the names, a partial answer (still loading or an error flagged by the provider), or no cursor. */
    internal sealed interface FolderListing {
        data class Names(val names: Set<String>) : FolderListing
        object Partial : FolderListing
        object NoCursor : FolderListing
    }

    /** [listedNamesOrThrow] that tells a partial answer (UNKNOWN to a caller) from no answer. Throws what the provider throws. */
    internal fun listFolderOrThrow(context: Context, folder: Uri, signal: android.os.CancellationSignal?, parentId: String): FolderListing {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, parentId)
        return context.contentResolver.query(
            children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null, signal,
        )?.use { c ->
            val extras = c.extras
            if (extras != null && (extras.containsKey(DocumentsContract.EXTRA_LOADING) || extras.containsKey(DocumentsContract.EXTRA_ERROR))) return FolderListing.Partial
            FolderListing.Names(buildSet { while (c.moveToNext()) c.getString(0)?.takeUnless { com.baba.callvault.system.storage.RecordingNames.isNeverARecording(it) }?.let { add(it) } })
        } ?: FolderListing.NoCursor
    }

    /**
     * Only a "file not found" from the document itself counts; any other failure keeps the copy. The open runs under the document
     * probe's bound (BabApps #557 round 2): a provider that does not answer, or whose slots are all stuck, is "not gone".
     */
    private fun isGone(context: Context, uri: Uri): Boolean =
        when (val r = com.baba.callvault.system.storage.DocumentProbe.bounded(context, uri.authority.orEmpty()) { isGoneUnbounded(context, uri) }) {
            is com.baba.callvault.system.storage.DocumentProbe.Bounded.Value -> r.value
            is com.baba.callvault.system.storage.DocumentProbe.Bounded.Failed -> false
        }

    private fun isGoneUnbounded(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { false } ?: false
    } catch (e: FileNotFoundException) {
        true
    } catch (e: IllegalArgumentException) {
        // How Android's own storage provider reports a missing file inside a tree: "Failed to determine if
        // primary:Recordings/x.ogg is child of primary:Recordings: FileNotFoundException: Missing file" (OP9,
        // Android 14), with the FileNotFoundException written into the message rather than kept as the cause. Only
        // that counts; the folder itself was just found readable, so it is the file that is missing.
        isMissingFileReport(e)
    } catch (e: Exception) {
        AppLogger.d(TAG, "Kept one copy, presence unknown: ${e.javaClass.simpleName}")
        false
    }
}
