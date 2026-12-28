/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.server.encoder.EncoderIo
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.OutputEvent
import com.baba.callvault.services.recording.verdict.CallFacts
import com.baba.callvault.services.recording.verdict.CallVerdict
import com.baba.callvault.services.recording.verdict.CapturePath
import com.baba.callvault.services.recording.verdict.Connection
import com.baba.callvault.services.recording.verdict.FinishState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

import com.baba.callvault.data.health.UnverifiedReason
import com.baba.callvault.services.recording.verdict.GapStatement

internal class RunTimeline : EncoderIo {
    var frames = 0L
    var silence = 0L
    val gapsAt = mutableListOf<Long>()
    private var ordered = false
    private var liveFrames = 0L
    var onInput: (Long) -> Unit = {}
    private var silent = false
    override fun dequeueInput(timeoutUs: Long) = 0
    override fun queueInput(index: Int, data: ByteArray, length: Int, ptsUs: Long) {
        assertEquals(frames * 1_000_000 / 48000, ptsUs)
        val zero = (0 until length).all { data[it] == 0.toByte() }
        if (zero && !silent) gapsAt.add(frames)
        silent = zero
        if (zero) silence += length / 2
        if (!zero && ordered) {
            for (frame in 0 until length / 2 step 480) {
                assertEquals("live frame ${liveFrames + frame}", ((liveFrames + frame) / 960 % 100 + 1).toByte(), data[frame * 2])
            }
            liveFrames += length / 2
        }
        frames += length / 2
        onInput(frames)
    }
    override fun queueEos(index: Int) {}
    override fun dequeueOutput(timeoutUs: Long): OutputEvent = OutputEvent.TryAgain
    override fun startMuxer() {}
    override fun writeAndRelease(index: Int, size: Int, config: Boolean, toMuxer: Boolean) {}
    override fun stopCodec() {}
    override fun releaseCodec() {}
    override fun stopMuxer() {}
    override fun releaseMuxer() {}

    lateinit var levels: CaptureLevels
    val track get() = levels.track!!
    val windows get() = track.gapWindows(0, track.windows)
    val h: LoopHarness
        get() = harness
    private lateinit var harness: LoopHarness
    val log get() = h.recoveryText()

    fun record(
        holes: List<LongRange>, composite: Boolean = false, readyAt: Long = 0, stop: Long = 60000,
        mode: (Long) -> Int? = { 2 }, managed: (Long) -> Boolean? = { true }, code: Int = 0,
        death: Long = Long.MAX_VALUE, reopen: Boolean = false, stallWatch: LongRange = LongRange.EMPTY,
        sequence: Boolean = false, source: DirectModeWatch? = null,
        beforeRead: RunTimeline.(Long) -> Unit = {},
    ): RunTimeline {
        ordered = sequence
        val mixer = if (composite) CallComposite(48000, 0, { h.clock.now }, null, delayMs = 1000L) else null
        val driver = mixer?.let { CompositeDriver(it, 48000) {
            h.clock.now * 1_000_000L
        } }
        this.mixer = mixer
        harness = LoopHarness(stop, { at ->
            beforeRead(at)
            when {
                at >= death -> -6
                holes.any { at in it } -> code
                else -> 3840
            }
        }, modeAt = mode, managedAt = managed, driver = driver, queueCapacity = 7000)
        if (reopen) h.opens.add(OpenPlan.Ok())
        h.exactStop = true
        h.first.sequenceAudio = sequence
        h.first.emptyReadMs = 0
        h.first.stamp = { h.clock.now * 1_000_000L to h.first.goodReads * 960L }
        h.watchReady = { it !in stallWatch && (it < holes.first().first || it >= readyAt) }
        h.capture(source ?: h.watch)
        val result = concurrent?.get(10, java.util.concurrent.TimeUnit.SECONDS) ?: encode()
        levels = CaptureLevels.parse(result.levelsLine)!!
        assertEquals(frames / 48, levels.millis)
        return this
    }

    var mixer: CallComposite? = null
    private var concurrent: java.util.concurrent.FutureTask<EncodeResult>? = null

    fun startStoppingEncoder() {
        val task = java.util.concurrent.FutureTask { encode() }
        concurrent = task
        Thread(task, "test-encoder").apply { isDaemon = true }.start()
    }

    private fun encode() = DirectEncodeLoop(
            h.queue, EncoderPump(this) { h.clock.now }, captureChannels = 2, encodeChannels = 1,
            liveRun = LiveCaptureZeroRun.begin(), readerFinished = { h.queue.isClosed }, stopping = { concurrent != null }, faults = DebugFaults.NONE,
        ).run()

    fun outcome(ms: Long = 0L) = CallVerdict.judge(
        CallFacts(path = CapturePath.DIRECT, finish = FinishState.FINALISED, sizeBytes = 100_000L,
            track = track, connection = Connection.Yes(0L), readFaultMs = ms),
    )

    fun gap(seconds: Int, ms: Long = 0L) {
        assertEquals(log, CallOutcome.Unverified(UnverifiedReason.GAP_RESUMED), outcome(ms))
        assertEquals(log, seconds, GapStatement.of(outcome(ms), track, false)?.seconds)
    }
}

