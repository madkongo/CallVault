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
import java.lang.ref.WeakReference

/** BabApps #698, design §6 test 6: the one finished opening the recorder keeps, its `opening:` line and its answers. */
class OpeningHoldTest {

    private val timers = ArrayList<Pair<Long, () -> Unit>>()
    private val hold = OpeningHold { delayMs, block -> timers += delayMs to block }

    /** An 8 s call whose delay went live at 4 s, or never. The near side is loud and the far side silent in second [quietFar]. */
    private fun window(
        delay: Int = LATE, quietFar: Int? = null, seconds: Int = 8, nearPeak: (Int) -> Int = { 6_000 }, newBlock: (Int) -> ByteArray = ::ByteArray,
    ): OpeningWindow {
        val near = farVoice(seconds, isPausing = false, seed = 5).also { s -> for (i in s.indices) s[i] = (s[i] * nearPeak(i) / 6_000).toShort() }
        val far = farVoice(seconds, isPausing = false, seed = 6).also { s -> if (quietFar != null) s.fill(0, quietFar * RATE, (quietFar + 1) * RATE) }
        val window = OpeningWindow(Long.MAX_VALUE, newBlock)
        for (at in 0 until seconds * RATE step 960) {
            window.fed(EncoderPump.Feed.QUEUED, AppCallRig.bytes(near, at), AppCallRig.bytes(far, at), if (at < 4 * RATE) 0 else delay)
        }
        return window
    }

    /** The far side's first word comes back 245 ms late, and the rest of it 270. */
    private fun movingDelay(): OpeningWindow {
        val far = farVoice(8, isPausing = false).also { s -> for (i in s.indices) if (i !in RATE until 2 * RATE && i < 3 * RATE) s[i] = 0 }
        return AppCallRig.window(AppCallRig.micWithMovingCopy(far) { if (it < 5 * RATE / 2) 11_760 else LATE }, far, changeAt = 4 * RATE, delay = LATE)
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
        hold.callEnded(7)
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
        hold.callEnded(9)
        handOver(10)
        hold.callEnded(10)
        assertEquals(OpeningAnswer.Gone, read(9))
        timers.first().second()
        assertTrue(read(10) is OpeningAnswer.Ok)
    }

    @Test
    fun `the minute starts at the call's stop, also when its loop ended long before or ends after it`() {
        handOver(7)
        assertEquals("a mic given up early ends the loop, not the call", 0, timers.size)
        hold.callEnded(7)
        assertEquals(1, timers.size)
        assertTrue(read(7) is OpeningAnswer.Ok)

        hold.callEnded(8)
        assertEquals("nothing is held for it yet", 1, timers.size)
        handOver(8)
        assertEquals(2, timers.size)
        timers.last().second()
        assertEquals(OpeningAnswer.Gone, read(8))
    }

