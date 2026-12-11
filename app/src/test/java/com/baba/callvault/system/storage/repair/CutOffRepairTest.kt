package com.baba.callvault.system.storage.repair

import com.baba.callvault.media.journal.AacJournal
import com.baba.callvault.media.journal.StreamJournalSink
import com.baba.callvault.system.storage.repair.RepairOutcome.Reason
import com.baba.callvault.system.storage.repair.RepairOutcome.Result
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The decision rows of §4b over real encoder output: D2, D3 (cut mid-sample with the journal ahead; one sample uncovered), the hybrid
 * path, D17, D18, D19, D5, D1, D6/D7/D8/D9, D12; and the rule that only D2 and D3 may ever delete the raw.
 */
class CutOffRepairTest {
    @get:Rule val tmp = TemporaryFolder()

    // 40 s of real frames: below ~17 s the 1.5 s tolerance alone keeps 44.1 kHz possible for a 48 kHz file (§3c.3, 📐).
    private val f48 = RepairFixtures.aac("aac_48k_stereo_ff.adts").repeat(4)
    private val f44 = RepairFixtures.aac("aac_44k_stereo_ff.adts").repeat(4)

    /** The journal the real sink writes for the first [records] samples of [f]. */
    private fun journal(f: RepairFixtures.Aac, records: Int, boot: Int = 5, stampAt: (Int) -> Long = { 1_000L + it * 21L }): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(AacJournal.preamble(boot, 900L))
        var i = 0
        val sink = StreamJournalSink(out, { stampAt(i) }) {}
        sink.format(f.rate, f.channels, f.csd, (1024L * 1_000_000 / f.rate).toInt())
        while (i < records) { sink.beforeSample(); sink.afterSample(f.sizes[i], i * 1024L * 1_000_000 / f.rate); i++ }
        return out.toByteArray()
    }

    private fun files(mp4: ByteArray, journal: ByteArray?): Pair<File, File?> {
        val raw = tmp.newFile().apply { writeBytes(mp4) }
        val j = journal?.let { AacJournal.fileFor(raw).apply { writeBytes(it) } }
        return raw to j
    }

    private fun inputs(lengthMs: Long?, elapsedStart: Long? = 900L) = { boot: Int?, stamp: Long? ->
        RateFromReading.Inputs(
            noteStartedElapsedMs = elapsedStart, noteBootCount = 5, noteStartedWallMs = 0L, journalBootCount = boot,
            journalLastStampMs = stamp, rawLastModifiedMs = lengthMs, wallNowMs = 0L, elapsedNowMs = 0L, bootNow = 99,
            clockChangedDuringCall = false,
        )
    }

    private fun repair(media: FakeRepairMedia, raw: File, journal: File?, lengthMs: Long? = null, stop: () -> Boolean = { false }) =
        CutOffRepair(media).repair(
            CutOffRepair.Input(raw, journal, File(tmp.root, "rep_${raw.name}.tmp"), inputs(lengthMs, if (lengthMs == null) 900L else null), shouldStop = stop),
        )

    private fun payload(f: RepairFixtures.Aac, frames: Int, extra: Int = 0): ByteArray =
        f.payload.copyOf(f.offsets()[frames].toInt() + extra)

    private fun assertOnlyLosslessDeletes(o: RepairOutcome) =
        assertEquals("only D2/D3 may delete the raw: $o", o.result == Result.REPAIRED, o.rawDeletableAfterPublish)

    @Test
    fun `D2 - the killed Ogg is normalised, verified, and the raw may go`() {
        val raw = tmp.newFile("raw.ogg").apply { writeBytes(RepairFixtures.bytes("killed_opus_48k_mono.ogg")) }
        val o = repair(FakeRepairMedia(emptySet()), raw, null)
        assertEquals(Result.REPAIRED, o.result)
        assertTrue(o.rawDeletableAfterPublish)
        assertTrue(OggRepair.verify(o.output!!))
    }

    @Test
    fun `D3 - cut mid-sample with the journal ahead - every whole sample, exact, and the raw may go`() {
        // 300 whole samples and half of the next are in the mdat; the journal holds 320 records (20 still in the muxer's memory).
        val (raw, j) = files(Mp4Fixtures.cutOff(payload(f48, 300, f48.sizes[300] / 2)), journal(f48, 320))
        val media = FakeRepairMedia.forFixture(f48)
        val o = repair(media, raw, j)
        assertEquals(Result.REPAIRED, o.result)
        assertEquals("journal", o.src)
        assertEquals(300, o.samples)
        assertTrue(o.rawDeletableAfterPublish)
        (0 until 300).forEach { assertArrayEquals(f48.frame(it), media.muxed[it]) }
        // The journal's running clock (whole µs per frame) stays within a frame of the encoder's pts; an escape corrects any jump.
        assertTrue(kotlin.math.abs(299L * 1024 * 1_000_000 / 48_000 - media.muxedPts[299]) < 21_333)
    }

    @Test
    fun `D3 - one sample uncovered (the journal lags by one) adds that tail frame`() {
        val (raw, j) = files(Mp4Fixtures.cutOff(payload(f48, 301)), journal(f48, 300))
        val media = FakeRepairMedia.forFixture(f48)
        val o = repair(media, raw, j)
        assertEquals(Result.REPAIRED, o.result)
        assertEquals(301, o.samples)
        assertArrayEquals(f48.frame(300), media.muxed[300])
    }

    @Test
    fun `more than one sample uncovered is the hybrid path - the header's rate, no length test, raw kept`() {
        // A reading (L = 1 s) that would make every rate impossible: skipped, because the header's rate is authoritative (R3-2).
        val (raw, j) = files(Mp4Fixtures.cutOff(payload(f48, 305)), journal(f48, 300))
        val o = repair(FakeRepairMedia.forFixture(f48), raw, j, lengthMs = 1_000L)
        assertEquals(Result.REPAIRED_UNVERIFIED, o.result)
        assertEquals("hybrid", o.src)
        assertEquals("journal", o.cfg)
        assertEquals(305, o.samples)
        assertTrue(o.mismatch!!.startsWith("journal_short="))
        assertOnlyLosslessDeletes(o)
    }

    @Test
    fun `a journal whose size disagrees with the walker logs reason=walker and falls to the parser, raw kept`() {
        val bad = journal(f48, 300).also { j ->
            // Rewrite the first size record (just after the format block) to a wrong length.
            val at = AacJournal.PREAMBLE_BYTES + 4 + 1 + 1 + f48.csd.size + 4 + 10 // after the first clock stamp
            val v = (f48.sizes[0] + 1)
            j[at] = v.toByte(); j[at + 1] = (v ushr 8).toByte()
        }
        val (raw, j) = files(Mp4Fixtures.cutOff(payload(f48, 300)), bad)
        val o = repair(FakeRepairMedia.forFixture(f48), raw, j)
        assertEquals("reason=walker frame=0", o.mismatch)
        assertFalse(o.rawDeletableAfterPublish)
    }

    @Test
    fun `D17 - no journal, 48 kHz, a reading at its true length decides 48, published, raw kept`() {
        val (raw, _) = files(Mp4Fixtures.cutOff(payload(f48, 1500)), null)
        val trueMs = RateFromReading.durationMs(1500, 48_000)
        val o = repair(FakeRepairMedia.forFixture(f48), raw, null, lengthMs = trueMs + 300)
        assertEquals(Result.REPAIRED_UNVERIFIED, o.result)
        assertEquals(true, o.rateDecided)
        assertEquals("candidate", o.cfg)
        assertOnlyLosslessDeletes(o)
    }

    @Test
    fun `D18 - no journal, a true 44_1 kHz file is AMBIGUOUS, nothing published`() {
        val (raw, _) = files(Mp4Fixtures.cutOff(payload(f44, 1500)), null)
        val o = repair(FakeRepairMedia.forFixture(f44), raw, null, lengthMs = RateFromReading.durationMs(1500, 44_100) + 200)
        assertEquals(Result.FAILED, o.result)
        assertEquals(Reason.AMBIGUOUS_RATE, o.reason)
        assertNull(o.output)
        assertFalse(File(tmp.root, "rep_${raw.name}.tmp").exists())
    }

    @Test
    fun `D19 - one decoder error in the whole file means nothing published`() {
        val (raw, _) = files(Mp4Fixtures.cutOff(payload(f48, 1500)), null)
        val media = FakeRepairMedia.forFixture(f48).apply { injectedDecodeErrors = 1 }
        val o = repair(media, raw, null, lengthMs = RateFromReading.durationMs(1500, 48_000))
        assertEquals(Reason.DECODE, o.reason)
        assertNull(o.output)
        // Always-on counts (decision 2026-11-27): the line says how many buffers were good, of how many frames.
        assertTrue(o.line("x", "id", 0, 1).render(), o.line("x", "id", 0, 1).render().contains("decode good=1499/1500 out=48000/2"))
    }

    @Test
    fun `D5 - a zero hole is PARTIAL, published with the raw kept`() {
        val p = payload(f48, 1500).also { java.util.Arrays.fill(it, f48.offsets()[700].toInt() + 5, f48.offsets()[700].toInt() + 3000, 0) }
        val (raw, _) = files(Mp4Fixtures.cutOff(p), null)
        val media = FakeRepairMedia.forFixture(f48)
        val o = repair(media, raw, null, lengthMs = RateFromReading.durationMs(1500, 48_000))
        assertEquals(Result.PARTIAL, o.result)
        assertTrue(o.lostBytes > 0)
        assertOnlyLosslessDeletes(o)
    }

    @Test
    fun `D1 - a file with its moov that plays is published as it is, one that does not is UNKNOWN_DAMAGE`() {
        val (raw, _) = files(Mp4Fixtures.finished(payload(f48, 50)), null)
        assertEquals(Result.PLAYS_AS_IS, repair(FakeRepairMedia(emptySet()).apply { rawPlays = true }, raw, null).result)
        assertEquals(Reason.UNKNOWN_DAMAGE, repair(FakeRepairMedia(emptySet()), raw, null).reason)
    }

    @Test
    fun `D7, D8, D9 - unknown format kept, no payload removed, unreadable bytes kept`() {
        val unknown = tmp.newFile().apply { writeBytes(ByteArray(5000) { 3 }) }
        assertEquals(Reason.UNKNOWN_FORMAT, repair(FakeRepairMedia(emptySet()), unknown, null).reason)
        val empty = files(Mp4Fixtures.cutOff(ByteArray(0)), null).first
        assertEquals(Result.NO_AUDIO, repair(FakeRepairMedia(emptySet()), empty, null).result)
        val junk = files(Mp4Fixtures.cutOff(ByteArray(9000).also { java.util.Random(3).nextBytes(it) }), null).first
        val o = repair(FakeRepairMedia(emptySet()), junk, null, lengthMs = 40_000)
        assertEquals(Result.FAILED, o.result) // D9: never D8
    }

    @Test
    fun `D12 - a call starting mid-repair cancels it, and no output is left`() {
        val (raw, _) = files(Mp4Fixtures.cutOff(payload(f48, 1500)), null)
        var calls = 0
        val o = repair(FakeRepairMedia.forFixture(f48), raw, null, lengthMs = 40_000) { ++calls > 1 }
        assertEquals(Result.CANCELLED, o.result)
        assertNull(o.output)
        assertFalse(File(tmp.root, "rep_${raw.name}.tmp").exists())
    }

    @Test
    fun `the real killed ffmpeg m4a with no journal walks to the encoder's own sizes`() {
        val bytes = RepairFixtures.bytes("killed_ff_48k_mono.m4a")
        val sizes = RepairFixtures.bytes("full_ff_48k_mono.sizes").toString(Charsets.US_ASCII).trim().lines().map { it.trim().trimEnd(',').toInt() }
        val w = Mp4BoxWalk.walk(bytes.size.toLong(), Mp4BoxWalk.of(bytes)) as Mp4BoxWalk.Result.CutOff
        val walk = AacFileWalk(AacRawParser.forRate(48_000)!!, Mp4BoxWalk.of(bytes)).walk(w.payloadStart, w.payloadEnd, channels = 1)
        assertEquals(0L, walk.lostBytes)
        assertTrue(walk.count > 100)
        assertEquals(sizes.take(walk.count), walk.lengths.copyOf(walk.count).toList())
    }

    @Test
    fun `the raw is never changed by any repair`() {
        val mp4 = Mp4Fixtures.cutOff(payload(f48, 300, 40))
        val (raw, j) = files(mp4, journal(f48, 320))
        repair(FakeRepairMedia.forFixture(f48), raw, j)
        assertArrayEquals(mp4, raw.readBytes())
    }
}
