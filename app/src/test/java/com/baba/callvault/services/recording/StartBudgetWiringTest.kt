/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Intent
import com.baba.callvault.server.CallStartSerials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * W3-G06 §2.2 through the real service: a STOP bumps the count a later START cannot reset (the old flag was reset by every START),
 * and the service's own counters are the ones its start budget reads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StartBudgetWiringTest {

    private fun serialsOf(service: RecordingForegroundService): CallStartSerials =
        RecordingForegroundService::class.java.getDeclaredField("serials").apply { isAccessible = true }.get(service) as CallStartSerials

    @Test
    fun `a STOP command bumps the service's stop count`() {
        val controller = Robolectric.buildService(RecordingForegroundService::class.java).create()
        val service = controller.get()
        val before = serialsOf(service).stopCount
        service.onStartCommand(Intent(RecordingForegroundService.ACTION_STOP_RECORDING), 0, 1)
        assertEquals(before + 1, serialsOf(service).stopCount)
    }

    @Test
    fun `a budget taken before a STOP ends, whatever comes after`() {
        val controller = Robolectric.buildService(RecordingForegroundService::class.java).create()
        val service = controller.get()
        val budget = serialsOf(service).onAcceptedStart(0)
        service.onStartCommand(Intent(RecordingForegroundService.ACTION_STOP_RECORDING), 0, 1)
        assertTrue(budget.ended())
    }
}
