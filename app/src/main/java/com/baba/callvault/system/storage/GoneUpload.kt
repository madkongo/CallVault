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
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines

/**
 * The ONE upload after a GONE proof (G16 §4.3 T4 row GONE; round 2, C1), shared by the sweep and the Immediate catch-up so they cannot
 * drift: the listing showed the name with an equal size but the open threw FileNotFound on a validated network, so the listing lied.
 * The file is copied through the copier the caller already holds with NO name lookup and NO existing copy (`existing = null`,
 * `lookup = false`); a reply of "already present" is not trusted (it can only come from the same lying entry) and stamps nothing; the
 * device copy is NEVER deleted here (a later T4 judges the new upload with its own two sightings and proof).
 */
internal object GoneUpload {

    /** True when a fresh copy was made and stamped (without touching the device copy). */
    suspend fun upload(context: Context, copier: DriveCopier, c: MoveProof.Candidate, driveFolder: Uri, journal: (SafeLine) -> Unit): Boolean {
        // One upload per name at a time (round 3, R2-L2): a sweep and a catch-up, or two catch-ups, never upload one name twice at once.
        if (!synchronized(inFlight) { inFlight.add(c.name) }) {
            journal(SafeLine.of(DriveLines.GONE_SKIPPED_RUNNING, Arg.recording(c.name)))
            return false
        }
        try {
            return uploadOnce(context, copier, c, driveFolder, journal)
        } finally {
            synchronized(inFlight) { inFlight.remove(c.name) }
        }
    }

    private val inFlight = HashSet<String>()

    /** BabApps #582 D4: the copy and its stamp run under an upload lease; a held call is not uploaded now (the next move sees it). */
    private suspend fun uploadOnce(context: Context, copier: DriveCopier, c: MoveProof.Candidate, driveFolder: Uri, journal: (SafeLine) -> Unit): Boolean {
        val lease = UploadLeases.acquire(context, c.name, UploadLeases.maxMsFor(c.deviceSize)) ?: return false
        return try {
            uploadLeased(context, copier, c, driveFolder, journal, lease)
        } finally {
            UploadLeases.release(lease)
        }
    }

    private suspend fun uploadLeased(
        context: Context, copier: DriveCopier, c: MoveProof.Candidate, driveFolder: Uri, journal: (SafeLine) -> Unit, lease: UploadLeases.Lease,
    ): Boolean {
        val mime = com.baba.callvault.utils.runCatchingSuspend { DocumentFile.fromSingleUri(context, c.deviceUri)?.type }.getOrNull() ?: DEFAULT_MIME
        val request = DriveCopyProtocol.Request(c.deviceUri, driveFolder, c.name, mime, c.deviceSize, existing = null, existingSize = -1L, staging = null, lookup = false)
        val outcome = copier.call(DriveCopyProtocol.MSG_COPY, DriveCopyProtocol.copyRequest(request), CloudCopyPolicy.fileTimeoutMs(c.deviceSize))
        val reply = (outcome as? DriveCopyClient.Outcome.Reply)?.let { DriveCopyProtocol.readCopyReply(it.data, c.name) }
        val copied = reply?.result as? SafHelper.CopyResult.Copied
        if (copied == null) {
            val why = when (reply?.result) {
                is SafHelper.CopyResult.AlreadyPresent -> DriveLines.GONE_WHY_ALREADY_THERE
                null -> DriveLines.GONE_WHY_NO_ANSWER
                else -> DriveLines.GONE_WHY_FAILED
            }
            journal(SafeLine.of(DriveLines.GONE_NOT_UPLOADED, Arg.recording(c.name), DriveLogArgs.word(why)))
            return false
        }
        // #539 (review H2): the upload itself goes ahead (the safe direction); the stamp asks the trash first, under the delete lock, so
        // a call trashed meanwhile is never put back in the library (its new Drive copy goes to its trash entry instead).
        TrashStampGate.stampUnlessTrashed(context, TrashStampGate.Reader.GONE, c.name, copied.uri, reply.driveSize, reply.driveMtime, c.deviceUri, lease) {
            val stamped = RecordingCatalog.markDrive(context, c.name, copied.uri, CloudCopyPolicy.driveSizeToRecord(reply.driveSize), deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN, lease = lease)
            if (stamped == RecordingCatalog.StampResult.STAMPED) {
                DriveEvidence.record(context, c.name, copied.uri, c.deviceSize, DriveEvidence.UPLOAD, reply.driveSize, reply.driveMtime)
            }
            stamped
        }
        journal(SafeLine.of(DriveLines.GONE_UPLOADED, Arg.recording(c.name)))
        return true
    }

    private const val DEFAULT_MIME = "audio/ogg"
}
