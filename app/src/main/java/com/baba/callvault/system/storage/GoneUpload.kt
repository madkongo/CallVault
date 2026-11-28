/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine

/**
 * The ONE upload after a GONE proof (G16 §4.3 T4 row GONE; round 2, C1), shared by the sweep and the Immediate catch-up so they cannot
 * drift: the listing showed the name with an equal size but the open threw FileNotFound on a validated network, so the listing lied.
 * The file is copied through the copier the caller already holds with NO name lookup and NO existing copy (`existing = null`,
 * `lookup = false`); a reply of "already present" is not trusted (it can only come from the same lying entry) and stamps nothing; the
 * device copy is NEVER deleted here (a later T4 judges the new upload with its own two sightings and proof).
 */
internal object GoneUpload {

    /** True when a fresh copy was made and stamped (without touching the device copy). */
    @LegacyAlwaysOnLine
    suspend fun upload(context: Context, copier: DriveCopier, c: MoveProof.Candidate, driveFolder: Uri, journal: (String) -> Unit): Boolean {
        // One upload per name at a time (round 3, R2-L2): a sweep and a catch-up, or two catch-ups, never upload one name twice at once.
        if (!synchronized(inFlight) { inFlight.add(c.name) }) {
            journal("copy ${CallEndLog.safeName(c.name)} after a GONE proof: another upload of it is running; skipped")
            return false
        }
        try {
            return uploadOnce(context, copier, c, driveFolder, journal)
        } finally {
            synchronized(inFlight) { inFlight.remove(c.name) }
        }
    }

    private val inFlight = HashSet<String>()

    @LegacyAlwaysOnLine
    private suspend fun uploadOnce(context: Context, copier: DriveCopier, c: MoveProof.Candidate, driveFolder: Uri, journal: (String) -> Unit): Boolean {
        val mime = com.baba.callvault.utils.runCatchingSuspend { DocumentFile.fromSingleUri(context, c.deviceUri)?.type }.getOrNull() ?: DEFAULT_MIME
        val request = DriveCopyProtocol.Request(c.deviceUri, driveFolder, c.name, mime, c.deviceSize, existing = null, existingSize = -1L, staging = null, lookup = false)
        val outcome = copier.call(DriveCopyProtocol.MSG_COPY, DriveCopyProtocol.copyRequest(request), CloudCopyPolicy.fileTimeoutMs(c.deviceSize))
        val reply = (outcome as? DriveCopyClient.Outcome.Reply)?.let { DriveCopyProtocol.readCopyReply(it.data, c.name) }
        val copied = reply?.result as? SafHelper.CopyResult.Copied
        val safe = CallEndLog.safeName(c.name)
        if (copied == null) {
            val why = when (reply?.result) {
                is SafHelper.CopyResult.AlreadyPresent -> "the copier answered 'already there', which a GONE proof does not trust; nothing stamped"
                null -> "no answer from the copier"
                else -> "the copy failed"
            }
            journal("copy $safe after a GONE proof: $why; the device copy is kept and the next run retries")
            return false
        }
        RecordingCatalog.markDrive(context, c.name, copied.uri, CloudCopyPolicy.driveSizeToRecord(reply.driveSize), deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        DriveEvidence.record(context, c.name, copied.uri, c.deviceSize, DriveEvidence.UPLOAD, reply.driveSize, reply.driveMtime)
        journal("copy $safe after a GONE proof -> uploaded again; the device copy is kept")
        return true
    }

    private const val DEFAULT_MIME = "audio/ogg"
}
