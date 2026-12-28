/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.echo

import com.baba.callvault.server.echo.AppCallRig.Companion.LATE
import com.baba.callvault.server.echo.AppCallRig.Companion.RATE
import com.baba.callvault.server.echo.AppCallRig.Companion.farVoice
import com.baba.callvault.server.echo.AppCallRig.Companion.micWithLateCopy
import com.baba.callvault.server.echo.AppCallRig.Companion.opening
import com.baba.callvault.server.echo.AppCallRig.Companion.pcm
import com.baba.callvault.server.echo.AppCallRig.Companion.shorts
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.FinishLine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** BabApps #698, design §6 tests 1 to 5: the copy of an app call's opening, and what the capture loop keeps when it fails. */
class OpeningWindowTest {

    /** How much of the sound comes back [lag] frames later: 1 = all of it. */
    private fun echo(mono: ShortArray, lag: Int, from: Int, to: Int): Double {
        var both = 0.0
        var power = 0.0
        for (i in from until to - lag) { both += mono[i].toDouble() * mono[i + lag]; power += mono[i].toDouble() * mono[i] }
        return abs(both / power)
    }

    @Test
    fun `test 1 the corrected opening holds the far voice once from the first second, where the recording holds it twice`() {
        val far = farVoice(16)
        val rig = AppCallRig()
        rig.play(micWithLateCopy(far), far)
        val opening = opening(rig.end())

        assertEquals(OpeningLine.Rule.A, opening.rule)
        assertEquals(LATE.toDouble(), opening.delayFrames.toDouble(), 48.0)
        val before = rig.changedAtFrame
        assertTrue("nothing was recorded before the delay went live", before > 3 * RATE)
        val recorded = shorts(rig.live.toByteArray()).let { s -> ShortArray(s.size / 2) { ((s[2 * it] + s[2 * it + 1]) / 2).toShort() } }
        val corrected = shorts(pcm(opening, channels = 1))
        assertTrue("the recording must hold the echo, or this proves nothing", echo(recorded, LATE, 0, before) > 0.3)
        assertTrue("late copy left: ${echo(corrected, LATE, 0, before)}", echo(corrected, LATE, 0, before) < 0.1)
        assertTrue("late copy left in the first second", echo(corrected, LATE, 0, RATE) < 0.1)
    }

    /** Rounds of 20 ms fed straight to the window: [delayAt] says what the far side of each was mixed with. */
    private fun window(seconds: Double, delayAt: (Int) -> Int): Triple<OpeningWindow, ShortArray, ShortArray> {
        val frames = (seconds * RATE).toInt()
        val near = farVoice(frames / RATE + 1, isPausing = false, seed = 5)
        val far = farVoice(frames / RATE + 1, isPausing = false, seed = 6)
        val mixed = ShortArray(frames) { i -> (i - delayAt(i / 960 * 960)).let { if (it >= 0) far[it] else 0 } }
        val window = OpeningWindow(Long.MAX_VALUE)
        for (at in 0 until frames step 960) window.fed(EncoderPump.Feed.QUEUED, AppCallRig.bytes(near, at), AppCallRig.bytes(mixed, at), delayAt(at))
        return Triple(window, near, mixed)
    }

    @Test
    fun `test 2 from the moment the delay went live the mix is the recording's own, a second move 200 ms later included`() {
        val change = 4 * RATE
        val (window, near, mixed) = window(8.0) { if (it < change) 0 else if (it < change + 9_600) LATE else LATE + 960 }
        val opening = opening(window.end(960) { 0 })
        val stereo = shorts(pcm(opening, channels = 2))

        assertEquals(LATE, opening.delayFrames)
        val after = change until opening.frames
        assertArrayEquals(ShortArray(after.count()) { near[change + it] }, ShortArray(after.count()) { stereo[2 * (change + it)] })
        assertArrayEquals(ShortArray(after.count()) { mixed[change + it] }, ShortArray(after.count()) { stereo[2 * (change + it) + 1] })
        assertArrayEquals("before it, the far side is $LATE frames later", ShortArray(change) { if (it < LATE) 0 else mixed[it - LATE] }, ShortArray(change) { stereo[2 * it + 1] })
        assertEquals("the swap ends at the first frame 300 ms after the change", (change + 14_400) / 960, opening.swapFrames)
    }

    @Test
    fun `test 2 the copy stops 5 s after the change, and never passes a minute`() {
        assertEquals(9 * RATE, opening(window(14.0) { if (it < 4 * RATE) 0 else LATE }.first.end(960) { 0 }).frames)
        assertEquals(60 * RATE, opening(window(64.0) { if (it < 58 * RATE) 0 else LATE }.first.end(960) { 0 }).frames)
    }

    @Test
    fun `test 3 a delay that settled and never went live corrects a whole short call, and is too late for a long one`() {
        val far = farVoice(8, isPausing = false)
        val rig = AppCallRig()
        rig.play(micWithLateCopy(far), far)
        assertEquals("this test is about a delay that never went live", 0, rig.farAligner.liveDelayFrames)
        val whole = opening(rig.end())
        assertEquals(OpeningLine.Rule.B, whole.rule)
        assertEquals(LATE.toDouble(), whole.delayFrames.toDouble(), 48.0)
        assertEquals("every frame", 8 * 50, whole.swapFrames)
        assertTrue(echo(shorts(pcm(whole, channels = 1)), LATE, 0, 8 * RATE) < 0.1)
    }

    /** The third search is the one that settles a delay; here it finishes only after the last chunk. */
    private fun callWhoseLastSearchIsLate(seconds: Int): OpeningWindow.End {
        var searches = 0
        var last: Runnable? = null
        val rig = AppCallRig(EchoAligner { if (++searches < 3) it.run() else last = it })
        val far = farVoice(seconds, isPausing = false)
        rig.play(micWithLateCopy(far), far)
        last!!.run()
        return rig.end()
    }

