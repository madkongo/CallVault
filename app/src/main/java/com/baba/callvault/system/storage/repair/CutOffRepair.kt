/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.media.journal.AacJournal
import com.baba.callvault.system.storage.repair.RepairOutcome.Reason
import com.baba.callvault.system.storage.repair.RepairOutcome.Result
import java.io.File
import java.io.RandomAccessFile

/**
 * One repair attempt of one raw file, copy-out (G02-E §3): the raw is only read; the output goes to [Input.out]. Pure decisions over
 * [RepairMedia], so every outcome row runs on the JVM. The caller (the serial worker) holds the per-file lock, owns the attempt's
 * bound, publishes, and decides about the raw from [RepairOutcome.rawDeletableAfterPublish].
 */
class CutOffRepair(private val media: RepairMedia) {

    data class Config(val rate: Int, val channels: Int, val csd: ByteArray)

    class Input(
        val raw: File,
        val journal: File?,
        val out: File,
        /** Builds the length reading's inputs once the journal is read (its boot and last stamp); see [RateFromReading.Inputs]. */
        val readingInputs: (journalBoot: Int?, journalLastStampMs: Long?) -> RateFromReading.Inputs,
        /**
         * The user's newest finished CallVault `.m4a` with this channel count, as a config (§3c.2, [ReferenceConfig]); asked only on the
         * parser path, once the channels are known, and used only when its rate is the one the length test decided.
         */
        val reference: (channels: Int) -> Config? = { null },
        /** A call started or the attempt's bound passed. */
        val shouldStop: () -> Boolean = { false },
    )

    fun repair(input: Input): RepairOutcome {
        val raw = input.raw
        val outcome = runCatching {
            RandomAccessFile(raw, "r").use { raf ->
                val read = Mp4BoxWalk.of(raf)
                val len = raf.length()
                val head = ByteArray(8)
                val got = read.read(0, head, 8)
                when {
                    got >= 4 && String(head, 0, 4, Charsets.ISO_8859_1) == "OggS" -> ogg(input, len, read)
                    got >= 8 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> mp4(input, len, read)
                    else -> RepairOutcome(Result.FAILED, Reason.UNKNOWN_FORMAT)
                }
            }
        }.getOrElse { RepairOutcome(Result.FAILED, Reason.UNKNOWN_DAMAGE) }
        if (outcome.output == null) runCatching { input.out.delete() }
        return outcome
    }

    // ---- Ogg (§3a, D2, D8) ------------------------------------------------------------------------------------------------

    private fun ogg(input: Input, len: Long, read: Mp4BoxWalk.ReadAt): RepairOutcome =
        when (val plan = OggRepair.plan(len, read)) {
            OggRepair.Plan.NoAudio -> RepairOutcome(Result.NO_AUDIO, format = "ogg", payloadBytes = len)
            OggRepair.Plan.BadHeaders -> RepairOutcome(Result.FAILED, Reason.BAD_HEADERS, format = "ogg", payloadBytes = len)
            OggRepair.Plan.NotOgg -> RepairOutcome(Result.FAILED, Reason.UNKNOWN_FORMAT, format = "ogg")
            OggRepair.Plan.Damaged ->
                if (media.playable(input.raw)) RepairOutcome(Result.PLAYS_AS_IS, Reason.UNKNOWN_DAMAGE, format = "ogg", payloadBytes = len)
                else RepairOutcome(Result.FAILED, Reason.UNKNOWN_DAMAGE, format = "ogg", payloadBytes = len)
            is OggRepair.Plan.Keep -> {
                val ok = OggRepair.write(input.raw, input.out, plan) && OggRepair.verify(input.out) && media.playable(input.out)
                when {
                    ok -> RepairOutcome(
                        Result.REPAIRED, output = input.out, rawDeletableAfterPublish = true, format = "ogg", src = "none",
                        samples = plan.audioPages, lostBytes = 0, payloadBytes = len,
                    )
                    // D2: the normalise failed, yet a cut-off Ogg usually plays: publish the raw as it is, never delete it unpublished.
                    media.playable(input.raw) -> RepairOutcome(Result.PLAYS_AS_IS, Reason.VERIFY, format = "ogg", payloadBytes = len)
                    else -> RepairOutcome(Result.FAILED, Reason.VERIFY, format = "ogg", payloadBytes = len)
                }
            }
        }

