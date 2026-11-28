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
import com.baba.callvault.data.recordings.DrivePresencePass
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.DriveCopyProtocol.Verify
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine

/**
 * The same-run proof every copy path needs before it removes a phone copy (Q36, round 3): a name lookup, a listing or a size the copier
 * read back is never enough. One MSG_VERIFY per [DriveCopyProtocol.PROOF_MODE] through the copier the caller already holds, against
 * the device file's key read here. Only VERIFIED lets the caller delete. Proofs run on an unmetered, validated network only (L9); with
 * none, nothing is proven ([Outcome.notRun]) and the phone copy stays; T4 moves it later.
 */
internal object CopyProof {
    private const val STAT_TIMEOUT_MS = 15_000L

    data class Outcome(val answer: Verify?, val why: String, val mtime: Long = -1L) {
        val verified: Boolean get() = answer == Verify.VERIFIED
        val notRun: Boolean get() = answer == null
    }

    /** Tests only: the network and the device side of the proof. Null (the real ones) in the app. */
    @androidx.annotation.VisibleForTesting
    @Volatile internal var networkForTest: (() -> DrivePresencePass.Network)? = null

    @androidx.annotation.VisibleForTesting
    @Volatile internal var deviceForTest: MoveProof.DeviceSide? = null

    @LegacyAlwaysOnLine
    suspend fun verify(context: Context, copier: DriveCopier, name: String, deviceUri: Uri, deviceSize: Long, driveUri: Uri, journal: (String) -> Unit): Outcome {
        val net = networkForTest?.invoke() ?: DrivePresencePass.Network.read(context)
        if (!(net.validated && net.unmetered)) return Outcome(null, "no unmetered validated network for the proof")
        val mode = DriveCopyProtocol.PROOF_MODE
        val device = deviceForTest ?: MoveProof.RealDevice(context)
        val key = runCatchingSuspend { device.key(deviceUri, deviceSize, mode) }.getOrNull()
            ?: return Outcome(Verify.UNKNOWN, "the device file could not be read")
        val timeout = if (mode == DriveCopyProtocol.ProofMode.STREAMED) MoveProof.STREAMED_TIMEOUT_MS else CloudCopyPolicy.fileTimeoutMs(deviceSize)
        val outcome = copier.call(
            DriveCopyProtocol.MSG_VERIFY, DriveCopyProtocol.verifyRequest(DriveCopyProtocol.VerifyRequest(driveUri, deviceSize, key, mode)), timeout,
        )
        val reply = (outcome as? DriveCopyClient.Outcome.Reply)?.let { DriveCopyProtocol.readVerifyReply(it.data) }
        val answer = reply?.answer ?: Verify.UNKNOWN
        journal("copy proof ${CallEndLog.safeName(name)}: $answer bytes_read=${reply?.bytesRead ?: 0} ms=${reply?.ms ?: timeout} mode=$mode")
        // Round 5 (L1): a proof's evidence also holds the document's lastModified, read by URI right after the proof.
        val mtime = if (answer == Verify.VERIFIED) statMtime(copier, driveUri) else -1L
        return Outcome(answer, "the in-run proof answered ${answer.name}", mtime)
    }

    /** The Drive document's lastModified by URI (MSG_STAT in the copier), or -1 when unknown. */
    suspend fun statMtime(copier: DriveCopier, driveUri: Uri): Long {
        val outcome = copier.call(DriveCopyProtocol.MSG_STAT, DriveCopyProtocol.statRequest(driveUri), STAT_TIMEOUT_MS)
        val stat = (outcome as? DriveCopyClient.Outcome.Reply)?.let { DriveCopyProtocol.readStat(it.data) } ?: return -1L
        return if (stat.presence == DriveCopyProtocol.Presence.PRESENT) stat.mtime else -1L
    }
}
