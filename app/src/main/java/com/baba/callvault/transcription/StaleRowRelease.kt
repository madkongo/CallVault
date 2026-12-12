/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import androidx.work.WorkInfo

/**
 * Which stale QUEUED / RUNNING rows may be released, per name (G10 §3.4, N2-042, #271, M1). Pure: the reads are made by
 * [TranscriptionQueue.releaseStaleWork] and handed in, so every row of the table is tested without a WorkManager.
 *
 * | Reads | Action |
 * |---|---|
 * | unfinished work tagged with the name, or with a name forwarding to it | keep that row |
 * | any unfinished `TAG_RUN` work with no name tag (2.5.1 work, the queue drain `runNow(null)`) | keep every row |
 * | the nightly sweep or its retry RUNNING | keep every row |
 * | a live token for the name | keep that row |
 * | a parked (held) record for the name | keep that row |
 * | the work list UNREAD | keep every row (the caller logs it) |
 * | none of these | release |
 */
internal object StaleRowRelease {

    sealed interface Decision {
        /** Nothing is released; [reason] is a code for the line, never a name. */
        data class KeepAll(val reason: String) : Decision
        /** Release every stale row except [kept]. */
        data class KeepSome(val kept: Set<String>) : Decision
    }

    /**
     * @param work the unfinished-or-not `TAG_RUN` work, or null when it could not be read.
     * @param forwardsTo every name that forwards to the given name, the name included ([RenameForwarding]).
     */
    fun decide(
        stale: Collection<String>,
        work: List<WorkInfo>?,
        liveNames: Set<String>,
        heldNames: Set<String>?,
        forwardsTo: (String) -> Set<String>,
    ): Decision {
        if (work == null) return Decision.KeepAll("work list unread")
        if (heldNames == null) return Decision.KeepAll("held runs unread")
        val unfinished = work.filterNot { it.state.isFinished }
        val queuedNames = mutableSetOf<String>()
        for (info in unfinished) {
            // The nightly sweep sits ENQUEUED between nights; it and its one-time retry hold rows back only while RUNNING.
            val sweepLike = TranscriptionScheduler.TAG_PERIODIC in info.tags || TranscriptionTags.SWEEP_RETRY in info.tags
            if (sweepLike) {
                if (info.state == WorkInfo.State.RUNNING) return Decision.KeepAll("sweep running")
                continue
            }
            val name = TranscriptionTags.parse(info.tags).name
                // No name: 2.5.1 work (its inputs cannot be read) or the queue drain. It may be for any recording.
                ?: return Decision.KeepAll("work for any recording")
            queuedNames += name
        }
        val kept = stale.filterTo(mutableSetOf()) { row ->
            row in liveNames || row in heldNames || forwardsTo(row).any { it in queuedNames }
        }
        return Decision.KeepSome(kept)
    }
}
