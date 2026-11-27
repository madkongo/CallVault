/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.TranscriptRekey
import android.net.Uri
import android.provider.DocumentsContract
import com.baba.callvault.system.storage.SafHelper
import java.io.FileNotFoundException
import androidx.core.net.toUri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Re-points catalog rows whose Drive URI was issued under a folder grant we no longer hold.
 *
 * **Why a stored Drive URI stops working.** Google Drive's SAF document URIs carry the account slot they
 * were issued for — `…/tree/acc=1;doc=encoded=…`. That slot is an index, not an identity, and Drive
 * renumbers it when accounts are added, removed or re-ordered. Measured on 2026-08-04: every stored URI
 * pointed at `acc=1`, the live grant was `acc=4`, and every Drive call threw
 * `SecurityException: Permission Denial` — uploads, deletes and folder listings alike. Re-picking the
 * folder in Settings restores the grant, but does nothing for the URIs already written into the catalog.
 *
 * **Why that would otherwise be permanent.** A row holding a dead Drive URI is stuck between the two
 * halves of the retention sweep: the catalog pass tries the dead URI and fails for ever, while the
 * untracked pass skips the file because the row claims a Drive copy already exists. The recording becomes
 * undeletable — the same shape of trap that stranded 124 files, arrived at from the other direction.
 *
 * So each sweep re-points what it can and forgets only what is genuinely absent, and the file is then
 * governed normally again.
 */
object DriveCatalogRepair {

    private const val TAG = "CV:DriveRepair"

    /**
     * Matches stale rows against the live folder listing by display name, re-pointing each to its real
     * URI. A row it cannot find keeps its Drive reference unless it still has a device copy; see [repairFor].
     *
     * Enumerates the Drive folder itself rather than sharing the sweep's later listing: this runs once a
     * day, off the recording path, and the sweep's own scan has to see the repaired state rather than the
     * one this started from. Never throws; returns how many rows were changed.
     */
    suspend fun reconcile(context: Context): Int = withContext(Dispatchers.IO) {
        runCatching {
            val folder = AppPreferences(context).getDriveFolderUri() ?: return@withContext 0
            val folderUri = folder.toString()
            val stale = RecordingCatalog.all(context)
                .mapNotNull { row -> row.driveUri?.let { uri -> row to uri } }
                .filter { (_, uri) -> isStaleReference(uri, folderUri) }
            if (stale.isEmpty()) return@withContext 0

            val live = RecordingsRepository.enumerateFolder(context, folder).associateBy { it.displayName }
            var repointed = 0
            var forgotten = 0
            var kept = 0
            for ((row, driveUri) in stale) {
                when (repairFor(row, live.keys)) {
                    Repair.REPOINT -> {
                        val match = live.getValue(row.displayName)
                        RecordingCatalog.markDrive(
                            context = context,
                            displayName = row.displayName,
                            driveUri = match.uri,
                            driveSizeBytes = match.sizeBytes.takeIf { it > 0L },
                            deleteLocalAfter = false,
                            lastModified = row.lastModified,
                        )
                        repointed++
                    }
                    // The device copy keeps the row (and its transcript); only the dead reference goes, and
                    // the sync sweep sends the device copy to the current folder.
                    Repair.DROP_REFERENCE -> {
                        RecordingCatalog.removeCopyByUri(context, driveUri.toUri(), reason = null)
                        forgotten++
                    }
                    Repair.KEEP -> kept++
                }
            }
            if (kept > 0) {
                AppLogger.i(
                    TAG,
                    "Kept $kept stale Drive reference(s): Drive-only recordings, or no listing to judge them by " +
                        "(listed ${live.size}); absence from this folder does not prove them deleted",
                )
            }
            AppLogger.i(TAG, "Drive references repaired: $repointed re-pointed, $forgotten forgotten")
            repointed + forgotten
        }.getOrElse {
            AppLogger.w(TAG, "Could not repair Drive references: ${it.message}")
            0
        }
    }

    /** What [reconcile] does with one stale Drive reference. */
    internal enum class Repair { REPOINT, DROP_REFERENCE, KEEP }

    /**
     * The repair for one stale [row], given the names in the current Drive folder (review C8).
     *
     * Found by name: re-point it. Not found: the row is forgotten only as far as is safe. Absence from the CURRENT
     * folder is no proof the file is gone (picking a different Drive folder makes every old reference absent), so a
     * Drive-only row is kept as it is, transcript and all; [forgetDeleted] decides those with its own two proofs. A
     * row that still has its device copy loses just the dead reference. An empty listing (failed or genuinely
     * empty) is no evidence at all, so nothing is dropped.
     */
    internal fun repairFor(row: RecordingEntry, liveNames: Set<String>): Repair = when {
        row.displayName in liveNames -> Repair.REPOINT
        liveNames.isEmpty() -> Repair.KEEP
        row.localUri != null -> Repair.DROP_REFERENCE
        else -> Repair.KEEP
    }

