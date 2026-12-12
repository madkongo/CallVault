/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RepairLines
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

    /**
     * The design's one always-on line (§4b): no names, numbers or messages. [recordingName] is the raw's own name (written as its
     * stamp), [repairId] a random token (written as a key). With [waiting] the result reads `WAIT`: the repair is thrown away and tried
     * again (the raw changed under it).
     */
    fun line(recordingName: String, repairId: String, elapsedMs: Long, attempt: Int, waiting: Boolean = false): SafeLine = SafeLine.of(
        RepairLines.RP_LINE, Arg.recording(recordingName), RepairLog.id(repairId), RepairLog.word(kindWord(format)), RepairLog.word(kindWord(src)),
        RepairLog.word(kindWord(cfg)),
        RepairLog.word(
            when (rateDecided) {
                true -> RepairLines.RP_RATE_DECIDED
                false -> RepairLines.RP_RATE_AMBIGUOUS
                null -> RepairLines.RP_WORD_NONE
            },
        ),
        lengthMs?.let { Arg.ms(it) } ?: RepairLog.word(RepairLines.RP_WORD_NONE), Arg.count(samples), Arg.ms(keptMs), Arg.bytes(lostBytes), Arg.bytes(payloadBytes),
        Arg.count(decodeErrors),
        when {
            waiting -> RepairLog.word(RepairLines.RP_RESULT_WAIT)
            result == Result.FAILED && reason != null -> Arg.line(SafeLine.of(RepairLines.RP_RESULT_FAILED, Arg.code(reason)))
            else -> Arg.code(result)
        },
        decodeStatsArg(decodeStats), mismatchArg(mismatch), Arg.ms(elapsedMs), Arg.count(attempt),
    )

    private companion object {
        /** `format`, `src` and `cfg` each take one of nine words the repair gives them; a text of any other shape is `unlisted`. */
        fun kindWord(text: String): RepairLines = when (text) {
            "none" -> RepairLines.RP_WORD_NONE
            "fault" -> RepairLines.RP_WORD_FAULT
            "ogg" -> RepairLines.RP_WORD_OGG
            "mp4" -> RepairLines.RP_WORD_MP4
            "journal" -> RepairLines.RP_WORD_JOURNAL
            "hybrid" -> RepairLines.RP_WORD_HYBRID
            "parser" -> RepairLines.RP_WORD_PARSER
            "reference" -> RepairLines.RP_WORD_REFERENCE
            "candidate" -> RepairLines.RP_WORD_CANDIDATE
            else -> RepairLines.RP_WORD_UNLISTED
        }

        private val DECODE_STATS = Regex("""good=(\d{1,9})/(\d{1,9}) out=(\d{1,9})/(\d{1,2})""")
        private val MISMATCH_FRAME = Regex("""reason=(format|walker) frame=(\d{1,9})""")
        private val MISMATCH_DECODE = Regex("""reason=decode frame=(\d{1,9}) good=(\d{1,9})/(\d{1,9}) err=(\d{1,9}) out=(\d{1,9})/(\d{1,2})""")
        private val MISMATCH_SHORT = Regex("""journal_short=(\d{1,12})""")

        /** The decoder's counts (our own text) as counts; a text of any other shape reads `(unlisted)`. */
        fun decodeStatsArg(text: String?): Arg {
            if (text == null) return Arg.line(SafeLine.of(RepairLines.RP_NOTHING))
            val m = DECODE_STATS.matchEntire(text) ?: return RepairLog.word(RepairLines.RP_DECODE_UNLISTED)
            val (good, frames, rate, channels) = m.destructured
            return Arg.line(SafeLine.of(RepairLines.RP_DECODE_STATS, Arg.count(good.toInt()), Arg.count(frames.toInt()), Arg.count(rate.toInt()), Arg.count(channels.toInt())))
        }

        /** Why the journal could not carry the repair (our own text) as counts and words. */
        fun mismatchArg(text: String?): Arg {
            if (text == null) return Arg.line(SafeLine.of(RepairLines.RP_NOTHING))
            MISMATCH_FRAME.matchEntire(text)?.let { m ->
                val (reason, frame) = m.destructured
                return Arg.line(SafeLine.of(if (reason == "format") RepairLines.RP_MM_FORMAT else RepairLines.RP_MM_WALKER, Arg.count(frame.toInt())))
            }
            MISMATCH_DECODE.matchEntire(text)?.let { m ->
                val (frame, good, frames, errors, rate, channels) = m.destructured
                return Arg.line(
                    SafeLine.of(
                        RepairLines.RP_MM_DECODE, Arg.count(frame.toInt()), Arg.count(good.toInt()), Arg.count(frames.toInt()), Arg.count(errors.toInt()),
                        Arg.count(rate.toInt()), Arg.count(channels.toInt()),
                    ),
                )
            }
            MISMATCH_SHORT.matchEntire(text)?.let { m -> return Arg.line(SafeLine.of(RepairLines.RP_MM_SHORT, Arg.bytes(m.groupValues[1].toLong()))) }
            return RepairLog.word(RepairLines.RP_MM_UNLISTED)
        }
    }
}
