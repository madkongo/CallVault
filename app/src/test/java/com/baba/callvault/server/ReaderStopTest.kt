/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.UnverifiedReason
import com.baba.callvault.services.recording.verdict.CallFacts
import com.baba.callvault.services.recording.verdict.CallVerdict
import com.baba.callvault.services.recording.verdict.CaptureLevelTrack
import com.baba.callvault.services.recording.verdict.CapturePath
import com.baba.callvault.services.recording.verdict.Connection
import com.baba.callvault.services.recording.verdict.FinishState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderStopTest {
    @Test fun releaseBeforeSettle() {
        val queue = DirectCaptureConfig.newQueue(2)
        val failure = AtomicReference("")
        val finished = AtomicBoolean()
        val events = mutableListOf<String>()
        ReaderStop.settle(queue, finished, failure, joinAlive = { ms ->
            events.add("join $ms")
            assertFalse(queue.isClosed)
            assertFalse(finished.get())
            if (ms == 1000L) queue.addSplice(4800)
            ms == 2000L
        }, release = { events.add("release") }, report = { error(it) })
        assertEquals(listOf("join 2000", "release", "join 1000"), events)
        assertEquals(4800L, queue.take(0)!!.splice)
        assertTrue(queue.isClosed && finished.get())
        assertEquals("", failure.get())
    }

    @Test fun stuckReader() {
        for (encodeFirst in listOf(false, true)) {
            val encode = CaptureFaultLines.threadFailed("direct encode", "codec")
            val failure = AtomicReference(if (encodeFirst) encode else "")
            val reports = mutableListOf<String>()
            lateinit var h: LoopHarness
            val driver = CompositeDriver(CallComposite(48000, 0, { h.clock.now }, null, delayMs = 0L), 48000) {
                h.clock.now * 1_000_000L
            }
            h = LoopHarness(20000, { now ->
                when {
                    now in 10000L..10279L || now in 10500L..10779L -> 0
                    now < 10900L -> 3840
                    else -> {
                        h.stopRequested = true
                        ReaderStop.settle(h.queue, AtomicBoolean(), failure, joinAlive = { ms ->
                            h.clock.now += ms
                            true
                        }, release = {
                            h.slot.take()?.let { it.port.stopAndRelease(); CaptureAudit.released(it.auditId) }
                        }, report = { reports.add(it) })
                        h.queue.encoderTailSplice()
                        h.clock.now += 1000L
                        -6
                    }
                }
            }, driver = driver)
            h.first.emptyReadMs = 0
            h.watchReady = { it < 10000 }
            h.capture()
            assertEquals(1, h.first.releases)
            val line = failure.get()
            if (encodeFirst) {
                assertEquals(encode, line)
                assertTrue(reports.isEmpty())
            } else {
                assertTrue(line, line.contains("still reading at stop after 3000 ms"))
                assertEquals(listOf(line), reports)
            }
            val track = CaptureLevelTrack.Builder(2)
            repeat(100) { track.add(intArrayOf(5000, 5000)) }
            val facts = CallFacts(path = CapturePath.DIRECT, finish = FinishState.FINALISED, sizeBytes = 100000L,
                track = track.build(), connection = Connection.Yes(0L), captureThreadDied = CaptureFaultLines.threadDiedIn(line))
            assertEquals(CallOutcome.Unverified(UnverifiedReason.CAPTURE_FAULT), CallVerdict.judge(facts))
            val late = h.queue.refusedLine().orEmpty()
            assertTrue(late, late.startsWith("direct capture stop: refused chunks=") && "chunks=0 " !in late)
            assertTrue(late, "splicesMs=400 after close" in late)
        }
    }
}
