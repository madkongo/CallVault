/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

/**
 * The words at the end of a call on a full phone (G16 §5.2, T7, M8). Pure: the facts are snapshotted at stop, before publish, keyed
 * to the session id, by the caller.
 *
 * HELD in the service (brief C1): the stop snapshot and the notice in RecordingForegroundService wait for G02-C, the stop-path batch,
 * which rewrites that code. This is the rule they will call.
 */
object FullStorageWording {

    /** What one session's stop knew. Wall times in ms; [lastWriteMs] 0 = unreadable; [minFreeBytes] null = never read. */
    data class Facts(
        val startMs: Long,
        val stopMs: Long,
        val lastWriteMs: Long,
        val pausedAtStop: Boolean,
        val minFreeBytes: Long?,
        val bitRate: Int,
    )

    enum class Notice { NONE, LOW_SPACE, STORAGE_FULL_AT, STOPPED_WRITING_AT }

    /** The notice, the position it names (last write minus start, ms; -1 when none) and the always-on line (null when none). */
    data class Verdict(val notice: Notice, val atMs: Long = -1L, val line: String? = null)

    fun decide(facts: Facts): Verdict {
        val low = facts.minFreeBytes != null && FreeSpacePolicy.mayHaveBeenCutShort(facts.minFreeBytes)
        // No measured last write: no stall can be claimed; only the low-space notice, from the minimum.
        val noStall = if (low) Notice.LOW_SPACE else Notice.NONE
        if (facts.lastWriteMs <= 0L || facts.pausedAtStop) return Verdict(noStall, line = "$LINE last_write=unknown")
        if (facts.lastWriteMs < facts.startMs || facts.lastWriteMs > facts.stopMs) return Verdict(noStall, line = "$LINE last_write=outside_call")
        val at = facts.lastWriteMs - facts.startMs
        if (facts.stopMs - facts.lastWriteMs < stallMs(facts.bitRate)) {
            return if (low) Verdict(Notice.LOW_SPACE, line = "$LINE ran_to_end=yes") else Verdict(Notice.NONE)
        }
        // A stall: the cause is named only from the measured minimum; unknown or enough space claims none.
        return if (low) Verdict(Notice.STORAGE_FULL_AT, at, "$LINE stall_low_space")
        else Verdict(Notice.STOPPED_WRITING_AT, at, "$LINE stall_without_low_space")
    }

    /** The container writes at least once per 8 KB page or chunk (📐): three of them at [bitRate] bits/s, never under 10 s. */
    fun stallMs(bitRate: Int): Long {
        val bits = if (bitRate > 0) bitRate.toLong() else UNKNOWN_BIT_RATE
        val bytesPerSecond = (bits / BITS_PER_BYTE).coerceAtLeast(1L)
        return maxOf(MIN_STALL_MS, PAGES * PAGE_BYTES * MS_PER_S / bytesPerSecond)
    }

    /** mm:ss of [ms] (minutes are not wrapped at an hour). */
    fun clock(ms: Long): String {
        val seconds = ms.coerceAtLeast(0L) / MS_PER_S
        return "%02d:%02d".format(java.util.Locale.ROOT, seconds / 60, seconds % 60)
    }

    const val MIN_STALL_MS = 10_000L
    private const val LINE = "full-storage wording:"
    private const val PAGES = 3L
    private const val PAGE_BYTES = 8L * 1024
    private const val MS_PER_S = 1000L
    private const val BITS_PER_BYTE = 8L
    /** An unknown bitrate takes the lowest the app offers (8 kb/s Opus): the longest wait, the safe direction. */
    private const val UNKNOWN_BIT_RATE = 8_000L
}
