/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import java.io.FileDescriptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review C33 / C135 (fix round 2): the receiver is one object, but a recording is a session. An old drain still inside its
 * rebuild must not take a new call's delivery, report into the new call, or have its stop state reset by the new call.
 */
class HandoffSessionTest {

    private val target = HandoffReceiver.Target(FileDescriptor(), "audio/mp4a-latm", 0, 64_000, true)

    @After
    fun reset() = HandoffReceiver.abort()

    @Test
    fun `a rebuild wait of an old session does not claim the new session's delivery`() {
        HandoffReceiver.begin(target)
        HandoffReceiver.markAwaitingRearmForTest()
        assertTrue("the old session is waiting for its replacement", HandoffReceiver.routesToRearm())

        HandoffReceiver.begin(target) // a new call

        assertFalse("the new call's first delivery is a new capture, not the old session's replacement", HandoffReceiver.routesToRearm())
    }

    @Test
    fun `a new call does not reset the old session's stop state`() {
        HandoffReceiver.begin(target)
        val old = HandoffReceiver.currentSession
        HandoffReceiver.stop(joinMs = 10)
        assertTrue(HandoffReceiver.isStoppingFor(old))

        HandoffReceiver.begin(target)

        assertTrue("the old drain must still see that it was told to stop", HandoffReceiver.isStoppingFor(old))
        assertFalse("and the new call is not stopping", HandoffReceiver.isStopping)
        assertTrue(HandoffReceiver.currentSession != old)
    }

    @Test
    fun `an old session's end cannot report into, or tear down, the new session`() {
        HandoffReceiver.begin(target)
        val old = HandoffReceiver.currentSession
        val told = mutableListOf<String>()
        HandoffReceiver.begin(target, onCaptureEnded = { told += it.render() })

        HandoffReceiver.captureEndedForGood(AudioHandoffNative.DrainExit.STOPPED, HandoffEarlyEnd.Outcome.REBUILD_FAILED, 1, session = old)

        assertTrue(told.toString(), told.isEmpty())
        assertTrue("the new call keeps its target", HandoffReceiver.hasPendingTarget)
    }

    @Test
    fun `the current session's own end still reports`() {
        val told = mutableListOf<String>()
        HandoffReceiver.begin(target, onCaptureEnded = { told += it.render() })
        HandoffReceiver.captureEndedForGood(AudioHandoffNative.DrainExit.UNKNOWN, HandoffEarlyEnd.Outcome.REBUILD_FAILED, 1, session = HandoffReceiver.currentSession)
        assertEquals(1, told.size)
    }

    @Test
    fun `an old drain ending late does not wipe the new call's teardown`() {
        val old: () -> Unit = { }
        val new: () -> Unit = { }
        HandoffReceiver.begin(target)
        HandoffReceiver.setActiveTeardownForTest(old)
        HandoffReceiver.begin(target)
        HandoffReceiver.setActiveTeardownForTest(new)

        HandoffReceiver.clearTeardownIf(old)

        assertTrue("the new call's teardown is still there", HandoffReceiver.hasTeardownForTest())
        HandoffReceiver.clearTeardownIf(new)
        assertFalse(HandoffReceiver.hasTeardownForTest())
    }

    @Test
    fun `a replacement capture that arrives for an earlier recording is stopped and released, not only its ring closed`() {
        val binder = android.os.Binder()
        val calls = mutableListOf<String>()

        HandoffReceiver.discardStaleRearm(binder, closeCblk = { calls += "cblk" }, stopTrack = { calls += "stop:${it === binder}" }, releaseProxy = { calls += "release:${it === binder}" })

        assertEquals(listOf("stop:true", "cblk", "release:true"), calls)
    }
}
