/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import android.os.IBinder
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffReceiverLeftoverTest {
    @After fun reset() { HandoffReceiver.setHeldForTest(null, 0, false) }

    @Test
    fun a_leftover_proxy_of_a_finished_session_is_released_and_named() {
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = false)
        val said = HandoffReceiver.releaseLeftover(callActive = false, nowMs = 96_000)
        assertTrue(said!!, said.contains("95 s") && said.contains("released"))
        assertNull("nothing left to release the second time", HandoffReceiver.releaseLeftover(callActive = false))
    }

    @Test
    fun a_live_sessions_proxy_is_not_touched() {
        val binder = mockk<IBinder>(relaxed = true)
        HandoffReceiver.setHeldForTest(binder, sinceMs = 1_000, live = true)
        val said = HandoffReceiver.releaseLeftover(callActive = false)
        assertTrue(said!!, said.contains("left alone"))
        assertEquals("still held", true, HandoffReceiver.releaseLeftover(callActive = false)!!.contains("left alone"))
    }

    @Test
    fun a_call_signal_keeps_even_a_finished_looking_leftover() {
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = false)
        assertTrue(HandoffReceiver.releaseLeftover(callActive = true)!!.contains("left alone"))
    }
}
