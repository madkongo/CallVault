package com.baba.callvault.server

import com.baba.callvault.server.CaptureSilence.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class CaptureLevelsTest {

    private val rate = 16_000

    /** Interleaved PCM-16 of [seconds]: each channel a sine of the given amplitude (0 = digital silence). */
    private fun pcm(seconds: Int, vararg amplitudes: Int): ByteArray {
        val frames = seconds * rate
        val out = ByteArray(frames * amplitudes.size * 2)
        var o = 0
        for (f in 0 until frames) {
            for (amp in amplitudes) {
                val s = if (amp == 0) 0 else (amp * sin(2 * PI * 220 * f / rate)).toInt()
                out[o++] = (s and 0xFF).toByte()
                out[o++] = (s shr 8).toByte()
            }
        }
        return out
    }

    private fun measure(channels: Int, bytes: ByteArray): CaptureLevels {
        val meter = CaptureLevelMeter(channels, rate)
        var at = 0
        while (at < bytes.size) { // fed in chunks, the way the capture loops do
            val n = minOf(4096, bytes.size - at)
            meter.accept(bytes.copyOfRange(at, at + n), n)
            at += n
        }
        return meter.levels()
    }

    @Test
    fun `a full-length file of digital zeros is nothing heard`() {
        val levels = measure(2, pcm(10, 0, 0))
        assertEquals(0, levels.loudest)
        assertEquals(Verdict.NOTHING_HEARD, CaptureSilence.judge(levels))
    }

    @Test
    fun `a mono capture of zeros is nothing heard`() {
        assertEquals(Verdict.NOTHING_HEARD, CaptureSilence.judge(measure(1, pcm(10, 0))))
    }

    @Test
    fun `dither at or under the threshold on both channels still counts as silence`() {
        assertEquals(Verdict.NOTHING_HEARD, CaptureSilence.judge(measure(2, pcm(10, 60, 100))))
    }

    @Test
    fun `a near-silent but real far side one step over the threshold is sound`() {
        // 101 of 32768 is about -50 dBFS: far quieter than a whisper over a poor line, and still sound.
        assertEquals(Verdict.SOUND, CaptureSilence.judge(measure(2, pcm(10, 0, 101))))
    }

    @Test
    fun `a quiet whisper on one channel and zeros on the other is sound`() {
        val levels = measure(2, pcm(10, 300, 0))
        assertEquals(300, levels.peak0)
        assertEquals(0, levels.peak1)
        assertEquals(Verdict.SOUND, CaptureSilence.judge(levels))
    }

    @Test
    fun `one short word in a long silent call is sound because the peak decides, not the average`() {
        val bytes = pcm(30, 0, 0)
        val word = pcm(1, 0, 2_000)
        System.arraycopy(word, 0, bytes, 12 * rate * 4, word.size)
        assertEquals(Verdict.SOUND, CaptureSilence.judge(measure(2, bytes)))
    }

    @Test
    fun `negative full-scale samples are measured as magnitudes`() {
        val bytes = byteArrayOf(0x00, 0x80.toByte(), 0, 0) // -32768 on ch0, 0 on ch1
        val levels = measure(2, bytes)
        assertEquals(32_768, levels.peak0)
    }

    @Test
    fun `a capture under five seconds is not judged`() {
        assertEquals(Verdict.UNKNOWN, CaptureSilence.judge(measure(2, pcm(4, 0, 0))))
    }

    @Test
    fun `no measurement is unknown, never silence`() {
        assertEquals(Verdict.UNKNOWN, CaptureSilence.judge(null))
    }

    @Test
    fun `a trailing partial frame is ignored`() {
        val meter = CaptureLevelMeter(2, rate)
        meter.accept(byteArrayOf(1, 0, 2, 0, 9), 5)
        assertEquals(1, meter.levels().peak0)
    }

    @Test
    fun `the levels line survives a round trip inside the recorder diagnostics`() {
        val levels = measure(2, pcm(6, 400, 0))
        val diagnostics = "overrunMs=5\n" + levels.line() + "\ncapture recovery: shellApp=ok"
        assertEquals(levels.copy(track = null), CaptureLevels.parse(diagnostics))
        assertEquals("overrunMs=5\ncapture recovery: shellApp=ok", CaptureLevels.strip(diagnostics))
    }

    @Test
    fun `a missing or garbled levels line parses to null`() {
        assertNull(CaptureLevels.parse(null))
        assertNull(CaptureLevels.parse("overrunMs=5"))
        assertNull(CaptureLevels.parse("capture levels: ch=x ms=1"))
    }

    // Review: a call recording starts at off-hook, so an outgoing call that rang out holds zeros and must not be judged.
    @Test
    fun `an incoming call is connected when its recording starts`() {
        assertEquals(true, CaptureSilence.connectedWhenRecorded(isOutgoing = false, recordedFromAnswer = false))
    }

    @Test
    fun `an outgoing call recorded from dial may only have rung out, so it is not judged`() {
        assertEquals(false, CaptureSilence.connectedWhenRecorded(isOutgoing = true, recordedFromAnswer = false))
    }

    @Test
    fun `an outgoing call recorded from answer is connected`() {
        assertEquals(true, CaptureSilence.connectedWhenRecorded(isOutgoing = true, recordedFromAnswer = true))
    }

    @Test
    fun `an unknown direction is not judged`() {
        assertEquals(false, CaptureSilence.connectedWhenRecorded(isOutgoing = null, recordedFromAnswer = true))
    }

    @Test
    fun `silence on a call that never connected is unknown, silence on a connected one is nothing heard`() {
        val silent = measure(2, pcm(10, 0, 0))
        assertEquals(Verdict.UNKNOWN, CaptureSilence.judge(silent, callConnected = false))
        assertEquals(Verdict.NOTHING_HEARD, CaptureSilence.judge(silent, callConnected = true))
        assertEquals(Verdict.SOUND, CaptureSilence.judge(measure(2, pcm(10, 0, 500)), callConnected = false))
    }

    // BabApps #416 (round 2): only EXACT zeros that run to the END of the call, long enough, with no mute or hold, are part silent.

    private fun soundThen(zeroSeconds: Int, soundSeconds: Int, tailSound: Int = 0, zeroAmp: Int = 0): ByteArray =
        pcm(soundSeconds, 3_000, 3_000) + pcm(zeroSeconds, zeroAmp, zeroAmp) + pcm(tailSound, 3_000, 3_000)

    @Test
    fun `sound then exact zeros to the end is part silent`() {
        val levels = measure(2, soundThen(zeroSeconds = 40, soundSeconds = 10))
        assertEquals(40_000L, levels.trailingZeroMs)
        assertEquals(Verdict.PART_SILENT, CaptureSilence.judge(levels))
    }

    @Test
    fun `zeros that end with sound coming back are logged but never a verdict`() {
        val levels = measure(2, soundThen(zeroSeconds = 60, soundSeconds = 10, tailSound = 10))
        assertEquals(0L, levels.trailingZeroMs)
        assertEquals(60_000L, levels.recoveredZeroMs)
        assertEquals(Verdict.SOUND, CaptureSilence.judge(levels))
    }

    @Test
    fun `quiet dither is not zeros, a held or queued call that is merely quiet stays sound`() {
        val levels = measure(2, soundThen(zeroSeconds = 60, soundSeconds = 10, zeroAmp = 40))
        assertEquals(0L, levels.trailingZeroMs)
        assertEquals(Verdict.SOUND, CaptureSilence.judge(levels))
    }

    @Test
    fun `a zero tail under 30 s is sound`() {
        assertEquals(Verdict.SOUND, CaptureSilence.judge(measure(2, soundThen(zeroSeconds = 25, soundSeconds = 200))))
    }

    @Test
    fun `a zero tail must also be a fifth of the call`() {
        // 35 s of zeros after 300 s of sound is 10 percent of the call: under the share, so sound.
        val short = measure(2, soundThen(zeroSeconds = 35, soundSeconds = 300))
        assertEquals(Verdict.SOUND, CaptureSilence.judge(short))
        // 70 s after 300 s is 19 percent: still sound; 80 s is 21 percent: part silent.
        assertEquals(Verdict.SOUND, CaptureSilence.judge(measure(2, soundThen(zeroSeconds = 70, soundSeconds = 300))))
        assertEquals(Verdict.PART_SILENT, CaptureSilence.judge(measure(2, soundThen(zeroSeconds = 80, soundSeconds = 300))))
    }

    @Test
    fun `a mono capture is judged on its own samples`() {
        val mono = pcm(10, 3_000) + pcm(40, 0)
        val levels = measure(1, mono)
        assertEquals(40_000L, levels.trailingZeroMs)
        assertEquals(Verdict.PART_SILENT, CaptureSilence.judge(levels))
    }

    @Test
    fun `one channel zero and the other with sound is not a lost capture`() {
        val levels = measure(2, pcm(10, 3_000, 3_000) + pcm(60, 0, 3_000))
        assertEquals(0L, levels.trailingZeroMs)
    }

    @Test
    fun `zeros before the first sound are a late answer, not a gap`() {
        val levels = measure(2, pcm(40, 0, 0) + pcm(10, 3_000, 3_000))
        assertEquals(0L, levels.trailingZeroMs)
        assertEquals(Verdict.SOUND, CaptureSilence.judge(levels))
    }

    @Test
    fun `a call that never had sound stays nothing heard, not part silent`() {
        assertEquals(Verdict.NOTHING_HEARD, CaptureSilence.judge(measure(2, pcm(60, 0, 0))))
    }

    @Test
    fun `the tail check explains with a mute or hold, and refuses to judge on an unknown or missing hold read`() {
        val levels = measure(2, soundThen(zeroSeconds = 40, soundSeconds = 10)) // 50 s call, tail starts at 10 s
        val start = 1_000_000L
        fun check(muted: Long = -1, unknown: Long = -1, ok: Long = -1, supported: Boolean = true) =
            CaptureSilence.tailCheck(levels, start, muted, unknown, ok, supported)
        assertEquals(CaptureSilence.TailCheck.EXPLAINED, check(muted = start + 30_000L))
        assertEquals(CaptureSilence.TailCheck.CLEAR, check(muted = start + 1_000L, ok = start + 30_000L))
        assertEquals(CaptureSilence.TailCheck.HOLD_UNKNOWN, check(ok = start + 30_000L, unknown = start + 35_000L))
        assertEquals(CaptureSilence.TailCheck.HOLD_UNKNOWN, check())
        assertEquals(CaptureSilence.TailCheck.HOLD_UNKNOWN, check(ok = start + 30_000L, supported = false))
        // An unknown read from long before the tail does not count against it.
        assertEquals(CaptureSilence.TailCheck.CLEAR, check(unknown = start + 1_000L, ok = start + 30_000L))
    }

    @Test
    fun `the tail figures survive the recorder to app line, and an older line parses as not measured`() {
        val levels = measure(2, soundThen(zeroSeconds = 40, soundSeconds = 10))
        assertEquals(levels.copy(track = null), CaptureLevels.parse("x\n" + levels.line()))
        val old = CaptureLevels.parse("capture levels: ch=2 ms=50000 p0=3000 p1=3000")
        assertEquals(CaptureLevels.NOT_MEASURED, old!!.trailingZeroMs)
        assertEquals(Verdict.SOUND, CaptureSilence.judge(old))
    }

    @Test
    fun `a zero tail on a call that had not connected is not judged`() {
        assertEquals(Verdict.SOUND, CaptureSilence.judge(measure(2, soundThen(zeroSeconds = 40, soundSeconds = 10)), callConnected = false))
    }

    // ---- BabApps #432: the per-channel record ----

    @Test
    fun `the meter records every 100 ms window of every channel, before any downmix`() {
        val bytes = pcm(2, 0, 2_000) + pcm(1, 50, 2_000) + pcm(1, 2_000, 0)
        val track = measure(2, bytes).track!!
        assertEquals(40, track.windows)
        assertEquals(com.baba.callvault.services.recording.verdict.LevelClass.ZERO, track.classAt(0, 0))
        assertEquals(com.baba.callvault.services.recording.verdict.LevelClass.SOUND, track.classAt(1, 0))
        // ch0's 50 (dither) and then its 2000 (sound) are one non-zero run, which is sound: the record keeps exact zeros and "any sound".
        assertEquals(com.baba.callvault.services.recording.verdict.LevelClass.SOUND, track.classAt(0, 25))
        assertEquals(com.baba.callvault.services.recording.verdict.LevelClass.SOUND, track.classAt(0, 35))
        assertEquals(com.baba.callvault.services.recording.verdict.LevelClass.ZERO, track.classAt(1, 35))
    }

    @Test
    fun `a mono capture records one channel`() {
        val track = measure(1, pcm(3, 0)).track!!
        assertEquals(1, track.channels)
        assertEquals(30, track.windows)
    }

    @Test
    fun `the old levels line is exactly what it was, and the record is a separate line`() {
        val levels = measure(2, pcm(10, 0, 2_000))
        assertEquals(true, levels.line().matches(Regex("""capture levels: ch=2 ms=10000 p0=0 p1=\d+ tail0=0 gap0=0""")))
        assertEquals(false, "levels2" in levels.line())
        assertEquals(1, (levels.line() + "\n" + levels.track!!.line()).lines().count { it.startsWith("levels2:") })
    }

    @Test
    fun `the old reader keeps working on a diagnostics text that also carries the record`() {
        val levels = measure(2, pcm(10, 0, 2_000))
        val text = "x=1\n" + levels.line() + "\n" + levels.track!!.line()
        val parsed = CaptureLevels.parse(text)!!
        assertEquals(levels.peak1, parsed.peak1)
        assertEquals(levels.track!!.windows, parsed.track!!.windows)
        assertEquals("x=1", CaptureLevels.strip(text))
    }

    @Test
    fun `an older recorder's text has the old line only, so the record is absent and never invented`() {
        val parsed = CaptureLevels.parse("capture levels: ch=2 ms=10000 p0=0 p1=2000 tail0=0 gap0=0")!!
        assertEquals(null, parsed.track)
    }

    @Test
    fun `a channel that only ever carried dither is a dither run, not sound`() {
        val track = measure(2, pcm(2, 50, 2_000)).track!!
        assertEquals(com.baba.callvault.services.recording.verdict.LevelClass.DITHER, track.classAt(0, 5))
        assertEquals(com.baba.callvault.services.recording.verdict.LevelClass.SOUND, track.classAt(1, 5))
    }
}