    @Test
    fun `test 3 a finished search nobody took yet still gives its delay`() {
        val whole = opening(callWhoseLastSearchIsLate(6))
        assertEquals(OpeningLine.Rule.B, whole.rule)
        assertEquals(LATE.toDouble(), whole.delayFrames.toDouble(), 48.0)
    }

    @Test
    fun `test 3 the same on a call longer than the window keeps the recording`() {
        val late = callWhoseLastSearchIsLate(70) as OpeningWindow.End.Late
        assertEquals(LATE.toDouble(), late.delayFrames.toDouble(), 48.0)
        assertEquals(70L * RATE, late.atFrames)
    }

    @Test
    fun `a call without a late copy has nothing to correct`() {
        val far = farVoice(8)
        val rig = AppCallRig()
        rig.play(farVoice(8, seed = 9), far)
        assertEquals(OpeningWindow.End.None, rig.end())
    }

    @Test
    fun `test 4 a paused stretch is in neither the file nor the copy`() {
        val far = farVoice(16)
        val near = micWithLateCopy(far)
        val rig = AppCallRig()
        rig.play(near, far, toFrame = RATE)
        rig.isPaused = true
        rig.play(near, far, RATE, 2 * RATE)
        rig.isPaused = false
        rig.play(near, far, 2 * RATE)
        val opening = opening(rig.end())
        val stereo = pcm(opening, channels = 2)
        val live = rig.live.toByteArray()
        val change = rig.changedAtFrame * 4
        assertArrayEquals("the same place in both", live.copyOfRange(change, stereo.size), stereo.copyOfRange(change, stereo.size))
        assertEquals("the near side is the file's own from the start", shorts(live).filterIndexed { i, _ -> i % 2 == 0 }.take(opening.frames), shorts(stereo).filterIndexed { i, _ -> i % 2 == 0 })
    }

    @Test
    fun `test 4 a chunk the encoder did not take drops the copy`() {
        val far = farVoice(16)
        val near = micWithLateCopy(far)
        val rig = AppCallRig()
        rig.play(near, far, toFrame = 2 * RATE)
        rig.io.isTaking = false
        rig.play(near, far, 2 * RATE, 2 * RATE + 960)
        rig.io.isTaking = true
        rig.play(near, far, 2 * RATE + 960)
        assertEquals(OpeningLine.Off.CHUNK, (rig.end() as OpeningWindow.End.Off).reason)
    }

    @Test
    fun `test 5 running out of memory for the copy leaves every chunk recorded and the file finished`() {
        val far = farVoice(12)
        var blocks = 0
        val rig = AppCallRig(newBlock = { if (++blocks == 3) throw OutOfMemoryError() else ByteArray(it) })
        rig.play(micWithLateCopy(far), far)
        assertEquals("every chunk reached the encoder", 12 * 50, rig.io.queued)
        assertEquals("and the copy was not tried again", 3, blocks)
        assertEquals(FinishLine.State.FINALISED, rig.pump.finish().state)
        assertEquals(OpeningLine.Off.MEMORY, (rig.end() as OpeningWindow.End.Off).reason)
    }

    @Test
    fun `test 5 a copy that fails in any other way is off for the call, and too little free memory starts none`() {
        val far = farVoice(3)
        val broken = AppCallRig(newBlock = { ByteArray(1) })
        broken.play(micWithLateCopy(far), far)
        assertEquals(3 * 50, broken.io.queued)
        assertEquals(OpeningLine.Off.COPY, (broken.end() as OpeningWindow.End.Off).reason)

        var blocks = 0
        val small = AppCallRig(roomBytes = OpeningWindow.MIN_ROOM_BYTES - 1, newBlock = { blocks++; ByteArray(it) })
        small.play(micWithLateCopy(far), far)
        assertEquals(0, blocks)
        assertEquals(OpeningLine.Off.MEMORY, (small.end() as OpeningWindow.End.Off).reason)
    }

    @Test
    fun `test 5 an aligner that throws after the change leaves the copy equal to what was mixed`() {
        val far = farVoice(16)
        lateinit var rig: AppCallRig
        rig = AppCallRig(EchoAligner { if (rig.changedAtFrame >= 0) throw IllegalStateException("x") else it.run() })
        rig.play(micWithLateCopy(far), far)
        assertEquals("the far side passes through raw again", 0, rig.farAligner.liveDelayFrames)
        val opening = opening(rig.end())
        val stereo = pcm(opening, channels = 2)
        val change = rig.changedAtFrame * 4
        assertTrue("some of it was mixed with the delay and some without", opening.frames > rig.changedAtFrame + RATE)
        assertArrayEquals(rig.live.toByteArray().copyOfRange(change, stereo.size), stereo.copyOfRange(change, stereo.size))
    }

    @Test
    fun `the capture loop copies what it mixed right after the encoder's answer, and hands over once at its end`() {
        val loop = File("src/main/java/com/baba/callvault/server/VoipCaptureSession.kt").readText()
            .substringAfter("private fun captureLoop(").substringBefore("private fun takeForSlot(")
        val fed = loop.indexOf("val fed = pump.feed(")
        val copied = loop.indexOf("opening.fed(fed, n, fMix, farAligner.liveDelayFrames)")
        assertTrue(fed in 0 until copied && copied < loop.indexOf("totalFrames += chunkFrames"))
        assertTrue(loop.indexOf("openingHold?.handOver(finishId, opening, farAligner::settledAtEnd, codec, bitRate, encodeChannels)") > copied)
    }
}