    /**
     * Whether [documentUri] was issued under a different SAF tree than [folderUri] — i.e. a grant we no
     * longer hold.
     *
     * Compared rather than probed on purpose. A failed call cannot tell "this URI is dead" from "Drive is
     * offline", and clearing a row on a transient failure is how recordings got lost in the first place;
     * the tree the URI was minted under is a fact we can read locally, with no network and no ambiguity.
     * Anything without a tree segment is left alone — unjudged rather than assumed stale.
     */
    internal fun isStaleReference(documentUri: String, folderUri: String): Boolean {
        val docTree = treeIdOf(documentUri) ?: return false
        val folderTree = treeIdOf(folderUri) ?: return false
        return authorityOf(documentUri) != authorityOf(folderUri) || docTree != folderTree
    }

    /** The `tree/<id>` segment of a SAF URI, or null when it has none (e.g. a plain document URI). */
    private fun treeIdOf(uri: String): String? {
        val marker = "/tree/"
        val start = uri.indexOf(marker)
        if (start < 0) return null
        return uri.substring(start + marker.length).substringBefore('/').takeIf { it.isNotEmpty() }
    }

    /** The authority of a `content://authority/…` URI, or null when it does not look like one. */
    private fun authorityOf(uri: String): String? {
        val start = uri.indexOf("://")
        if (start < 0) return null
        return uri.substring(start + 3).substringBefore('/').takeIf { it.isNotEmpty() }
    }

    // ---- Copies deleted in Drive itself ---------------------------------------------------------------

    /** What asking Drive about one document said. Only [GONE] ever lets a reference be forgotten. */
    enum class Presence { PRESENT, GONE, UNKNOWN }

    /** How often [forgetDeletedIfDue] looks: it lists the Drive folder, which is not free. */
    private const val CHECK_EVERY_MS = 6L * 60 * 60 * 1000
    private const val STATE_FILE = "cv_drive_presence"
    private const val KEY_CHECKED_AT = "checked_at"

