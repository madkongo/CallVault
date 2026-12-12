/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The shareable report carries the Auto Blocker state with debug logging off (BabApps #418). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutoBlockerReportTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() = AutoBlockerFault.set(app, null)

    private fun report(): String {
        AppLogger.setRingEnabled(false)
        return runBlocking { AppLogger.buildShareableReport(app) { com.baba.callvault.system.diagnostics.battery.BatteryUseCollector.Section(emptyList(), null) } }!!.readText()
    }

    @Test
    fun `the report says Auto Blocker is on and what that rests on`() {
        AutoBlockerFault.set(app, AutoBlockerFault.ON)
        val line = report().lines().first { it.startsWith("Samsung Auto Blocker: ") }
        assertTrue(line, line.contains("ON (the rampart_blocked_adb_cmd key reads 1)"))
        assertTrue(line, line.contains("key=ON"))
    }

    @Test
    fun `a phone with no sign of it still has the line, so a missing line never means not asked`() {
        val line = report().lines().first { it.startsWith("Samsung Auto Blocker: ") }
        assertTrue(line, line.contains("no sign of it"))
    }
}
