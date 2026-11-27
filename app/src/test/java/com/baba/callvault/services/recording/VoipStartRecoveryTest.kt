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
}
