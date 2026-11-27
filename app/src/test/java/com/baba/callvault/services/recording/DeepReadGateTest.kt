/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallAppIdentity.UidApp
import com.baba.callvault.services.recording.CallCandidatesAnswer.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G03-A r2 (A1-2, Q14): at most one dump per 10 s per call; a reused mode keeps R2 a real confirmation; none = no skip. */
class DeepReadGateTest {

    private var clock = 0L
    private val gate = DeepReadGate { clock }
    private val teams = 10395
    private val excluded = setOf("com.microsoft.teams")
    private fun decide(p: CallCandidatesAnswer.Parsed) =
        CallAppIdentity.decide(p, { if (it == teams) UidApp.Pkg("com.microsoft.teams") else UidApp.Unknown }, excluded)

    private val deep = CallCandidatesAnswer.parse("v1;cap=$teams:VC:false;play=$teams;mode=$teams;tel=empty;filtered=0;ms=40")
    private val shallow = CallCandidatesAnswer.parse("v1;cap=$teams:VC:false;play=$teams;mode=not-read;tel=not-read;filtered=0;ms=2")

    @Test fun `the first read is deep, the next within 10 s is not`() {
        assertTrue(gate.mayReadDeep())
        gate.remember(deep)
        clock += 1_000
        assertFalse(gate.mayReadDeep())
        clock += 9_001
        assertTrue(gate.mayReadDeep())
    }

    @Test fun `R2 one second after R1 reuses R1's mode and stays a skip candidate`() {
        gate.remember(deep)
        clock += 1_000
        val merged = gate.merge(shallow)
        assertEquals(State.READ, merged.modeState)
        assertEquals(teams, merged.modeUid)
        assertEquals(State.EMPTY, merged.telState)
        assertEquals("com.microsoft.teams", decide(merged).skipCandidate)
    }

    @Test fun `no deep result yet, or one older than 10 s, is NOT_READ and never a skip`() {
        val none = gate.merge(shallow)
        assertEquals(State.NOT_READ, none.modeState)
        assertNull(decide(none).skipCandidate)
        gate.remember(deep)
        clock += 10_001
        val old = gate.merge(shallow)
        assertEquals(State.NOT_READ, old.modeState)
        assertNull(decide(old).skipCandidate)
    }

    @Test fun `a deep read whose mode was not read is not remembered as a mode`() {
        gate.remember(CallCandidatesAnswer.parse("v1;cap=$teams:VC:false;play=$teams;mode=unread;tel=unread;filtered=0;ms=300"))
        clock += 500
        assertEquals(State.UNREAD, gate.merge(shallow).modeState)
    }
}
