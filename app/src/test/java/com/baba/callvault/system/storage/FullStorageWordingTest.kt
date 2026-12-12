/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.system.storage.FullStorageWording.Facts
import com.baba.callvault.system.storage.FullStorageWording.Notice
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G16 §5.2, T7 every row (M8), including the minimum free under CUT with free at stop above it, and `STALL_MS` per bitrate (Q13).
 * The service hunk that snapshots the facts and posts the notice is held for G02-C (brief C1); this is the rule it will call.
 */
class FullStorageWordingTest {

    private val cut = FreeSpacePolicy.CUT_SHORT_BYTES
    private val start = 1_800_000_000_000L
    private val stop = start + 10 * 60_000L
    private fun facts(lastWrite: Long = stop - 1_000L, paused: Boolean = false, minFree: Long? = 500 * 1024 * 1024L, bitRate: Int = 24_000) =
        Facts(start, stop, lastWrite, paused, minFree, bitRate)

    @Test
    fun `no stall and enough space says nothing`() {
        assertEquals(FullStorageWording.Verdict(Notice.NONE), FullStorageWording.decide(facts()))
    }

    @Test
    fun `no stall with the minimum under CUT is today's low-space notice and ran_to_end`() {
        val v = FullStorageWording.decide(facts(minFree = cut - 1))
        assertEquals(Notice.LOW_SPACE, v.notice)
        assertEquals("full-storage wording: ran_to_end=yes", v.line)
    }

    @Test
    fun `an unreadable last write or a pause at stop claims no stall`() {
        assertEquals(FullStorageWording.Verdict(Notice.LOW_SPACE, line = "full-storage wording: last_write=unknown"), FullStorageWording.decide(facts(lastWrite = 0L, minFree = cut - 1)))
        assertEquals(FullStorageWording.Verdict(Notice.NONE, line = "full-storage wording: last_write=unknown"), FullStorageWording.decide(facts(lastWrite = 0L)))
        assertEquals(FullStorageWording.Verdict(Notice.NONE, line = "full-storage wording: last_write=unknown"), FullStorageWording.decide(facts(lastWrite = start + 1_000L, paused = true)))
    }

    @Test
    fun `a last write outside the call (a clock change) claims no stall`() {
        assertEquals(FullStorageWording.Verdict(Notice.LOW_SPACE, line = "full-storage wording: last_write=outside_call"), FullStorageWording.decide(facts(lastWrite = start - 5_000L, minFree = cut - 1)))
        assertEquals(FullStorageWording.Verdict(Notice.NONE, line = "full-storage wording: last_write=outside_call"), FullStorageWording.decide(facts(lastWrite = stop + 5_000L)))
    }

    @Test
    fun `a stall with the minimum under CUT is storage full at mm-ss, even when space came back by the stop`() {
        // The minimum (from the watch) is under CUT; the reading at stop is not part of the facts: M8.
        val v = FullStorageWording.decide(facts(lastWrite = start + 3 * 60_000L + 7_000L, minFree = cut - 1))
        assertEquals(Notice.STORAGE_FULL_AT, v.notice)
        assertEquals(3 * 60_000L + 7_000L, v.atMs)
        assertEquals("03:07", FullStorageWording.clock(v.atMs))
        assertEquals("full-storage wording: stall_low_space", v.line)
    }

    @Test
    fun `a stall with enough space claims no cause`() {
        val v = FullStorageWording.decide(facts(lastWrite = start + 65 * 60_000L / 10, minFree = cut))
        assertEquals(Notice.STOPPED_WRITING_AT, v.notice)
        assertEquals("full-storage wording: stall_without_low_space", v.line)
        assertEquals("a never-read minimum claims no cause either", Notice.STOPPED_WRITING_AT, FullStorageWording.decide(facts(lastWrite = start, minFree = null)).notice)
    }

    @Test
    fun `a gap under STALL_MS is no stall, at the bitrate's own threshold`() {
        // 8 kb/s Opus: 24 s is normal container buffering, not a stall.
        assertEquals(Notice.NONE, FullStorageWording.decide(facts(lastWrite = stop - 20_000L, bitRate = 8_000)).notice)
        assertEquals(Notice.STOPPED_WRITING_AT, FullStorageWording.decide(facts(lastWrite = stop - 25_000L, bitRate = 8_000)).notice)
        assertEquals(Notice.STOPPED_WRITING_AT, FullStorageWording.decide(facts(lastWrite = stop - 11_000L, bitRate = 128_000)).notice)
    }

    @Test
    fun `STALL_MS is max of 10 s and three 8 KB pages, an unknown bitrate taking the 8 kb-s value`() {
        assertEquals(10_000L, FullStorageWording.stallMs(128_000))
        assertEquals(10_000L, FullStorageWording.stallMs(24_000))
        assertEquals(24_576L, FullStorageWording.stallMs(8_000))
        assertEquals(24_576L, FullStorageWording.stallMs(0))
        assertEquals(24_576L, FullStorageWording.stallMs(-1))
    }

    @Test
    fun `mm-ss does not wrap at an hour`() {
        assertEquals("00:00", FullStorageWording.clock(0L))
        assertEquals("75:03", FullStorageWording.clock(75 * 60_000L + 3_000L))
    }
}
