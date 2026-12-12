/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.battery

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.BatteryAllowListWrite
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * BabApps #421: the whole real path, no fake probes: the real probes -> the live binder (an IRecorderService whose
 * allowBatteryUse is the recorder's own [BatteryAllowListWrite] with the shell replaced by output in the measured real
 * format) -> the real store and log.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BatteryAllowListRealPathTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val commands = mutableListOf<String>()

    private fun recorder(output: (String) -> Pair<Int, String>?): IRecorderService {
        val r = mockk<IRecorderService>(relaxed = true)
        val binder = mockk<android.os.IBinder>(relaxed = true)
        every { binder.isBinderAlive } returns true
        every { r.asBinder() } returns binder
        every { r.allowBatteryUse() } answers {
            BatteryAllowListWrite.run(context.packageName, { null }, { pkg -> commands += "cmd deviceidle whitelist +$pkg"; output(pkg) })
        }
        return r
    }

    @Before
    fun setUp() {
        context.getSharedPreferences("cv_battery_allowlist", Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "usb_debugging_events.txt").delete()
        BatteryAllowList.forgetForTest()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        // Shizuku mode counts as set up without a pairing.
        AppPreferences(context).setPrivilegedMode(com.baba.callvault.data.PrivilegedMode.SHIZUKU)
    }

    @After
    fun tearDown() = RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)

    @Test
    fun `Added is an accepted write and is applied once`() {
        RecorderConnection.onBinderReceived(recorder { 0 to "Added: $it\n" })
        BatteryAllowList.runOnce(context)
        BatteryAllowList.runOnce(context)
        assertEquals(listOf("cmd deviceidle whitelist +com.baba.callvault"), commands.map { it.replace(context.packageName, "com.baba.callvault") }.distinct())
        assertEquals("written once", 1, commands.size)
        assertTrue(BatteryAllowList.load(context).appliedOnce)
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains("applied by the recorder"))
        assertTrue("the shell's own words are in the line: $log", log.contains("recorder said: ok: Added: com.baba.callvault"))
    }

    @Test
    fun `Unknown package is a failure that is said and backed off`() {
        RecorderConnection.onBinderReceived(recorder { 0 to "Unknown package: x\n" })
        BatteryAllowList.runOnce(context)
        BatteryAllowList.runOnce(context)
        assertEquals(1, commands.size)
        val s = BatteryAllowList.load(context)
        assertFalse(s.appliedOnce)
        assertEquals(1, s.tries)
        assertTrue(UsbDebuggingEvents.readForReport(context).orEmpty().contains("NOT applied"))
    }

    @Test
    fun `an older recorder without the call never makes CallVault give up`() {
        val r = recorder { null }
        every { r.allowBatteryUse() } throws AbstractMethodError("allowBatteryUse")
        RecorderConnection.onBinderReceived(r)
        repeat(6) { BatteryAllowList.runOnce(context) }
        assertEquals(0, BatteryAllowList.load(context).tries)
        val nullRecorder = recorder { null }
        every { nullRecorder.allowBatteryUse() } returns null
        RecorderConnection.onBinderReceived(nullRecorder)
        repeat(6) { BatteryAllowList.runOnce(context) }
        assertEquals(0, BatteryAllowList.load(context).tries)
    }
}
