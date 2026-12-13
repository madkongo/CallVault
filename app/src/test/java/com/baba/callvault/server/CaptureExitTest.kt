/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.data.health.CallOutcome
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureExitTest {
    private val hole = listOf(30000L..31979L)

    @Test fun joinedExits() {
        val five = List(5) { 40000L + it * 500..40279L + it * 500 }
        val pair = five.take(2)
        val cap = RunTimeline().record(five, true, 46000, stop = 42500, sequence = true)
        val stop = RunTimeline().record(pair, true, 46000, stop = 40900, sequence = true)
        val death = RunTimeline().record(pair, true, 46000, stop = 41700, death = 40900,
            mode = { if (it >= 40900) 0 else 2 }, managed = { false }, sequence = true) { at ->
            // The decision sample lands on the fifth negative read, after poll and before handleDeath.
            if (at == 40980L) h.watchReady = { true }
        }
        assertEquals(death.log, 1, death.h.first.releases)
        assertTrue(death.log, "direct death" in death.log)
        for (r in listOf(cap, stop, death)) {
            assertEquals(r.log, r.h.first.goodReads * 960L, r.frames)
            assertEquals(r.log, if (r === cap) 10 else 0, r.windows)
            // Three keyed lines fit. The two remaining short gaps go into the incident count.
            val keyed = r.log.split("direct short gap#").size - 1
            assertEquals(r.log, if (r === cap) 5 else 2, keyed + r.h.gapStats!!.incidentsNotKeyed)
        }
        val limits = RunTimeline().record(pair, true, 43500, sequence = true)
        assertEquals(limits.log, 9600L, limits.silence)
        assertEquals(limits.log, 4, limits.windows)
        assertTrue(limits.log, "late" in limits.log && "filledMs=200" in limits.log)
    }

    @Test fun firstSlotsAfterStalls() {
        val placed = mutableListOf<Long>()
        // This is the last audible slot in the real mixer's input, before its one-second output delay.
        val last = CallComposite::class.java.getDeclaredField("lastVcFarSoundMs").apply { isAccessible = true }
        val r = RunTimeline().record(listOf(30000L..30579L, 35000L..35579L), true,
            mode = { if (it in 30000..31500) 7 else 2 }) { now ->
            if (now == 30600L || now == 35600L) placed.add(last.getLong(mixer))
        }
        assertEquals(r.log, 500L * 48, r.silence)
        assertEquals(0, r.h.driver!!.untrustedChunks)
        assertEquals(2, placed.size)
        for ((slot, start) in placed.zip(listOf(30580L, 35580L))) {
            assertTrue("slot=$slot start=$start", kotlin.math.abs(slot - start) * 1000 <= 21300)
        }
    }

    @Test fun missingSpanMatrix() {
        val open = RunTimeline().record(hole)
        val held = RunTimeline().record(hole, mode = { if (it in 30000..33000) 0 else 2 })
        for (r in listOf(open, held)) {
            assertEquals(r.log, 1900L * 48, r.silence)
            r.gap(2)
        }
        val refused = RunTimeline().record(hole, mode = { if (it < 30000) 2 else 3 })
        assertTrue(refused.log, "managed=true" in refused.log && "mode-refused(mode=3)" in refused.log)
        assertEquals(0, refused.h.openCalls)
        val unknown = RunTimeline().record(hole, mode = { if (it in 30000..32500) 0 else 2 }, managed = { null })
        val never = RunTimeline().record(hole, mode = { 0 })
        for (r in listOf(refused, unknown, never)) {
            assertEquals(r.log, 0L, r.silence)
            // A resumed marker can straddle a second window edge. Count the missing frames independently.
            assertEquals(r.log, 1900L, ReadFaultFacts.of(r.h.readFaultLines.single()).lostMs)
            assertEquals(r.log, 19L, r.track.windows.toLong() - r.frames / 4800)
            assertTrue(r.log, r.windows in 19..20)
            r.gap(2)
        }
        for (evidence in listOf(false, null)) {
            val clipped = RunTimeline().record(hole, readyAt = 30960, mode = { if (it < 31000) 2 else 0 },
                managed = { evidence }) { at ->
                if (at == 31240L) h.watch.ask(AskKind.DECISION, at, at, at)
            }
            assertTrue(clipped.log, clipped.windows in 9..10)
            clipped.gap(1)
        }
        val ended = RunTimeline().record(hole, mode = { if (it < 20000) 2 else 0 }, managed = { false }) {
            if (it == 20000L) h.watch.demand(true)
        }
        val down = RunTimeline().record(hole, mode = { if (it < 30000) 2 else 0 }, managed = { false })
        val before = RunTimeline().record(hole, mode = { if (it < 32000) 0 else 2 })
        for (r in listOf(ended, down, before)) {
            assertEquals(r.log, 0, r.windows)
            assertEquals(CallOutcome.Verified, r.outcome())
        }
    }

    @Test fun encoderAbandons() {
        fun run(abandon: Boolean): RunTimeline {
            val passed = CountDownLatch(1)
            return RunTimeline().record(hole, readyAt = 36000) { at ->
                if (abandon && at == 32000L) {
                    onInput = { if (it > 30000L * 48) passed.countDown() }
                    startStoppingEncoder()
                    assertTrue("encoder did not pass ticket", passed.await(5, TimeUnit.SECONDS))
                }
            }
        }
        val late = run(false)
        val abandoned = run(true)
        assertTrue(abandoned.log, "late-encoder" in abandoned.log)
        assertEquals(late.log, 19, late.windows)
        assertEquals(abandoned.log, late.windows, abandoned.windows)
        assertEquals(late.frames, abandoned.frames)
        abandoned.gap(2)
    }

    @Test fun ringDuringHold() {
        for (hold in listOf(0L, 3000L)) {
            val length = if (hold == 0L) 5000L else 6000L
            for (managed in listOf(true, false)) {
                if (!managed && hold > 0) continue
                val end = 30000L + length
                val r = RunTimeline().record(listOf(30000L..end - 21), mode = {
                    when (it) {
                        in 30000L until 30000L + hold -> 0
                        in 30000L until end -> 1
                        else -> 2
                    }
                }, managed = { managed }, stallWatch = (30500L + hold) until end)
                assertEquals(r.log, 0L, r.silence)
                if (managed) {
                    assertTrue(r.log, "new-call=unknown" in r.log)
                    r.gap((length / 1000).toInt())
                } else {
                    assertTrue(r.log, "new-call=yes" in r.log)
                    assertEquals(CallOutcome.Verified, r.outcome())
                }
            }
        }
    }
}
