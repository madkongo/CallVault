/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import com.baba.callvault.data.health.CapturedCaptureLevels
import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.server.CaptureSessionIds
import com.baba.callvault.server.SessionKeyedHolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** N2-050: each call takes only its own turns and levels; a discarded call's never reach the next. */
class CapturedSpeakerTurnsSessionTest {

    @Test
    fun a_call_starting_while_the_last_one_saves_does_not_touch_its_turns() {
        val a = CaptureSessionIds.next()
        val b = CaptureSessionIds.next()
        assertNotEquals(a, b)
        CapturedSpeakerTurns.publish(a, "0:A;500:B")
        CapturedSpeakerTurns.publish(b, "0:B")
        assertEquals("0:A;500:B", CapturedSpeakerTurns.take(a))
        assertEquals("0:B", CapturedSpeakerTurns.take(b))
    }

    @Test
    fun a_discarded_calls_turns_are_never_taken_by_the_next_call() {
        val discarded = CaptureSessionIds.next() // a short call the minimum-duration setting threw away: nobody takes its entry
        CapturedSpeakerTurns.publish(discarded, "0:A")
        val next = CaptureSessionIds.next()
        assertEquals("", CapturedSpeakerTurns.take(next))
        CapturedSpeakerTurns.clear(discarded)
    }

    @Test
    fun levels_are_keyed_the_same_way() {
        val a = CaptureSessionIds.next()
        val b = CaptureSessionIds.next()
        val levels = CaptureLevels(channels = 2, millis = 3_000L, peak0 = 900, peak1 = 800)
        CapturedCaptureLevels.publish(a, levels)
        assertNull(CapturedCaptureLevels.take(b))
        assertEquals(levels, CapturedCaptureLevels.take(a))
        assertNull("taken once", CapturedCaptureLevels.take(a))
    }

    @Test
    fun an_entry_older_than_two_minutes_is_dropped() {
        var now = 0L
        val holder = SessionKeyedHolder<String> { now }
        holder.publish(7L, "old")
        now += SessionKeyedHolder.KEEP_MS + 1
        holder.publish(8L, "new")
        assertNull(holder.take(7L))
        assertEquals("new", holder.take(8L))
    }

    @Test
    fun an_entry_inside_two_minutes_is_kept() {
        var now = 0L
        val holder = SessionKeyedHolder<String> { now }
        holder.publish(7L, "a")
        now += SessionKeyedHolder.KEEP_MS - 1
        assertEquals("a", holder.take(7L))
    }
}
