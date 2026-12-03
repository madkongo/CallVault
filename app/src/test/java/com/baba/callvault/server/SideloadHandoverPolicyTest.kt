/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.SideloadHandoverPolicy.Decision
import com.baba.callvault.server.SideloadHandoverPolicy.Inputs
import com.baba.callvault.server.SideloadHandoverPolicy.Tries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SideloadHandoverPolicyTest {

    private val ok = Inputs(
        standaloneMode = true, recordingStopped = false, recorderHeld = false, handleAlive = true,
        installedApk = "/data/app/x-2/base.apk", handleApk = "/data/app/x-1/base.apk", phase = CallPhase.Phase.NONE,
        inFlight = false, launcherLive = false, tries = Tries.none(10, 5L, 1), nowElapsed = 1_000_000L,
    )

    private fun decide(i: Inputs, busy: Boolean? = false) = SideloadHandoverPolicy.decide(i) { busy }

    @Test fun `all clear runs`() = assertEquals(Decision.RUN, decide(ok))

    @Test fun `each row in order`() {
        assertEquals(Decision.NOT_THIS_MODE, decide(ok.copy(standaloneMode = false)))
        assertEquals(Decision.NOT_THIS_MODE, decide(ok.copy(recordingStopped = true)))
        assertEquals(Decision.NOT_NEEDED, decide(ok.copy(recorderHeld = true)))
        assertEquals(Decision.GONE, decide(ok.copy(handleAlive = false)))
        assertEquals(Decision.NOT_STALE, decide(ok.copy(handleApk = ok.installedApk)))
        assertEquals(Decision.NOT_STALE, decide(ok.copy(installedApk = null)))
        assertEquals(Decision.NOT_STALE, decide(ok.copy(handleApk = "")))
        assertEquals(Decision.ANSWERED, decide(ok.copy(phase = CallPhase.Phase.ANSWERED)))
        assertEquals(Decision.IN_FLIGHT, decide(ok.copy(inFlight = true)))
        assertEquals(Decision.LAUNCHER_LIVE, decide(ok.copy(launcherLive = true)))
        assertEquals(Decision.GAVE_UP, decide(ok.copy(tries = ok.tries.copy(count = 3, lastFailElapsed = 1L))))
        assertEquals(Decision.BACKING_OFF, decide(ok.copy(tries = ok.tries.copy(count = 1, lastFailElapsed = ok.nowElapsed - 30_000L))))
        assertEquals(Decision.STALE_BUSY, decide(ok, busy = true))
    }

    @Test fun `a ringing phone still runs, only ANSWERED stops it`() = assertEquals(Decision.RUN, decide(ok.copy(phase = CallPhase.Phase.RINGING)))

    @Test fun `no answer from the stale daemon is busy, never free`() = assertEquals(Decision.STALE_BUSY, decide(ok, busy = null))

    @Test fun `the binder read runs last and only when every local row passed`() {
        var asked = 0
        for (blocked in listOf(ok.copy(standaloneMode = false), ok.copy(phase = CallPhase.Phase.ANSWERED), ok.copy(inFlight = true), ok.copy(launcherLive = true))) {
            SideloadHandoverPolicy.decide(blocked) { asked++; false }
        }
        assertEquals(0, asked)
        SideloadHandoverPolicy.decide(ok) { asked++; false }
        assertEquals(1, asked)
    }

    @Test fun `answered outranks a launcher that is live and a give-up`() {
        assertEquals(Decision.ANSWERED, decide(ok.copy(phase = CallPhase.Phase.ANSWERED, launcherLive = true, tries = ok.tries.copy(count = 3))))
    }

    @Test fun `the gap after a counted failure ends at 60 s`() {
        val t = ok.tries.copy(count = 1, lastFailElapsed = 0L)
        assertEquals(Decision.BACKING_OFF, decide(ok.copy(tries = t, nowElapsed = 59_999L)))
        assertEquals(Decision.RUN, decide(ok.copy(tries = t, nowElapsed = 60_000L)))
    }

    // ---- persisted counters across a simulated app restart and a new boot ----
    @Test fun `counters survive an app restart for the same stale daemon`() {
        val after2 = Tries.none(10, 5L, 1).failed(100L).failed(200_000L)
        assertEquals(2, after2.forDaemon(10, 5L, 1).count)
        assertEquals(3, after2.forDaemon(10, 5L, 1).failed(400_000L).count)
    }

    @Test fun `a different stale daemon or a new boot starts again at zero`() {
        val t = Tries.none(10, 5L, 1).failed(100L).failed(200_000L).failed(400_000L)
        assertEquals(0, t.forDaemon(11, 5L, 1).count)
        assertEquals(0, t.forDaemon(10, 6L, 1).count)
        assertEquals(0, t.forDaemon(10, 5L, 2).count)
        assertTrue(t.count >= SideloadHandoverPolicy.MAX_COUNTED_TRIES)
        assertFalse(t.forDaemon(10, 5L, 2).count >= SideloadHandoverPolicy.MAX_COUNTED_TRIES)
    }
}
