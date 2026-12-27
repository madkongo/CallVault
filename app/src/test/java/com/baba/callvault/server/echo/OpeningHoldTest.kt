/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.echo

import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.server.echo.AppCallRig.Companion.LATE
import com.baba.callvault.server.echo.AppCallRig.Companion.RATE
import com.baba.callvault.server.echo.AppCallRig.Companion.farVoice
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.services.recording.RecorderHealthText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/** BabApps #698, design §6 test 6: the one finished opening the recorder keeps, its `opening:` line and its answers. */
class OpeningHoldTest {

    private val timers = ArrayList<Pair<Long, () -> Unit>>()
    private val hold = OpeningHold { delayMs, block -> timers += delayMs to block }

    /** An 8 s call whose delay went live at 4 s, or never. The near side is loud and the far side silent in second [quietFar]. */
    private fun window(delay: Int = LATE, quietFar: Int? = null, nearPeak: Int = 6_000): OpeningWindow {
        val near = farVoice(8, isPausing = false, seed = 5).also { s -> for (i in s.indices) s[i] = (s[i] * nearPeak / 6_000).toShort() }
        val far = farVoice(8, isPausing = false, seed = 6).also { s -> if (quietFar != null) s.fill(0, quietFar * RATE, (quietFar + 1) * RATE) }
        val window = OpeningWindow(Long.MAX_VALUE)
        for (at in 0 until 8 * RATE step 960) {
            window.fed(EncoderPump.Feed.QUEUED, AppCallRig.bytes(near, at), AppCallRig.bytes(far, at), if (at < 4 * RATE) 0 else delay)
        }
        return window
    }

    private fun handOver(id: Long, window: OpeningWindow = window()) = hold.handOver(id, window, { 0 }, ScrcpyAudioCodec.OPUS, 24_000, 1)
    private fun read(id: Long) = OpeningAnswer.parse(hold.read(id, ByteArrayOutputStream()))

    @Test
    fun `test 6 another capture's id gets nothing and leaves the opening, and a second read gets nothing`() {
        handOver(7)
        assertEquals(OpeningAnswer.Gone, read(8))
        assertTrue(read(7) is OpeningAnswer.Ok)
        assertEquals(OpeningAnswer.Gone, read(7))
    }

    @Test
    fun `test 6 an opening nobody read is dropped after a minute, and the next call's line says so once`() {
        handOver(7)
        assertEquals(60_000L, timers.single().first)
        timers.single().second()
        assertEquals(OpeningAnswer.Gone, read(7))
        assertEquals(listOf(OpeningLine.DROPPED, OpeningLine.NONE), handOver(8, window(delay = 0)).lines())
        assertEquals(OpeningLine.NONE, handOver(9, window(delay = 0)))
    }

    @Test
    fun `test 6 a later call takes the place only with an opening of its own, and the old timer never drops the new one`() {
        handOver(7)
        handOver(8, window(delay = 0))
        assertTrue("a call with nothing to correct clears nothing", read(7) is OpeningAnswer.Ok)
        handOver(9)
        handOver(10)
        assertEquals(OpeningAnswer.Gone, read(9))
        timers[1].second()
        assertTrue(read(10) is OpeningAnswer.Ok)
    }

    @Test
    fun `the line carries what this capture used, and reads back as it was written`() {
        val line = handOver(7)
        assertEquals("opening: ready id=7 rule=A delayMs=270 swapFrames=215 codec=opus bitRate=24000 channels=1", line)
        val offer = OpeningLine.read("sync\n$line\nfinish: id=7", 7) as OpeningLine.Read.Offer
        assertEquals(OpeningLine.Ready(7, OpeningLine.Rule.A, 270, 215, ScrcpyAudioCodec.OPUS, 24_000, 1), offer.ready)
        val aac = hold.handOver(8, window(), { 0 }, ScrcpyAudioCodec.AAC, 32_000, 2)
        assertEquals("AAC frames hold 1,024 samples", (4 * RATE + 14_400 + 1_023) / 1_024, (OpeningLine.read(aac, 8) as OpeningLine.Read.Offer).ready.swapFrames)
    }

    @Test
    fun `a line that is damaged, unknown or another capture's is never an offer`() {
        val line = handOver(7)
        assertEquals(OpeningLine.Read.Unusable, OpeningLine.read(line, 8))
        assertEquals(OpeningLine.Read.Unusable, OpeningLine.read(line, null))
        assertEquals(OpeningLine.Read.Unusable, OpeningLine.read(line.dropLast(1) + "3", 7))
        assertEquals(OpeningLine.Read.Unusable, OpeningLine.read("opening: something new", 7))
        listOf(null, "", "finish: id=7", OpeningLine.NONE, OpeningLine.DROPPED, OpeningLine.off(OpeningLine.Off.CHUNK), OpeningLine.late(7, 270, 61_000))
            .forEach { assertEquals("$it", OpeningLine.Read.Nothing, OpeningLine.read(it, 7)) }
    }

    @Test
    fun `every line the recorder writes is a typed line in the app's log`() {
        val lines = OpeningLine.Off.entries.map(OpeningLine::off) + OpeningLine.NONE + OpeningLine.DROPPED + OpeningLine.late(7, 270, 61_000) + handOver(7)
        lines.forEach { assertEquals(it, OpeningLine.typed(it)?.render()) }
        lines.forEach { assertNotNull("in the health text: $it", RecorderHealthText.healthLine(it)) }
        assertNull(OpeningLine.typed("opening: off reason=Dana"))
    }

    @Test
    fun `the stretch to compare is where the far side is quiet now and one delay earlier, inside the swap`() {
        hold.handOver(7, window(quietFar = 2), { 0 }, ScrcpyAudioCodec.OPUS, 24_000, 1)
        val from = (read(7) as OpeningAnswer.Ok).checkFrom!!
        assertTrue("$from", from >= 2 * RATE + LATE && from + Opening.RUN_FRAMES <= 3 * RATE)
        handOver(8)
        assertNull("a far side that never pauses leaves none", (read(8) as OpeningAnswer.Ok).checkFrom)
        handOver(9, window(quietFar = 2, nearPeak = 100))
        assertNull("nor does one under -50 dBFS", (read(9) as OpeningAnswer.Ok).checkFrom)
    }

    @Test
    fun `an opening that cannot be written is a failed answer, never a throw`() {
        handOver(7)
        val broken = object : OutputStream() { override fun write(b: Int) { throw IOException("no space") } }
        assertEquals(OpeningAnswer.Failed, OpeningAnswer.parse(hold.read(7, broken)))
        listOf(null, "", "v2;ok;frames=1;check=0", "v1;ok;frames=1", "v1;ok;frames=x;check=0").forEach { assertEquals(OpeningAnswer.Failed, OpeningAnswer.parse(it)) }
    }
}
