/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** W3-G05 §14.6 / §15.4 (R2-M2): a compare-and-clear, so a probe result for a replaced recorder never clears its successor. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClearIfCurrentTest {

    private fun host(): IRecorderService {
        val binder = mockk<IBinder>(relaxed = true) { every { isBinderAlive } returns true }
        return mockk<IRecorderService>(relaxed = true) { every { asBinder() } returns binder }
    }

    @Before
    fun setUp() {
        RecorderConnection.forceClear(TestDropReason.R)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(TestDropReason.R)
        RecorderConnection.onDeath = null
    }

    @Test
    fun the_held_recorder_is_cleared_and_the_death_hook_runs() {
        val probed = host()
        var deaths = 0
        RecorderConnection.onDeath = { deaths++ }
        RecorderConnection.onBinderReceived(probed)

        val cleared = RecorderConnection.clearIfCurrent(probed, DropReasons.hostDoesNotAnswer())

        assertTrue(cleared)
        assertFalse(RecorderConnection.isConnected)
        assertEquals(1, deaths)
    }

    @Test
    fun a_replaced_recorder_is_not_cleared() {
        val old = host()
        val fresh = host()
        var deaths = 0
        RecorderConnection.onBinderReceived(old)
        RecorderConnection.onBinderReceived(fresh)
        RecorderConnection.onDeath = { deaths++ }

        val cleared = RecorderConnection.clearIfCurrent(old, DropReasons.hostDoesNotAnswer())

        assertFalse(cleared)
        assertSame(fresh, RecorderConnection.service)
        assertTrue(RecorderConnection.isConnected)
        assertEquals(0, deaths)
    }

    @Test
    fun nothing_held_is_not_a_clear() {
        assertFalse(RecorderConnection.clearIfCurrent(host(), DropReasons.hostDoesNotAnswer()))
    }

    @Test
    fun a_cleared_binder_is_remembered_as_the_last_dropped() {
        val probed = host()
        RecorderConnection.onBinderReceived(probed)

        RecorderConnection.clearIfCurrent(probed, DropReasons.hostDoesNotAnswer())

        assertSame(probed.asBinder(), RecorderConnection.lastDroppedBinder)
    }
}