    /**
     * Forgets Drive copies that were deleted in Drive itself, at most every [CHECK_EVERY_MS].
     *
     * Before this nothing ever noticed: a recording deleted (or binned) in Drive stayed in the list for good,
     * pointing at nothing (OP9, 2026-11-03, after the Drive test folder was binned). [reconcile] only fixes
     * references minted under an old folder grant, and only on the retention sweep, which does not run at all
     * when recordings are kept forever. Called when the list loads. Never throws; returns how many copies
     * were forgotten.
     */
    suspend fun forgetDeletedIfDue(context: Context, now: Long = System.currentTimeMillis()): Int {
        val state = context.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE)
        if (now - state.getLong(KEY_CHECKED_AT, 0L) < CHECK_EVERY_MS) return 0
        state.edit().putLong(KEY_CHECKED_AT, now).apply()
        return forgetDeleted(context)
    }

    /** See [forgetDeletedIfDue]; runs the check now. */
    suspend fun forgetDeleted(context: Context): Int = withContext(Dispatchers.IO) {
        runCatching {
            val folder = AppPreferences(context).getDriveFolderUri()
            val rows = RecordingCatalog.all(context).mapNotNull { row -> row.driveUri?.let { row.displayName to it } }
            if (rows.isEmpty()) return@withContext 0
            val answer = if (SafHelper.isFolderValid(context, folder)) listedNames(context, folder) else Listed.Unavailable
            if (answer == Listed.Loading) {
                // A cloud provider's partial answer is no listing at all: every name missing from it would look deleted, and
                // the blind open-checks that follow can download documents. Nothing is judged now; the next pass retries
                // (N2-029, BabApps #431).
                UsbDebuggingEvents.record(context, "drive: presence check postponed, the provider is still loading the folder; nothing was judged")
                return@withContext 0
            }
            val listed = (answer as? Listed.Names)?.names
            val blind = listed.isNullOrEmpty()
            val unmetered = !blind || isUnmetered(context)
            val gone = goneCopies(rows, listed, unmetered) { presence(context, it.toUri()) }
            gone.forEach { forgetGoneCopy(context, it) }
            if (blind) {
                // Always on: this is the one time the check works without a folder listing, and a user may ask why.
                com.baba.callvault.integrations.adb.UsbDebuggingEvents.record(
                    context,
                    "drive: presence check without a folder listing (${listed?.size ?: "unavailable"}): " +
                        (if (unmetered) "checked up to $MAX_BLIND_OPENS of ${rows.size} copies, ${gone.size} gone"
                        else "skipped, the connection is metered or absent"),
                )
            }
            AppLogger.i(
                TAG,
                "Drive presence check: ${rows.size} Drive copies, folder listing " +
                    "${listed?.size ?: "unavailable"}, ${gone.size} deleted in Drive and forgotten",
            )
            gone.size
        }.getOrElse {
            AppLogger.w(TAG, "Drive presence check failed: ${it.message}")
            0
        }
    }

    /** The presence probe, replaceable by a test (the real one needs a validated network). */
    @androidx.annotation.VisibleForTesting
    internal var presence: (Context, Uri) -> Presence = ::presenceOf

    /**
     * Forgets one Drive copy proven gone. A copy that was the recording's LAST (a Drive-only row) first has its transcript,
     * notes, star and tags set aside under a key of their own, as the device rescan does ([ForgottenRecordings.park]); the
     * data is never cascaded away on a guess about Drive (N2-029, BabApps #431). If it cannot be set aside the row stays and
     * the next pass tries again.
     */
    private suspend fun forgetGoneCopy(context: Context, uri: String) {
        val row = RecordingDatabase.get(context).recordingDao().findByUri(uri)
        if (row != null && row.localUri == null) {
            val parked = ForgottenRecordings.park(context, row.copy(localSizeBytes = row.localSizeBytes ?: row.driveSizeBytes))
            if (parked == null && TranscriptRekey.hasData(context, row.displayName)) {
                AppLogger.w(TAG, "A call deleted in Drive has data that could not be set aside; its row is kept for the next pass")
                return
            }
        }
        RecordingCatalog.removeCopyByUri(context, uri.toUri(), reason = null)
    }

    /**
     * Which Drive copies are really gone. Two proofs are needed: the name is missing from the folder listing
     * (when one could be read; an empty or failed listing proves nothing, so then every row is a candidate),
     * AND asking Drive about that document says it does not exist. Offline, a refused grant or any doubt is
     * [Presence.UNKNOWN] and keeps the copy: forgetting a recording that is still there is the worse mistake.
     *
     * @param rows   (display name, Drive URI) of every catalogued Drive copy.
     * @param listed the names in the Drive folder, or null when the folder could not be listed.
     */
    internal fun goneCopies(
        rows: List<Pair<String, String>>,
        listed: Set<String>?,
        blindAllowed: Boolean = true,
        presence: (String) -> Presence,
    ): List<String> {
        if (!listed.isNullOrEmpty()) {
            return rows.filter { it.first !in listed }.map { it.second }.filter { presence(it) == Presence.GONE }
        }
        // No usable listing (review R22): nothing says which copies are missing, so each would be opened, and opening a
        // Drive document can download it. So: only where that is free (unmetered), at most MAX_BLIND_OPENS per run, and
        // the first copy that is still there proves the listing wrong and ends the check. The rest wait for the next run.
        if (!blindAllowed) return emptyList()
        val gone = ArrayList<String>()
        for ((_, uri) in rows.take(MAX_BLIND_OPENS)) {
            when (presence(uri)) {
                Presence.GONE -> gone += uri
                Presence.PRESENT -> break
                Presence.UNKNOWN -> Unit
            }
        }
        return gone
    }

    /** The most copies one run opens when the folder listing gave no answer (review R22). */
    internal const val MAX_BLIND_OPENS = 25

    /** True on an unmetered connection; a metered or absent one is false, so a blind check waits. */
    private fun isUnmetered(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        cm != null && cm.activeNetwork != null && !cm.isActiveNetworkMetered
    }.getOrDefault(false)

    /**
     * Names in the Drive folder, or null when it could not be listed.
     *
     * Queried directly rather than through `DocumentFile.listFiles()`, which turns a failure into an empty list:
     * here a failure is null and only a successful query can say "empty".
     */
    private fun listedNames(context: Context, folder: Uri): Listed = runCatching {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
        context.contentResolver.query(
            children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null,
        )?.use { c ->
            if (SafHelper.isLoading(c)) Listed.Loading
            else Listed.Names(buildSet { while (c.moveToNext()) c.getString(0)?.takeUnless { com.baba.callvault.system.storage.RecordingNames.isNeverARecording(it) }?.let { add(it) } })
        } ?: Listed.Unavailable
    }.getOrDefault(Listed.Unavailable)

    /** What reading the Drive folder gave: its names, a provider still loading it (no listing), or nothing. */
    private sealed interface Listed {
        data class Names(val names: Set<String>) : Listed
        data object Loading : Listed
        data object Unavailable : Listed
    }

    /**
     * Whether one Drive document still exists, by trying to open it.
     *
     * Querying its details is no proof: measured on the OP9 (2026-11-03), after a folder was deleted forever in
     * Drive the provider still returned the deleted files' cached name and size. Opening them failed with
     * FileNotFoundException ("StorageFileLoadException[io_error]"). An offline phone could fail the same way, so
     * the failure counts as [Presence.GONE] only while the phone has a validated internet connection.
     */
    internal fun presenceOf(context: Context, uri: Uri): Presence = try {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { Presence.PRESENT } ?: Presence.UNKNOWN
    } catch (e: FileNotFoundException) {
        if (isOnline(context)) Presence.GONE else Presence.UNKNOWN
    } catch (e: Exception) {
        AppLogger.d(TAG, "Drive presence unknown for one copy: ${e.javaClass.simpleName}: ${e.message}")
        Presence.UNKNOWN
    }

    /** True with a validated internet connection, so a failed open means the file, not the network. */
    private fun isOnline(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }.getOrDefault(false)
}
