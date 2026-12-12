/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.system.storage.repair.CutOffRepairRunner.Run
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** The one serial worker serves both queues (design §4a): one repair per run, a waiting raw first, then a 2.5.1 original. */
class RepairWorkerBothQueuesTest {
    private fun both(waiting: Run, originals: Run): Pair<Run, Int> {
        var originalRuns = 0
        val r = runBlocking { CutOffRepairWorker.runBoth({ waiting }, { originalRuns++; originals }) }
        return r to originalRuns
    }

    @Test
    fun `nothing waiting - the original queue gets the run`() {
        assertEquals(Run.MORE to 1, both(Run.DONE, Run.MORE))
        assertEquals(Run.RETRY_LATER to 1, both(Run.DONE, Run.RETRY_LATER))
        assertEquals(Run.DONE to 1, both(Run.DONE, Run.DONE))
    }

    @Test
    fun `a waiting raw took the run - the originals wait for the next one`() {
        assertEquals(Run.MORE to 0, both(Run.MORE, Run.DONE))
        assertEquals(Run.RETRY_LATER to 0, both(Run.RETRY_LATER, Run.MORE))
    }

    @Test
    fun `a call up stops both`() {
        assertEquals(Run.RETRY_CALL to 0, both(Run.RETRY_CALL, Run.MORE))
    }

    private class MemTurns(var n: Int = 0) : RepairTurns { override fun get() = n; override fun set(value: Int) { n = value } }

    @Test
    fun `a stuck waiting raw never starves the originals - after three waiting runs in a row the originals get the next one`() {
        val turns = MemTurns()
        var originalRuns = 0
        val runs = (1..4).map { runBlocking { CutOffRepairWorker.runBoth({ Run.RETRY_LATER }, { originalRuns++; Run.MORE }, turns) } }
        assertEquals(listOf(Run.RETRY_LATER, Run.RETRY_LATER, Run.RETRY_LATER, Run.MORE), runs)
        assertEquals(1, originalRuns)
        assertEquals("the count starts over after the originals' turn", 0, turns.n)
    }

    @Test
    fun `the originals' turn with nothing pending gives the run back to the waiting queue`() {
        val turns = MemTurns(CutOffRepairWorker.FAIR_TURN_AFTER)
        var waitingRuns = 0
        val r = runBlocking { CutOffRepairWorker.runBoth({ waitingRuns++; Run.MORE }, { Run.DONE }, turns) }
        assertEquals(Run.MORE, r)
        assertEquals(1, waitingRuns)
    }

    @Test
    fun `a call up counts nothing`() {
        val turns = MemTurns()
        repeat(5) { runBlocking { CutOffRepairWorker.runBoth({ Run.RETRY_CALL }, { Run.MORE }, turns) } }
        assertEquals(0, turns.n)
    }
}
