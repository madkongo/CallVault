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
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingDeleter.CopyKind
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.DocState
import com.baba.callvault.system.storage.DocumentProbe
import com.baba.callvault.system.storage.DriveCopyProtocol
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Finds the one file a "This phone only" or "Drive only" delete was pinned to (G11-A, N2-026, R2-M2), before anything is
 * deleted.
 *
 * | Pinned copy | Resolution |
 * |---|---|
 * | its URI reads present and its size matches the pin | that URI |
 * | otherwise (stale: not found, or the query failed) | one listing of that copy's folder: candidates with the recording's
 *   name and the pinned size, and for the device copy the stored fingerprint's content key when one is stored |
 * | exactly one candidate | that URI |
 * | none, several, or the listing failed | UNKNOWN: nothing is deleted |
 *
 * When the resolved URI is not the row's stored one, the row is re-pointed to it first (L3), so the deleter's `findByUri`
 * finds the row and crosses off the right copy; a re-point that fails is UNKNOWN. Every provider read is bounded
 * ([BOUND_MS]) and off the main thread; `DocumentFile.exists()` is never used.
 */
object PinnedCopyResolver {

    /** One copy as the dialog saw it: its URI and size. */
    data class CopyPin(val uri: String, val size: Long?)

    sealed interface Resolution {
        data class Resolved(val uri: Uri) : Resolution
        object Unknown : Resolution
    }

    /** How long each provider read may take before it counts as UNKNOWN. */
    private const val BOUND_MS = 5_000L

    suspend fun resolve(context: Context, name: String, kind: CopyKind, pin: CopyPin): Resolution = withContext(Dispatchers.IO) {
        val resolved = runCatchingSuspend { find(context, name, kind, pin) }.getOrNull()
        if (resolved == null || !repoint(context, name, kind, resolved)) {
            val side = if (kind == CopyKind.DEVICE) LibraryLines.DELETE_PINNED_COPY_UNRESOLVED_DEVICE else LibraryLines.DELETE_PINNED_COPY_UNRESOLVED_DRIVE
            CallEndLog.record(context, SafeLine.of(side))
            return@withContext Resolution.Unknown
        }
        Resolution.Resolved(resolved)
    }

    private suspend fun find(context: Context, name: String, kind: CopyKind, pin: CopyPin): Uri? {
        val uri = Uri.parse(pin.uri)
        val present = bounded { io.state(context, uri) } == DocState.PRESENT
        // An older row with no stored size (review L3): the URI reading PRESENT is the whole identity there is.
        val size = pin.size ?: return uri.takeIf { present }
        if (present && bounded { io.size(context, uri) } == size) return uri
        val prefs = AppPreferences(context)
        val folder = (if (kind == CopyKind.DEVICE) prefs.getRecordingFolderUri() else prefs.getDriveFolderUri()) ?: return null
        val listing = bounded { io.list(context, folder) } ?: return null
        val candidates = listing.names.indices.filter { listing.names[it] == name && listing.sizes.getOrNull(it) == size }
        val stored = if (kind == CopyKind.DEVICE) storedContentKey(context, name) else null
        val matching = if (stored == null) candidates else candidates.filter { i ->
            bounded { io.contentKey(context, listing.uris[i], size, listing.lastModified.getOrElse(i) { -1L }) } == stored
        }
        matching.singleOrNull()?.let { return listing.uris[it] }
        // A device copy deleted outside the app (BabApps #557): only after the search by name, size and content key found NO candidate
        // in a listing that worked, the pinned URI itself, proven GONE with the deleter's two proofs, is what the delete crosses off.
        if (candidates.isEmpty() && !present && kind == CopyKind.DEVICE && bounded { io.deviceCopyGone(context, uri, name) } == true) return uri
        return null
    }

    /** The stored fingerprint's content key (bytes only, no time), or null when none is stored or it cannot be read. */
    private suspend fun storedContentKey(context: Context, name: String): String? =
        runCatchingSuspend { RecordingDatabase.get(context).recordingDao().findByName(name)?.fingerprint }.getOrNull()
            ?.let { FileFingerprint.parse(it)?.contentKey() }

    /** Points the row's [kind] copy at [resolved] when it holds another URI. False when the row could not be updated. */
    private suspend fun repoint(context: Context, name: String, kind: CopyKind, resolved: Uri): Boolean = runCatchingSuspend {
        val dao = RecordingDatabase.get(context).recordingDao()
        val row = dao.findByName(name) ?: return@runCatchingSuspend false
        val current = if (kind == CopyKind.DEVICE) row.localUri else row.driveUri
        if (current == resolved.toString()) return@runCatchingSuspend true
        dao.upsert(if (kind == CopyKind.DEVICE) row.copy(localUri = resolved.toString()) else row.copy(driveUri = resolved.toString()))
        true
    }.getOrDefault(false)

    private suspend fun <T> bounded(read: () -> T): T? = withTimeoutOrNull(BOUND_MS) { runInterruptible { read() } }

    /** The provider reads. A seam for tests; always the SAF one. */
    internal interface Io {
        fun state(context: Context, uri: Uri): DocState
        fun size(context: Context, uri: Uri): Long?
        fun list(context: Context, folder: Uri): DriveCopyProtocol.Listing?
        fun contentKey(context: Context, uri: Uri, size: Long, modifiedMs: Long): String?

        /** Whether the device copy at [uri] named [name] is proven GONE ([DeviceCopyCheck]); false (never "gone") by default. */
        fun deviceCopyGone(context: Context, uri: Uri, name: String): Boolean = false
    }

    @androidx.annotation.VisibleForTesting
    internal var io: Io = object : Io {
        override fun state(context: Context, uri: Uri) = DocumentProbe.stateOf(context, uri)

        override fun size(context: Context, uri: Uri): Long? = runCatching {
            context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
            }
        }.getOrNull()

        override fun list(context: Context, folder: Uri) = SafHelper.listChildren(context, folder)

        override fun contentKey(context: Context, uri: Uri, size: Long, modifiedMs: Long) =
            FileFingerprint.of(context, uri, size, modifiedMs)?.contentKey()

        override fun deviceCopyGone(context: Context, uri: Uri, name: String): Boolean {
            val check = DeviceCopyCheck(context)
            return try {
                check.judge(uri, name, DocumentProbe.probe(context, uri)) == DeviceCopyState.GONE
            } finally {
                check.flush() // a kept copy's reason reaches the always-on log here too
            }
        }
    }
}
