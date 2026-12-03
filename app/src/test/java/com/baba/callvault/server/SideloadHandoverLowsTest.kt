/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import android.app.Application
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G04-D2 r2: the LOW findings of both reviews that have a behaviour to pin. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SideloadHandoverLowsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After fun reset() { SideloadHandoverWiring.resetForTest(); Thread.interrupted() }

    // Kotlin L1: a wrong-typed value in the prefs file must not kill the hand-over for good.
    @Test fun `corrupt try counters read as a fresh record, never throw`() {
        app.getSharedPreferences("cv_sideload_handover", android.content.Context.MODE_PRIVATE).edit()
            .putString("pid", "not a number").putString("count", "x").commit()
        val tries = HandoverStore.loadTries(app, stalePid = 10, startTicks = 5L, boot = 1)
        assertEquals(SideloadHandoverPolicy.Tries.none(10, 5L, 1), tries)
    }

    // General L4: a mark this very process wrote is a live hand-over, never reported as lost.
    @Test fun `a mark written by this process is not reported as a lost hand-over`() {
        val told = mutableListOf<SideloadHandoverRunner.Event>()
        HandoverStore.writeMark(app, SideloadHandoverRunner.Stage.ASKED, 10, 1)
        SideloadHandoverWiring.reportLeftMark(app) { told += it }
        assertTrue(told.isEmpty())
        HandoverStore.writeMark(app, SideloadHandoverRunner.Stage.NONE, -1, 1)
    }

    // Kotlin L2: a re-delivery of the same binder links to its death once.
    @Test fun `keeping the same binder twice links to its death once`() {
        val binder = mockk<IBinder>(relaxed = true)
        assertTrue(SideloadHandoverWiring.keep(app, binder, "/old/base.apk", 10, 5L, proven = true, onKept = {}))
        assertTrue(SideloadHandoverWiring.keep(app, binder, "/old/base.apk", 10, 5L, proven = true, onKept = {}))
        verify(exactly = 1) { binder.linkToDeath(any(), any()) }
    }

    @Test fun `a different binder is linked, and the replaced one is unlinked`() {
        val first = mockk<IBinder>(relaxed = true)
        val second = mockk<IBinder>(relaxed = true)
        SideloadHandoverWiring.keep(app, first, "/old/base.apk", 10, 5L, proven = true, onKept = {})
        SideloadHandoverWiring.keep(app, second, "/old/base.apk", 11, 6L, proven = true, onKept = {})
        verify(exactly = 1) { second.linkToDeath(any(), any()) }
        verify(exactly = 1) { first.unlinkToDeath(any(), any()) }
    }

    // Kotlin L3: an interrupt ends the wait AND is handed back, never swallowed.
    @Test fun `an interrupted wait ends and restores the interrupt flag`() {
        var now = 0L
        val done = HandoverPoll.waitUntil(10_000L, { false }, { false }, { now }, { throw InterruptedException() })
        assertFalse(done)
        assertTrue("the interrupt flag is restored", Thread.interrupted())
    }

    @Test fun `a wait ends at its deadline, a cancel or a done signal`() {
        var now = 0L
        assertTrue(HandoverPoll.waitUntil(1_000L, { false }, { now >= 300L }, { now }, { now += it }))
        assertFalse(HandoverPoll.waitUntil(1_000L, { false }, { false }, { now }, { now += it }))
        assertFalse(HandoverPoll.waitUntil(1_000L, { true }, { false }, { now }, { now += it }))
    }
}
