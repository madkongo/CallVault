/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

/**
 * The AAC sample rate for a parser repair, from a measured length used as an UPPER BOUND only (G02-E §3c.3, r2 N1, R3-2).
 *
 * AAC-LC frames carry no rate, and 44.1 and 48 kHz parse alike. A recording cannot hold more audio than the time from its earliest
 * possible start to its last write, and everything that blurs that reading (ring, pause, a late mtime) makes it longer. So a reading
 * can prove a rate impossible, never right: a rate is decided only when exactly one candidate is still possible. A true 44.1 kHz file
 * is therefore always AMBIGUOUS (owner question R7), and a long ring or pause makes 48 kHz AMBIGUOUS, never 44.1.
 */
object RateFromReading {

    /** Where the length came from, for the always-on line. */
    enum class Source { ELAPSED, WALL_STAGED, WALL_FOLDER, NONE }

    data class Reading(val lengthMs: Long?, val source: Source, val why: String? = null)

    sealed interface Decision {
        data class Decided(val rate: Int) : Decision
        data class Ambiguous(val why: String) : Decision
    }

    const val MAX_SPAN_MS = 24L * 60 * 60_000L
    private const val MIN_TOLERANCE_MS = 1_500L
    private const val TOLERANCE_PERCENT = 3L

    /** The same-boot wall/elapsed agreement the wall fallback needs (§3c.3.2). */
    const val CROSS_CHECK_MS = 2_000L

    /** The journal's last stamp bounds the last write by this much (§2b). */
    const val STAMP_BOUND_MS = 1_000L

    fun toleranceMs(lengthMs: Long): Long = maxOf(MIN_TOLERANCE_MS, lengthMs * TOLERANCE_PERCENT / 100)

    fun durationMs(frames: Long, rate: Int): Long = frames * 1024L * 1000L / rate

    /** §3c.3 "the test": decided only when exactly one surviving candidate is possible under the bound. */
    fun decide(frames: Long, candidates: List<Int>, reading: Reading): Decision {
        val l = reading.lengthMs ?: return Decision.Ambiguous(reading.why ?: "no_reading")
        if (l <= 0L || l > MAX_SPAN_MS) return Decision.Ambiguous("implausible_span")
        val tol = toleranceMs(l)
        val possible = candidates.filter { durationMs(frames, it) <= l + tol }
        if (possible.size != 1) return Decision.Ambiguous(if (possible.isEmpty()) "more_audio_than_time" else "several_rates_possible")
        val rate = possible.single()
        // The sanity check, on every source: a reading shorter than the decided audio cannot be true.
        if (l < durationMs(frames, rate) - tol) return Decision.Ambiguous("reading_shorter_than_audio")
        return Decision.Decided(rate)
    }

    /** What the reading is built from. Every field may be unknown; a missing one only ever removes a source. */
    data class Inputs(
        /** From the staging note, written at capture start (null for 2.5.1 notes). */
        val noteStartedElapsedMs: Long?,
        val noteBootCount: Int?,
        val noteStartedWallMs: Long?,
        /** From the journal: its preamble's boot count and its last complete clock stamp. */
        val journalBootCount: Int?,
        val journalLastStampMs: Long?,
        /** The raw file's mtime (a staged or waiting raw), or a 2.5.1 file's in the folder. */
        val rawLastModifiedMs: Long?,
        /**
         * A 2.5.1 file in the folder ([OriginalReading]): the call-log row that UNIQUELY fits its name's time (start and end), the
         * name's own time, and whether more than one call fitted (then the reading is AMBIGUOUS).
         */
        val folderCallStartMs: Long? = null,
        val folderCallEndMs: Long? = null,
        val folderNameStartMs: Long? = null,
        val folderCallLogAmbiguous: Boolean = false,
        val isFolderFile: Boolean = false,
        /** Now, on both clocks, and this boot's count, for the same-boot cross-check. */
        val wallNowMs: Long,
        val elapsedNowMs: Long,
        val bootNow: Int?,
        /** True when the clock-change log shows a change during the call, or could not be read (unknown → a change is possible). */
        val clockChangedDuringCall: Boolean,
    )

    /** §3c.3: elapsed stamps first; the wall clock only when there are none, and AMBIGUOUS on any sign it moved. */
    fun reading(i: Inputs): Reading {
        val sameBoot = i.noteBootCount != null && i.noteBootCount >= 0 && i.noteBootCount == i.journalBootCount
        if (sameBoot && i.noteStartedElapsedMs != null && i.journalLastStampMs != null) {
            return Reading(i.journalLastStampMs + STAMP_BOUND_MS - i.noteStartedElapsedMs, Source.ELAPSED)
        }
        if (i.isFolderFile) {
            // A 2.5.1 file (G02-E2 correction 3): the latest end minus the earliest start of a UNIQUE call-log match and the name's
            // time to the mtime. More than one fitting call, or a logged clock change in the window, is AMBIGUOUS.
            if (i.folderCallLogAmbiguous) return Reading(null, Source.WALL_FOLDER, "call_log_not_unique")
            if (i.clockChangedDuringCall) return Reading(null, Source.WALL_FOLDER, "clock_changed")
            val start = listOfNotNull(i.folderCallStartMs, i.folderNameStartMs).minOrNull()
            val end = listOfNotNull(i.folderCallEndMs, i.rawLastModifiedMs).maxOrNull()
            if (start == null || end == null) return Reading(null, Source.NONE, "no_source")
            return Reading(end - start, Source.WALL_FOLDER)
        }
        val start = i.noteStartedWallMs
        val end = i.rawLastModifiedMs
        if (start == null || end == null) return Reading(null, Source.NONE, "no_source")
        if (i.clockChangedDuringCall) return Reading(null, Source.WALL_STAGED, "clock_changed")
        if (i.noteStartedElapsedMs != null && i.noteBootCount != null && i.noteBootCount == i.bootNow) {
            val wallSpan = i.wallNowMs - start
            val elapsedSpan = i.elapsedNowMs - i.noteStartedElapsedMs
            if (kotlin.math.abs(wallSpan - elapsedSpan) > CROSS_CHECK_MS) return Reading(null, Source.WALL_STAGED, "wall_moved")
        }
        return Reading(end - start, Source.WALL_STAGED)
    }
}
