/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.calls

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G11 design note §3.1 (N2-126): [CallHistory.build] became a sorted two-pointer walk, and its output is identical to the old
 * linear scan's. The reference below is the old implementation, copied unchanged; the inputs are random and clustered so that ties
 * (equal gaps on both sides, equal start times, several calls within one window) are common.
 */
class CallHistoryTwoPointerTest {

    private data class Rec(val id: Int, val start: Long?, val phone: Boolean)

    private fun reference(calls: List<PhoneCall>, recordings: List<Rec>): List<CallHistory.Entry> {
        val unmatched = recordings.filter { it.phone && it.start != null }.toMutableList()
        val entries = ArrayList<CallHistory.Entry>(calls.size + recordings.size)
        for (call in calls.sortedByDescending { it.startedAt }) {
            val answered = call.kind == CallKind.INCOMING || call.kind == CallKind.OUTGOING
            val match = if (!answered) null else unmatched
                .map { it to kotlin.math.abs(it.start!! - call.startedAt) }
                .filter { it.second <= PhoneCallMatch.TOLERANCE_MS }
                .minByOrNull { it.second }?.first
            if (match != null) {
                unmatched.remove(match)
                entries += CallHistory.Entry.Recorded(match, match.start!!, call)
            } else {
                entries += CallHistory.Entry.NotRecorded(call)
            }
        }
        val matched = entries.filterIsInstance<CallHistory.Entry.Recorded<*>>().map { it.recording }.toSet()
        recordings.filter { it !in matched }.forEach { rec ->
            entries += CallHistory.Entry.Recorded(rec, rec.start ?: 0L, null)
        }
        return entries.sortedByDescending { it.at }
    }

    @Test
    fun `the two-pointer walk gives the old scan's output on random clustered input`() {
        val random = Random(20261129L)
        repeat(400) { round ->
            val step = if (round % 2 == 0) 30_000L else 120_000L
            val calls = List(random.nextInt(25)) {
                PhoneCall(
                    startedAt = 1_000_000L + random.nextInt(20) * step,
                    durationSeconds = 10,
                    kind = CallKind.entries[random.nextInt(CallKind.entries.size)],
                )
            }
            val recordings = List(random.nextInt(25)) { id ->
                Rec(id, if (random.nextInt(8) == 0) null else 1_000_000L + random.nextInt(20) * step + random.nextInt(3) * 1_000L, random.nextInt(4) != 0)
            }

            val expected = reference(calls, recordings)
            val actual = CallHistory.build(calls, recordings, startOf = { it.start }, isPhoneCall = { it.phone })

            assertEquals("round $round", expected, actual)
        }
    }

    @Test
    fun `a recording matches one call only, the nearer first`() {
        val calls = listOf(PhoneCall(1_000L, 5, CallKind.INCOMING), PhoneCall(2_000L, 5, CallKind.INCOMING))
        val only = Rec(1, 1_900L, true)

        val built = CallHistory.build(calls, listOf(only), startOf = { it.start }, isPhoneCall = { it.phone })

        assertEquals(listOf(CallHistory.Entry.Recorded(only, 1_900L, calls[1]), CallHistory.Entry.NotRecorded(calls[0])), built)
    }

    @Test
    fun `ten thousand calls and recordings build without a quadratic scan`() {
        val calls = List(10_000) { PhoneCall(it * 300_000L, 5, CallKind.INCOMING) }
        val recordings = List(10_000) { Rec(it, it * 300_000L + 1_000L, true) }

        val built = CallHistory.build(calls, recordings, startOf = { it.start }, isPhoneCall = { it.phone })

        assertEquals(10_000, built.size)
        assertEquals(10_000, built.count { it is CallHistory.Entry.Recorded<*> && it.call != null })
    }
}
