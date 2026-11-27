/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import java.io.File

/** How one repair attempt ended (G02-E §4b), and what its caller may do with the raw. */
data class RepairOutcome(
    val result: Result,
    val reason: Reason? = null,
    /** The repaired file to publish (in `filesDir/repair`), or null when nothing is to be published. */
    val output: File? = null,
    /**
     * Whether the raw may be deleted after a verified publish: ONLY a lossless repair (an Ogg prefix, D2; a cross-checked journal
     * rebuild, D3). Every parser-derived repair keeps the raw until the user taps.
     */
    val rawDeletableAfterPublish: Boolean = false,
    val format: String = "none",
    val src: String = "none",
    val cfg: String = "none",
    val rateDecided: Boolean? = null,
    val lengthMs: Long? = null,
    val samples: Int = 0,
    val keptMs: Long = 0,
    val lostBytes: Long = 0,
    val payloadBytes: Long = 0,
    val decodeErrors: Int = 0,
    /**
     * The decoder's own counts when a decode check ran (decision 2026-11-27: always-on, so device runs show a decoder that does not
     * give one 1024-sample buffer per frame): good buffers / frames, and the output rate and channels.
     */
    val decodeStats: String? = null,
    /** For a journal that failed its cross-check: `walker|decode|format` and the frame index (r2 L3). */
    val mismatch: String? = null,
) {
    enum class Result {
        /** D2/D3: lossless; publish, then the raw may go. */
        REPAIRED,
        /** D17: parser-derived; publish, the raw stays until "Sounds right". */
        REPAIRED_UNVERIFIED,
        /** D5: some bytes could not be read; publish, the raw stays. */
        PARTIAL,
        /** D1, or an Ogg whose normalise failed while the raw plays (D2 fallback): publish the raw as it is. */
        PLAYS_AS_IS,
        /** D8: no audio at all: the raw is removed. */
        NO_AUDIO,
        /** D6/D7/D9/D18/D19: nothing published, the raw is kept, the card is shown. */
        FAILED,
        /** D12 or the attempt's bound: nothing published, nothing changed. */
        CANCELLED,
    }

    enum class Reason { NO_CONFIG, BAD_CONTAINER, BAD_HEADERS, VERIFY, UNKNOWN_DAMAGE, UNKNOWN_FORMAT, TOO_SLOW, AMBIGUOUS_RATE, DECODE, NO_SPACE }

    /** The design's one always-on line (§4b): no names, numbers or messages. */
    fun line(safeName: String, repairId: String, elapsedMs: Long, attempt: Int): String =
        "repair: $safeName id=$repairId fmt=$format src=$src cfg=$cfg rate=${when (rateDecided) { true -> "decided"; false -> "ambiguous"; null -> "none" }} " +
            "L_ms=${lengthMs ?: "none"} samples=$samples kept_ms=$keptMs lost_bytes=$lostBytes payload_bytes=$payloadBytes decode_err=$decodeErrors " +
            "result=${if (result == Result.FAILED && reason != null) "FAILED($reason)" else result.name}" +
            (decodeStats?.let { " decode $it" } ?: "") +
            (mismatch?.let { " journal_mismatch $it" } ?: "") + " elapsed_ms=$elapsedMs attempt=$attempt"
}