    @Test
    fun `once the opening was read, the waiting timer does not keep its sound in memory`() {
        val blocks = ArrayList<WeakReference<ByteArray>>()
        handOver(7, window(newBlock = { size -> ByteArray(size).also { blocks += WeakReference(it) } }))
        hold.callEnded(7)
        assertTrue(read(7) is OpeningAnswer.Ok)
        assertEquals("the timer is still waiting", 1, timers.size)
        for (round in 1..50) {
            if (blocks.all { it.get() == null }) break
            System.gc()
            Thread.sleep(20)
        }
        assertEquals("blocks still held", 0, blocks.count { it.get() != null })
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

    private fun checkFrom(id: Long, window: OpeningWindow): Int? {
        handOver(id, window)
        return (read(id) as OpeningAnswer.Ok).checkFrom
    }

    @Test
    fun `the stretch to compare is the loudest one after the change, not the first`() {
        // From the change on both sides are quiet for a second, as with noise in a room: over -50 dBFS, but far from speech.
        val noise = checkFrom(7, window(quietFar = 4, nearPeak = { if (it in 4 * RATE until 5 * RATE) 600 else 6_000 }))!!
        assertTrue("$noise", noise >= 5 * RATE - UNMEASURED)
        val loud = 7 * RATE until 7 * RATE + RATE / 2
        val from = checkFrom(8, window(seconds = 12, nearPeak = { if (it in loud) 18_000 else 1_000 }))!!
        assertTrue("$from", from + UNMEASURED in loud && from + MEASURED_TO - 1 in loud)
    }

    @Test
    fun `a call that is under -50 dBFS after the change has nothing there to compare`() {
        assertNull(checkFrom(7, window(seconds = 5, quietFar = 4, nearPeak = { if (it < 4 * RATE) 6_000 else 100 })))
    }

    @Test
    fun `louder sound later than five seconds after the change is not looked for`() {
        val from = checkFrom(7, window(seconds = 12, nearPeak = { if (it >= 9 * RATE) 18_000 else 1_000 }))!!
        assertTrue("$from", from >= 4 * RATE + 960 && from + Opening.RUN_FRAMES <= 9 * RATE)
    }

    @Test
    fun `however loud a stretch before the change is, one after it is taken`() {
        val from = checkFrom(7, window(quietFar = 2, nearPeak = { if (it < 4 * RATE) 18_000 else 1_000 }))!!
        assertTrue("not before one chunk after the change: $from", from >= 4 * RATE + 960)
    }

    @Test
    fun `a stretch after the change that is too quiet is passed over for a later one`() {
        // Both sides quiet for the second after the change.
        val from = checkFrom(7, window(quietFar = 4, nearPeak = { if (it in 4 * RATE until 5 * RATE) 0 else 6_000 }))!!
        assertTrue("$from", from >= 4 * RATE + RATE / 2)
    }

    @Test
    fun `without a stretch after the change it is where the far side is quiet now and one delay earlier`() {
        // The delay is known and never went live: 8 s without a change.
        fun early(id: Long, window: OpeningWindow): Int? {
            hold.handOver(id, window, { LATE }, ScrcpyAudioCodec.OPUS, 24_000, 1)
            return (read(id) as OpeningAnswer.Ok).checkFrom
        }
        val from = early(7, window(delay = 0, quietFar = 2))!!
        assertTrue("$from", from >= 2 * RATE + LATE + 960 && from + Opening.RUN_FRAMES <= 3 * RATE)
        assertNull("a far side that never pauses leaves none", early(8, window(delay = 0)))
        assertNull("nor does one under -50 dBFS", early(9, window(delay = 0, quietFar = 2, nearPeak = { 100 })))
    }

    @Test
    fun `a line-up that failed is told as that, not as a call without a late copy`() {
        val line = hold.handOver(7, window(delay = 0), { null }, ScrcpyAudioCodec.OPUS, 24_000, 1)
        assertEquals("opening: off reason=line-up-failed", line)
        assertEquals(OpeningLine.Read.Nothing, OpeningLine.read(line, 7))
        assertTrue("one that failed after the change keeps its delay", OpeningLine.read(hold.handOver(8, window(), { null }, ScrcpyAudioCodec.OPUS, 24_000, 1), 8) is OpeningLine.Read.Offer)
    }

    @Test
    fun `test 21 the answer says how many delays were used and their range, and reads back as it was written`() {
        handOver(7, movingDelay())
        val text = hold.read(7, ByteArrayOutputStream())
        assertTrue(text, text.startsWith("v1;ok;frames=${8 * RATE};check="))
        assertTrue(text, text.endsWith(";stretches=2;tried=2;heard=2;delays=2;minMs=245;maxMs=270"))
        val answer = OpeningAnswer.parse(text) as OpeningAnswer.Ok
        assertEquals(OpeningDelays.Used(stretches = 2, tried = 2, heard = 2, delays = 2, minMs = 245, maxMs = 270), answer.used)
        assertEquals(text, OpeningAnswer.ok(answer.frames, answer.checkFrom, answer.used))
        listOf("v1;ok;frames=1;check=0", text.substringBeforeLast(';'), "$text;more=1").forEach { assertEquals(it, OpeningAnswer.Failed, OpeningAnswer.parse(it)) }
    }

    @Test
    fun `an opening that cannot be written is a failed answer, never a throw`() {
        handOver(7)
        val broken = object : OutputStream() { override fun write(b: Int) { throw IOException("no space") } }
        assertEquals(OpeningAnswer.Failed, OpeningAnswer.parse(hold.read(7, broken)))
        listOf(null, "", "v2;ok;frames=1;check=0", "v1;ok;frames=1", "v1;ok;frames=x;check=0").forEach { assertEquals(OpeningAnswer.Failed, OpeningAnswer.parse(it)) }
    }

    private companion object {
        /** Of the 20 chunks of a stretch, the loudness of the 3rd to the 16th counts. */
        const val UNMEASURED = 2 * 960
        const val MEASURED_TO = 16 * 960
    }
}