class RunTimelineTest {
    // The resumed chunk takes 20 ms. Both runs last exactly 300 ms from the previous good read.
    private val pair = listOf(40000L..40279L, 40500L..40779L)

    private fun joined(composite: Boolean) {
        val r = RunTimeline().record(pair, composite, readyAt = 41500)
        assertEquals(r.log, listOf(40000L * 48, 40420L * 48), r.gapsAt)
        assertEquals(r.h.first.goodReads * 960L + 19200L, r.frames)
        assertEquals(2, r.log.split("filledMs=200 same-record").size - 1)
        r.gap(1)
    }

    @Test fun compositeJoin() = joined(true)
    @Test fun ticketJoin() = joined(false)

    @Test fun settleAll() {
        val five = List(5) { 40000L + it * 500..40279L + it * 500 }
        for (r in listOf(
            RunTimeline().record(five, true, 46000, stop = 42500),
            RunTimeline().record(pair, true, 46000, stop = 40900),
            RunTimeline().record(pair, true, 46000, stop = 41700, death = 40900),
        )) {
            assertEquals(r.log, r.h.first.goodReads * 960L, r.frames)
            // The last composite sample was at 39 s. At 42.5 s the blind rule applies.
            assertEquals(r.log, if (r.h.clock.now >= 42001) 10 else 0, r.windows)
            assertTrue(r.log, "direct short gap#2" in r.log)
        }
    }

    @Test fun independentLimits() {
        val r = RunTimeline().record(pair, true, readyAt = 43500)
        assertEquals(r.log, 9600L, r.silence)
        assertEquals(4, r.windows)
        r.gap(1)
    }

    @Test fun heldFlicker() {
        val r = RunTimeline().record(listOf(30000L..30779L), mode = { if (it in 30000..33000) 0 else 2 })
        assertEquals(r.log, 700L * 48, r.silence)
        r.gap(1)
    }

    @Test fun refusedCompositeMarkerAndClock() {
        val r = RunTimeline().record(listOf(30000L..30579L, 35000L..35579L, 40000L..40679L), true,
            mode = { if (it in 30000..31500) 7 else 2 })
        assertEquals(r.log, 0, r.track.gapWindows(0, 299))
        assertEquals(5, r.track.gapWindows(299, 311))
        assertEquals(1100L * 48, r.silence)
        assertEquals(0, r.h.driver!!.untrustedChunks)
        r.gap(2)
    }

    @Test fun pausedAndPreconnect() {
        val hole = listOf(30000L..31979L)
        val refused = RunTimeline().record(hole, mode = { if (it < 30000) 2 else 7 })
        assertEquals(refused.log, 0L, refused.silence)
        refused.gap(2)
        val down = RunTimeline().record(hole, mode = { if (it < 30000) 2 else 0 }, managed = { false })
        assertEquals(down.log, CallOutcome.Verified, down.outcome())
        val never = RunTimeline().record(hole, mode = { 0 })
        never.gap(2)
        val before = RunTimeline().record(hole, mode = { if (it < 33000) 0 else 2 })
        assertEquals(before.log, CallOutcome.Verified, before.outcome())
    }

    @Test fun ringingAndCrossing() {
        for (managed in listOf(true, false, null)) {
            val r = RunTimeline().record(listOf(30000L..35979L), mode = { if (it in 30000..35999) 1 else 2 },
                managed = { managed }, stallWatch = 30500L..35999L)
            assertEquals(r.log, 0L, r.silence)
            if (managed == false) {
                assertTrue(r.log, "new-call=yes" in r.log)
                assertEquals(0, r.windows)
            } else {
                assertTrue(r.log, "new-call=unknown" in r.log)
                r.gap(6)
            }
        }
    }

    @Test fun revokedAfterReturn() {
        val r = RunTimeline().record(listOf(30000L..34979L), mode = { if (it in 30000..35999) 0 else 2 },
            managed = { null })
        assertEquals(r.log, 0L, r.silence)
        r.gap(5)
    }

    @Test fun deadCrossing() {
        val r = RunTimeline().record(listOf(30000L..35999L), code = -6, reopen = true,
            mode = { if (it in 30000..35499) 0 else 2 }, managed = { null })
        assertTrue(r.log, "new-call=unknown" in r.log)
        assertTrue(r.log, r.windows >= 55 && r.silence < 48000L)
    }

    @Test fun keptThenReleased() {
        val r = RunTimeline().record(listOf(30000L..39999L), reopen = true,
            mode = { if (it in 30000..35999) 0 else 2 }, managed = { it >= 36000 })
        assertTrue(r.log, "new-call=yes" in r.log)
        assertEquals(1, r.h.openCalls)
        assertTrue(r.log, r.silence < 48000L)
    }

    @Test fun keptCadence() {
        val h = LoopHarness(61000, Script.diesAt(1000), modeAt = { 3 })
        h.run()
        assertTrue("reads=${h.first.deadReads}", h.first.deadReads in 130..136)
    }

    @Test fun firstLatency() {
        for (mode in listOf(2, 0)) {
            val r = RunTimeline().record(listOf(0L..199L), mode = { mode })
            assertEquals(r.log, 0, r.windows)
            assertEquals(CallOutcome.Verified, r.outcome())
        }
    }
}
