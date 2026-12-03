/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** G03-A r2 (Kotlin M2): a recorder that connects between the missed start and its registration is never lost. */
class VoipStartRecoveryTest {

    private val handed = mutableListOf<VoipStartRecovery.Waiting>()

    @After fun tearDown() {
        VoipStartRecovery.onRecorderReady = null
        VoipStartRecovery.clear(VoipStartRecovery.peekForTest()?.episode ?: 0)
        for (ep in 1..9) VoipStartRecovery.clear(ep)
    }

    @Test fun `the recorder connected in the race window - the registration hands the episode over itself, once`() {
        VoipStartRecovery.onRecorderReady = { handed += it }
        // onDaemonReady ran BEFORE the registration: it found nothing to hand over.
        VoipStartRecovery.recorderConnected()
        VoipStartRecovery.register(episode = 3, manual = false, recorderUp = { true })
        assertEquals(listOf(VoipStartRecovery.Waiting(3, false)), handed)
        assertNull(VoipStartRecovery.peekForTest())
        VoipStartRecovery.recorderConnected()
        assertEquals("handed over exactly once", 1, handed.size)
    }

    @Test fun `still no recorder - it waits for the connection`() {
        VoipStartRecovery.onRecorderReady = { handed += it }
        VoipStartRecovery.register(episode = 3, manual = true, recorderUp = { false })
        assertEquals(0, handed.size)
        VoipStartRecovery.recorderConnected()
        assertEquals(listOf(VoipStartRecovery.Waiting(3, true)), handed)
    }

    // ---- BabApps #500: a recorder that connects late is a LATE start, which needs its far side proven ----

    @Test fun `an episode handed over by a late recorder is marked late, and only that episode`() {
        VoipStartRecovery.onRecorderReady = { handed += it }
        VoipStartRecovery.register(episode = 7, manual = false, recorderUp = { false })
        assertEquals("not late before the recorder connects", false, VoipStartRecovery.isLateStart(7))
        VoipStartRecovery.recorderConnected()
        assertEquals(true, VoipStartRecovery.isLateStart(7))
        assertEquals("another episode is not late", false, VoipStartRecovery.isLateStart(8))
        assertEquals("no episode is never late", false, VoipStartRecovery.isLateStart(null))
        assertEquals("episode 0 means none", false, VoipStartRecovery.isLateStart(0))
    }

    @Test fun `the mark is set before the start is handed over, so the start can read it`() {
        var seenLate: Boolean? = null
        VoipStartRecovery.onRecorderReady = { w -> seenLate = VoipStartRecovery.isLateStart(w.episode) }
        VoipStartRecovery.register(episode = 9, manual = false, recorderUp = { false })
        VoipStartRecovery.recorderConnected()
        assertEquals(true, seenLate)
    }

    @Test fun `the episode's end clears the mark`() {
        VoipStartRecovery.onRecorderReady = { handed += it }
        VoipStartRecovery.register(episode = 5, manual = false, recorderUp = { false })
        VoipStartRecovery.recorderConnected()
        VoipStartRecovery.clear(4)
        assertEquals("a different episode's end leaves it", true, VoipStartRecovery.isLateStart(5))
        VoipStartRecovery.clear(5)
        assertEquals(false, VoipStartRecovery.isLateStart(5))
    }

    @Test fun `a connection with nothing waiting marks nothing`() {
        VoipStartRecovery.onRecorderReady = { handed += it }
        VoipStartRecovery.recorderConnected()
        assertEquals(false, VoipStartRecovery.isLateStart(1))
    }
}