    // ---- MP4 (§3b, §3c) ---------------------------------------------------------------------------------------------------

    private fun mp4(input: Input, len: Long, read: Mp4BoxWalk.ReadAt): RepairOutcome {
        val payload = when (val w = Mp4BoxWalk.walk(len, read)) {
            Mp4BoxWalk.Result.NotMp4 -> return RepairOutcome(Result.FAILED, Reason.UNKNOWN_FORMAT, format = "mp4")
            Mp4BoxWalk.Result.BadContainer -> return RepairOutcome(Result.FAILED, Reason.BAD_CONTAINER, format = "mp4")
            Mp4BoxWalk.Result.NoPayload -> return RepairOutcome(Result.NO_AUDIO, format = "mp4")
            // A complete moov: D1 when it plays (published as it is), never "repaired"; otherwise damage this repair does not know.
            Mp4BoxWalk.Result.HasMoov -> return if (media.playable(input.raw)) RepairOutcome(Result.PLAYS_AS_IS, format = "mp4")
            else RepairOutcome(Result.FAILED, Reason.UNKNOWN_DAMAGE, format = "mp4")
            is Mp4BoxWalk.Result.CutOff -> w
        }
        if (payload.payloadBytes <= 0) return RepairOutcome(Result.NO_AUDIO, format = "mp4")
        val journal = input.journal?.takeIf { it.isFile }?.let { f -> runCatching { AacJournal.read(f.readBytes(), payload.payloadBytes) }.getOrNull() }
        val header = journal?.header
        var mismatch: String? = null
        if (journal != null && header != null && journal.count > 0) {
            when (val r = journalRepair(input, read, payload, journal, header)) {
                is JournalTry.Done -> return r.outcome
                is JournalTry.Mismatch -> mismatch = r.why
            }
        }
        return parserRepair(input, read, payload, journal, header, mismatch)
    }

    private sealed interface JournalTry {
        data class Done(val outcome: RepairOutcome) : JournalTry
        /** The journal cannot carry the repair alone: why, for `journal_mismatch` (r2 L3). The parser path follows. */
        data class Mismatch(val why: String) : JournalTry
    }

    /** §3b: deterministic, from the journal, cross-checked against two independent sources. */
    private fun journalRepair(
        input: Input, read: Mp4BoxWalk.ReadAt, payload: Mp4BoxWalk.Result.CutOff, j: AacJournal.Read, h: AacJournal.Header,
    ): JournalTry {
        val parser = AacRawParser.forRate(h.rate) ?: return JournalTry.Mismatch("reason=format frame=0")
        val offsets = LongArray(j.count + 1)
        val sizes = IntArray(j.count + 1)
        var at = payload.payloadStart
        for (i in 0 until j.count) { offsets[i] = at; sizes[i] = j.sizes[i]; at += j.sizes[i] }
        val firstFrames = { i: Int -> readFrame(read, offsets[i], sizes[i]) }
        // 1. The walker equals the journal on 60 frames (the first, middle and last 20).
        val check = checkIndices(j.count)
        for (i in check) {
            val bytes = firstFrames(i)
            if (parser.checked(bytes, 0, bytes.size, h.channels) != sizes[i]) return JournalTry.Mismatch("reason=walker frame=$i")
        }
        // 2. The same frames decode, with 0 errors, 1024 samples per channel each, in the journal's format.
        val dc = media.decodeCheck({ k -> firstFrames(check[k]) }, check.size, h.rate, h.channels, h.csd, input.shouldStop)
        if (dc.stopped || input.shouldStop()) return JournalTry.Done(RepairOutcome(Result.CANCELLED, format = "mp4", src = "journal"))
        if (dc.errors > 0 || dc.goodFrames != check.size) {
            return JournalTry.Mismatch("reason=decode frame=${check.firstOrNull() ?: 0} good=${dc.goodFrames}/${check.size} err=${dc.errors} out=${dc.outRate}/${dc.outChannels}")
        }
        if (dc.outRate != h.rate || dc.outChannels != h.channels) return JournalTry.Mismatch("reason=format frame=0")
        // 3. The tail is only the bytes no record covers (r2 N3). Exactly one valid frame is added; anything more is the hybrid path.
        var count = j.count
        if (j.uncoveredBytes > 0) {
            val tail = readFrame(read, at, minOf(j.uncoveredBytes, AacRawParser.MAX_FRAME_BYTES + 1L).toInt())
            val len = parser.checked(tail, 0, tail.size, h.channels)
            if (len <= 0 || len.toLong() != j.uncoveredBytes) return JournalTry.Mismatch("journal_short=${j.uncoveredBytes}")
            offsets[count] = at; sizes[count] = len; count++
        }
        val lastPts = j.ptsUs[j.count - 1]
        val ptsOf = { i: Int -> if (i < j.count) j.ptsUs[i] else lastPts + h.frameUs }
        val frameAt = { i: Int -> readFrame(read, offsets[i], sizes[i]) }
        val done = { o: RepairOutcome -> JournalTry.Done(o) }
        if (!media.mux(input.out, frameAt, count, ptsOf, h.rate, h.channels, h.csd, input.shouldStop)) {
            return done(
                if (input.shouldStop()) RepairOutcome(Result.CANCELLED, format = "mp4", src = "journal")
                else RepairOutcome(Result.FAILED, Reason.VERIFY, format = "mp4", src = "journal", cfg = "journal", payloadBytes = payload.payloadBytes),
            )
        }
        if (!verify(input.out, count, h.rate, h.channels, h.csd, check, frameAt)) {
            return done(RepairOutcome(Result.FAILED, Reason.VERIFY, format = "mp4", src = "journal", cfg = "journal", payloadBytes = payload.payloadBytes))
        }
        return done(
            RepairOutcome(
                Result.REPAIRED, output = input.out, rawDeletableAfterPublish = true, format = "mp4", src = "journal", cfg = "journal",
                rateDecided = true, samples = count, keptMs = RateFromReading.durationMs(count.toLong(), h.rate),
                lostBytes = 0, payloadBytes = payload.payloadBytes, decodeErrors = 0,
            ),
        )
    }

