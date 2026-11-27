/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.LateStartCheck.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G03 design §5.1 (#249, M8), moved into G03-A round 2 (A1-1): a start whose call-voice track predates the policy's arm
 * would capture the near side only, so it is refused. TOO_LATE only on proof of staleness; every unknown starts.
 */
class LateStartCheckTest {

    @Test fun `every row of the design table`() {
        assertEquals(Verdict.OK, LateStartCheck.verdict(snapshot = null, live = setOf(7)))          // snapshot unreadable
        assertEquals(Verdict.OK, LateStartCheck.verdict(snapshot = setOf(7), live = emptySet()))     // no live player (Telegram)
        assertEquals(Verdict.OK, LateStartCheck.verdict(snapshot = setOf(7), live = setOf(7, 9)))    // a player not in the snapshot
        assertEquals(Verdict.TOO_LATE, LateStartCheck.verdict(snapshot = setOf(7, 8), live = setOf(7))) // all predate the arm
        assertEquals(Verdict.OK, LateStartCheck.verdict(snapshot = setOf(7), live = null))           // live read unread
        assertEquals(Verdict.OK, LateStartCheck.verdict(snapshot = emptySet(), live = setOf(3)))     // armed before any player
    }

    @Test fun `the snapshot is taken before the policy registers, so a track made during registration is capturable (M8)`() {
        val players = mutableSetOf(1)
        val arm = LateStartCheck.ArmState()
        assertTrue(arm.arm(readPlayers = { players.toSet() }, register = { players += 2; true }))
        assertEquals(setOf(1), arm.snapshot)
        assertEquals(Verdict.OK, LateStartCheck.verdict(arm.snapshot, live = setOf(2)))
        assertEquals(Verdict.TOO_LATE, LateStartCheck.verdict(arm.snapshot, live = setOf(1)))
    }

    @Test fun `a repeat arm keeps the snapshot, a disarm then arm takes a new one, a refused registration keeps none`() {
        val arm = LateStartCheck.ArmState()
        arm.arm({ setOf(1) }, { true })
        arm.arm({ setOf(1, 2) }, { error("a repeat arm registers nothing") }, alreadyArmed = true)
        assertEquals(setOf(1), arm.snapshot)
        arm.disarmed()
        assertNull(arm.snapshot)
        arm.arm({ setOf(5) }, { true })
        assertEquals(setOf(5), arm.snapshot)
        val refused = LateStartCheck.ArmState()
        assertFalse(refused.arm({ setOf(1) }, { false }))
        assertNull(refused.snapshot)
    }

    @Test fun `an unreadable player list at arm time is a null snapshot, which always starts`() {
        val arm = LateStartCheck.ArmState()
        arm.arm({ null }, { true })
        assertNull(arm.snapshot)
        assertEquals(Verdict.OK, LateStartCheck.verdict(arm.snapshot, setOf(1)))
    }

    @Test fun `A2-1 - an idle call-voice player at arm time, the same id active later, starts`() {
        val atArm = listOf(VcPlayerIds.Player(piid = 7, voiceCall = true, active = false))
        val snapshot = VcPlayerIds.pick(atArm, activeOnly = VcPlayerIds.ARM_SNAPSHOT_ACTIVE_ONLY)
        val live = VcPlayerIds.pick(listOf(VcPlayerIds.Player(7, voiceCall = true, active = true)), activeOnly = true)
        assertEquals(Verdict.OK, LateStartCheck.verdict(snapshot, live))
        // An ACTIVE call-voice track at arm time is still proof of staleness when it is the only one live.
        val activeAtArm = VcPlayerIds.pick(listOf(VcPlayerIds.Player(7, true, true)), VcPlayerIds.ARM_SNAPSHOT_ACTIVE_ONLY)
        assertEquals(Verdict.TOO_LATE, LateStartCheck.verdict(activeAtArm, live))
        assertTrue(VcPlayerIds.pick(listOf(VcPlayerIds.Player(9, voiceCall = false, active = true)), true)!!.isEmpty())
    }
}
