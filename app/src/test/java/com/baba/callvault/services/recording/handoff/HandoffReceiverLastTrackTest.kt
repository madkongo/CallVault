/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import android.os.IBinder
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps item 104 through the real HandoffReceiver state (not a fake): the last invalidated track is taken under the
 * state lock and only for the session that owns it, so a call that began meanwhile keeps its own capture.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoffReceiverLastTrackTest {
    @After fun reset() {
        HandoffReceiver.setHeldForTest(null, 0, false)
        HandoffReceiver.setOnEventForTest(null)
    }

    @Test
    fun the_current_sessions_track_is_taken_and_nothing_is_left_for_the_later_release() {
        val binder = mockk<IBinder>(relaxed = true)
        HandoffReceiver.setHeldForTest(binder, sinceMs = 1_000, live = true)
        val taken = HandoffReceiver.takeLeftoverTrack(HandoffReceiver.currentSession)
        assertNotNull(taken)
        assertSame(binder, taken!!.track)
        assertNull("the refs are ours now", HandoffReceiver.releaseLeftover(callActive = false).note)
    }

    @Test
    fun a_stale_session_leaves_the_refs_of_the_newer_call_alone() {
        val binder = mockk<IBinder>(relaxed = true)
        HandoffReceiver.setHeldForTest(binder, sinceMs = 1_000, live = true)
        val old = HandoffReceiver.currentSession
        HandoffReceiver.bumpSessionForTest() // a new call began while the old drain was settling
        assertNull(HandoffReceiver.takeLeftoverTrack(old))
        assertNotNull("the new call still holds its capture", HandoffReceiver.releaseLeftover(callActive = false).note)
    }

    @Test
    fun the_release_says_what_it_did_in_the_always_on_timeline() {
        val said = mutableListOf<String>()
        HandoffReceiver.setOnEventForTest { said += it.render() }
        HandoffReceiver.setHeldForTest(mockk<IBinder>(relaxed = true), sinceMs = 1_000, live = true)
        HandoffReceiver.releaseLeftoverTrack(HandoffReceiver.takeLeftoverTrack(HandoffReceiver.currentSession))
        assertTrue(said.toString(), said.any { it.startsWith("last invalidated track:") })
    }
}