    /** §3c: the framing from the walker. Never lossless, so the raw is never deletable. */
    private fun parserRepair(
        input: Input, read: Mp4BoxWalk.ReadAt, payload: Mp4BoxWalk.Result.CutOff, j: AacJournal.Read?, header: AacJournal.Header?,
        mismatch: String?,
    ): RepairOutcome {
        val src = if (j != null && j.count > 0) "hybrid" else "parser"
        val base = RepairOutcome(Result.FAILED, format = "mp4", src = src, payloadBytes = payload.payloadBytes, mismatch = mismatch)
        // The config: a readable journal header first (its rate is authoritative and skips the length test, R3-2); otherwise the
        // candidates, which need the length test, and the reference only at the rate that test decides.
        val headerCfg = header?.let { Config(it.rate, it.channels, it.csd) }
        val rates = if (headerCfg != null) listOf(headerCfg.rate) else AacRawParser.CANDIDATE_RATES.toList()
        // A candidate survives when the first 200 frames parse with nothing lost (44.1 and 48 kHz share a table: both or neither).
        val survivors = ArrayList<Int>()
        var probeChannels = 0
        for (rate in rates) {
            val p = AacRawParser.forRate(rate) ?: continue
            val probe = AacFileWalk(p, read).walk(payload.payloadStart, payload.payloadEnd, headerCfg?.channels ?: 0, maxFrames = PROBE_FRAMES)
            if (probe.count > 0 && probe.lostBytes == 0L) {
                survivors += rate
                if (probeChannels == 0) probeChannels = probe.channels
            }
        }
        if (survivors.isEmpty()) return base.copy(reason = Reason.NO_CONFIG)
        val channels = headerCfg?.channels ?: probeChannels
        val reference = if (headerCfg == null) runCatching { input.reference(channels) }.getOrNull() else null
        val walk = AacFileWalk(AacRawParser.forRate(survivors.first())!!, read)
            .walk(payload.payloadStart, payload.payloadEnd, channels, shouldStop = input.shouldStop)
        if (walk.stopped || input.shouldStop()) return base.copy(result = Result.CANCELLED)
        if (walk.count == 0) return base.copy(reason = Reason.NO_CONFIG)
        val frames = walk.count.toLong()
        val rate: Int
        val cfgName: String
        var lengthMs: Long? = null
        if (headerCfg != null) {
            rate = headerCfg.rate
            cfgName = "journal"
        } else {
            val reading = RateFromReading.reading(input.readingInputs(j?.preambleBoot, j?.lastStampMs))
            lengthMs = reading.lengthMs
            when (val d = RateFromReading.decide(frames, survivors, reading)) {
                // D18. The open owner question R7 ("Try at 48 kHz", judged by the user's ear) would be offered from here; not built.
                is RateFromReading.Decision.Ambiguous ->
                    return base.copy(reason = Reason.AMBIGUOUS_RATE, cfg = "candidate", rateDecided = false, lengthMs = lengthMs, samples = walk.count)
                is RateFromReading.Decision.Decided -> {
                    rate = d.rate
                    cfgName = if (reference?.let { it.rate == rate && it.channels == channels } == true) "reference" else "candidate"
                }
            }
        }
        val csd = headerCfg?.csd ?: reference?.takeIf { it.rate == rate && it.channels == channels }?.csd ?: asc(rate, channels)
        val frameAt = { i: Int -> readFrame(read, walk.offsets[i], walk.lengths[i]) }
        // §3c.5: every frame decodes with 0 errors and 1024 samples per channel, in the config's format; any miss is D19.
        val dc = media.decodeCheck(frameAt, walk.count, rate, channels, csd, input.shouldStop)
        if (dc.stopped || input.shouldStop()) return base.copy(result = Result.CANCELLED, cfg = cfgName)
        val decided = base.copy(
            cfg = cfgName, rateDecided = true, lengthMs = lengthMs, samples = walk.count, decodeErrors = dc.errors,
            decodeStats = "good=${dc.goodFrames}/${walk.count} out=${dc.outRate}/${dc.outChannels}",
        )
        if (dc.errors > 0 || dc.goodFrames != walk.count || dc.outRate != rate || dc.outChannels != channels) return decided.copy(reason = Reason.DECODE)
        val frameUs = 1024L * 1_000_000L / rate
        if (!media.mux(input.out, frameAt, walk.count, { it * frameUs }, rate, channels, csd, input.shouldStop)) {
            return if (input.shouldStop()) decided.copy(result = Result.CANCELLED) else decided.copy(reason = Reason.VERIFY)
        }
        if (!verify(input.out, walk.count, rate, channels, csd, checkIndices(walk.count), frameAt)) return decided.copy(reason = Reason.VERIFY)
        return decided.copy(
            result = if (walk.lostBytes > 0) Result.PARTIAL else Result.REPAIRED_UNVERIFIED, reason = null, output = input.out,
            rawDeletableAfterPublish = false, keptMs = RateFromReading.durationMs(frames, rate), lostBytes = walk.lostBytes,
        )
    }

