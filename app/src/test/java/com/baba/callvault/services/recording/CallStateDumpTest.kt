/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.call.AnswerWait
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * BabApps #432 / #416, N2-101: a held call on the OP9 reads `mForegroundCallState=0` and `mBackgroundCallState=2`, so the
 * foreground-only probe called a held call "not held". Both slots are read, and call waiting is not a hold.
 */
class CallStateDumpTest {

    /** One phone's lines as `dumpsys telephony.registry | grep -E 'm(Foreground|Background|Ringing)CallState'` prints them. */
    private fun phone(ringing: Int, fg: Int, bg: Int) = "  mRingingCallState=$ringing\n  mForegroundCallState=$fg\n  mBackgroundCallState=$bg\n"

    @Test
    fun `the OP9 held call, foreground idle and background holding, is held`() {
        assertEquals(true, CallHoldProbe.heldFrom(phone(0, 0, 2)))
    }

    @Test
    fun `after resume, foreground active and background idle, is not held`() {
        assertEquals(false, CallHoldProbe.heldFrom(phone(0, 1, 0)))
    }

    @Test
    fun `call waiting, the user talking on one call while another is held, is not a hold`() {
        assertEquals(false, CallHoldProbe.heldFrom(phone(0, 1, 2)))
    }

    @Test
    fun `a foreground that is itself holding is held`() {
        assertEquals(true, CallHoldProbe.heldFrom(phone(0, 2, 0)))
    }

    @Test
    fun `dual SIM with one idle phone reads the busy phone`() {
        assertEquals(true, CallHoldProbe.heldFrom(phone(0, 0, 0) + phone(0, 0, 2)))
        assertEquals(false, CallHoldProbe.heldFrom(phone(0, 0, 0) + phone(0, 1, 0)))
    }

    @Test
    fun `mismatched counts and unreadable text are unknown, never not-held`() {
        assertNull(CallHoldProbe.heldFrom("  mForegroundCallState=0\n  mBackgroundCallState=2\n  mBackgroundCallState=0\n"))
        assertNull(CallHoldProbe.heldFrom(""))
        assertNull(CallHoldProbe.heldFrom(null))
        assertNull(CallHoldProbe.heldFrom("Can't find service: telephony.registry"))
    }

    @Test
    fun `the lines parse into one state per phone, paired by order of appearance`() {
        assertEquals(
            listOf(CallStateDump.PhoneCallState(fg = 0, bg = 2, ringing = 0), CallStateDump.PhoneCallState(fg = 1, bg = 0, ringing = 0)),
            CallStateDump.parse(phone(0, 0, 2) + phone(0, 1, 0)),
        )
    }

    @Test
    fun `lines in any order within a phone still pair`() {
        assertEquals(
            listOf(CallStateDump.PhoneCallState(fg = 1, bg = 2, ringing = 0)),
            CallStateDump.parse("  mBackgroundCallState=2\n  mForegroundCallState=1\n  mRingingCallState=0\n"),
        )
    }

    @Test
    fun `a phone dump with no ringing line still reads, foreground and background are what matter`() {
        assertEquals(true, CallHoldProbe.heldFrom("  mForegroundCallState=0\n  mBackgroundCallState=2\n"))
    }

    @Test
    fun `answer detection still reads only the foreground slot`() {
        // AnswerWait's regex is anchored on mForegroundCallState, so the wider dump changes nothing about when a start fires.
        assertEquals(AnswerWait.STATE_ACTIVE, AnswerWait.parseState(phone(0, 1, 0)))
        assertEquals(AnswerWait.STATE_IDLE, AnswerWait.parseState(phone(0, 0, 2)))
    }

    @Test
    fun `the call_state dump asks for all three slots`() {
        val command = com.baba.callvault.server.DiagnosticDumps.commandFor("call_state", null)
        val text = command?.joinToString(" ").orEmpty()
        assert(Regex("m\\(Foreground\\|Background\\|Ringing\\)CallState").containsMatchIn(text)) { text }
    }

    @Test
    fun `the raw call-state text is logged as one short line so the next device run gives a verbatim fixture`() {
        assertEquals(
            "1 phone(s): fg=0 bg=2 ringing=0",
            CallHoldProbe.describeRawLine(phone(0, 0, 2)).render(),
        )
        assertEquals("unreadable", CallHoldProbe.describeRawLine(null).render())
        assertEquals("unreadable", CallHoldProbe.describeRawLine("   ").render())
        assertEquals("1000 chars, not in the format the parser reads", CallHoldProbe.describeRawLine("x".repeat(1_000)).render())
    }

    @Test
    fun `a call held on one SIM while the other SIM is active is ambiguous, not held for the active call`() {
        // phone 0: the held call; phone 1: the active one. Which is ours is not in the dump, so it is unknown rather than a guess.
        assertNull(CallHoldProbe.heldFrom(phone(0, 0, 2) + phone(0, 1, 0)))
        assertNull(CallHoldProbe.heldFrom(phone(0, 1, 0) + phone(0, 2, 0)))
    }

    @Test
    fun `call waiting on a single SIM is still plainly not held, and a hold with the other SIM idle is held`() {
        assertEquals(false, CallHoldProbe.heldFrom(phone(0, 1, 2) + phone(0, 0, 0)))
        assertEquals(true, CallHoldProbe.heldFrom(phone(0, 0, 2) + phone(0, 0, 0)))
    }
}
