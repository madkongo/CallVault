/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.AppLogger

/**
 * Runs [ReleaseProof] with the real reads (one pair of dumps, then the recording monitor over the binder, BabApps #545 S1-M6): `dumpsys media.audio_policy` and `dumpsys media.audio_flinger`, each bounded by
 * [ReleaseProof.READ_MS] through [BoundedProcess] (a timed-out dump is killed and its text is not used). A read that cannot start
 * is a read that gave nothing, so UNPROVEN (READ_TIMEOUT), never "gone".
 */
internal object ReleaseProofRunner {
    private const val TAG = "CV:ReleaseProof"
    private const val DUMPSYS = "/system/bin/dumpsys"

    fun run(sessions: Set<Int>, shouldStop: () -> Boolean): ProofResult {
        // Debug only (#400 device runs): the proof says the input is still listed, so the takeover must end loudly, as today.
        if (DebugFaults.current().has(DebugFaults.Fault.TAKEOVER_PROOF_UNPROVEN)) return ProofResult.Unproven(ProofCode.STILL_LISTED)
        return prove(sessions, shouldStop)
    }

    private fun prove(sessions: Set<Int>, shouldStop: () -> Boolean): ProofResult = ReleaseProof.prove(
        sessions = sessions,
        shouldStop = shouldStop,
        readPolicy = { read("media.audio_policy") },
        readFlinger = { read("media.audio_flinger") },
        readListed = { VoipCallCandidatesReads.recordingSessionIds(ReleaseProof.BINDER_READ_MS)?.let { listed -> sessions.any { it in listed } } },
        now = android.os.SystemClock::elapsedRealtime,
        sleep = { Thread.sleep(it) },
    )

    private fun read(service: String): String? = try {
        BoundedProcess.runText(arrayOf(DUMPSYS, service), ReleaseProof.READ_MS, TAG)
    } catch (e: java.io.IOException) {
        AppLogger.w(TAG, "$service could not be read: ${e.javaClass.simpleName}")
        null
    }
}