    /** §3b.6: plays; the extractor's count and format equal what was written; the check frames read back byte-equal. */
    private fun verify(out: File, count: Int, rate: Int, channels: Int, csd: ByteArray, check: IntArray, frameAt: (Int) -> ByteArray): Boolean {
        if (!media.playable(out)) return false
        val rb = media.readBack(out, check) ?: return false
        if (rb.samples != count || rb.rate != rate || rb.channels != channels || !rb.csd.contentEquals(csd)) return false
        return check.all { i -> rb.sample(i)?.contentEquals(frameAt(i)) == true }
    }

    private fun readFrame(read: Mp4BoxWalk.ReadAt, at: Long, len: Int): ByteArray {
        val b = ByteArray(len)
        val got = read.read(at, b, len)
        return if (got == len) b else b.copyOf(maxOf(0, got))
    }

    companion object {
        const val PROBE_FRAMES = 200
        private const val CHECK_RUN = 20

        /** The first, middle and last [CHECK_RUN] indices of [count] frames, without repeats. */
        fun checkIndices(count: Int): IntArray {
            if (count <= CHECK_RUN * 3) return IntArray(count) { it }
            val mid = count / 2 - CHECK_RUN / 2
            return (IntArray(CHECK_RUN) { it } + IntArray(CHECK_RUN) { mid + it } + IntArray(CHECK_RUN) { count - CHECK_RUN + it })
        }

        private val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

        /** An AAC-LC AudioSpecificConfig (csd-0) for [rate] and [channels]. */
        fun asc(rate: Int, channels: Int): ByteArray {
            val idx = RATES.indexOf(rate).coerceAtLeast(0)
            return byteArrayOf(((2 shl 3) or (idx ushr 1)).toByte(), (((idx and 1) shl 7) or (channels shl 3)).toByte())
        }
    }
}
