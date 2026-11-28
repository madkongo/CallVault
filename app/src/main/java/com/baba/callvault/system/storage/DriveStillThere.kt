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
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines

/**
 * Q36 (round 4), part (b): right before retention or the size cap deletes a phone copy, ONE metadata check of the Drive copy by its
 * URI (MSG_STAT, in the copier) must show it still there with the evidenced size. Gone, a different size, no validated network, no
 * answer: the phone copy stays. One copier per run, opened on first use and closed by [close]; counts logged once by [logOnce].
 */
internal class DriveStillThere(private val context: Context) {
    private var copier: DriveCopier? = null
    private var gone = 0
    private var changed = 0
    private var unknown = 0

    suspend fun confirms(entry: RecordingEntry): Boolean {
        val uri = entry.driveUri ?: return false
        val expected = entry.driveEvidenceSize ?: return false
        val stat = statForTest?.invoke(Uri.parse(uri)) ?: realStat(Uri.parse(uri)) ?: return false.also { unknown++ }
        val evidenceMtime = entry.driveEvidenceMtime
        return when {
            stat.presence == DriveCopyProtocol.Presence.GONE -> false.also { gone++ }
            stat.presence != DriveCopyProtocol.Presence.PRESENT -> false.also { unknown++ }
            // Round 4b: an UPLOAD's evidence also holds the document's lastModified; it must be unchanged (and readable) too.
            stat.size == expected && evidenceMtime == DriveEvidence.NO_MTIME -> true // no lastModified at the proof: size only (round 5b)
            stat.size == expected && evidenceMtime != null && stat.mtime == evidenceMtime -> true
            evidenceMtime != null && stat.mtime <= 0L && stat.size == expected -> false.also { unknown++ }
            else -> false.also {
                changed++
                // The Drive copy changed since its evidence was taken: downgrade it, so nothing relies on it until a new proof or upload.
                com.baba.callvault.utils.runCatchingSuspend {
                    com.baba.callvault.data.recordings.db.RecordingDatabase.get(context).recordingDao().clearDriveEvidence(entry.displayName)
                }
            }
        }
    }

    /** The run's copier, opened on first use (the on-demand proof shares it). */
    fun copier(): DriveCopier = copier ?: (copierForTest?.invoke(context) ?: DriveCopyClient(context, honorStop = false)).also { copier = it }

    private suspend fun realStat(uri: Uri): DriveCopyProtocol.Stat? {
        if (!DocumentProbe.networkValidated(context)) return null // Drive unreachable: unknown, keep
        val outcome = copier().call(DriveCopyProtocol.MSG_STAT, DriveCopyProtocol.statRequest(uri), STAT_TIMEOUT_MS)
        return (outcome as? DriveCopyClient.Outcome.Reply)?.let { DriveCopyProtocol.readStat(it.data) }
    }

    fun logOnce() {
        if (gone + changed + unknown > 0) {
            UsbDebuggingEvents.record(context, SafeLine.of(DriveLines.STILL_THERE_KEPT, Arg.count(gone), Arg.count(changed), Arg.count(unknown)))
        }
    }

    fun close() { copier?.close(); copier = null }

    companion object {
        private const val STAT_TIMEOUT_MS = 15_000L

        /** Tests only: the stat answer per Drive URI (null answer = no reply). */
        @androidx.annotation.VisibleForTesting
        @Volatile internal var statForTest: ((Uri) -> DriveCopyProtocol.Stat?)? = null

        /** Tests only: the run's copier (the on-demand proofs). */
        @androidx.annotation.VisibleForTesting
        @Volatile internal var copierForTest: ((Context) -> DriveCopier)? = null
    }
}
