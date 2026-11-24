/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The probes behind the Auto Blocker verdict, on real Settings and a real PackageManager (Robolectric). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutoBlockerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.getSharedPreferences(AutoBlockerStore.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        AutoBlocker.forgetLogStateForTest()
        RecorderConnection.forceClear("test setup")
        BoundedCall.forgetForTest()
    }

    @After
    fun tearDown() {
        AutoBlockerFault.set(context, null)
        RecorderConnection.forceClear("test teardown")
    }

    private fun installRampart() {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply { packageName = AutoBlocker.PACKAGE })
    }

    private fun events() = UsbDebuggingEvents.readForReport(context).orEmpty()

    @Test fun `a phone with no Auto Blocker says nothing and does not block`() {
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
        assertFalse(AutoBlocker.isBlocking(context))
    }

    @Test fun `the key reading 1 is confirmed through the real Settings read`() {
        Settings.Secure.putInt(context.contentResolver, AutoBlocker.KEY_BLOCKED_ADB, 1)
        assertEquals(AutoBlockerKeyRead.ON, AutoBlocker.readKey(context))
        assertEquals(AutoBlockerVerdict.CONFIRMED, AutoBlocker.verdict(context))
        assertTrue(events().contains("Auto Blocker: ON (the rampart_blocked_adb_cmd key reads 1)"))
    }

    @Test fun `the key reading 0 on a phone with the package is plainly off`() {
        installRampart()
        Settings.Secure.putInt(context.contentResolver, AutoBlocker.KEY_BLOCKED_ADB, 0)
        assertEquals(AutoBlockerVerdict.NOT_BLOCKING, AutoBlocker.verdict(context))
    }

    @Test fun `our own symptom without the package is never called Auto Blocker`() {
        AutoBlocker.noteSymptom(context, "test")
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
    }

    @Test fun `an unreadable key with the package and a symptom is inferred, and a live recorder ends it`() {
        installRampart()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
        AutoBlocker.noteSymptom(context, "adbd stayed stopped")
        assertEquals(AutoBlockerVerdict.INFERRED, AutoBlocker.verdict(context))
        assertTrue(events().contains("Auto Blocker symptom: adbd stayed stopped"))
        AutoBlocker.noteRecorderAlive(context)
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
        assertTrue(events().contains("Auto Blocker symptom cleared"))
    }

    @Test fun `a changed key ends an inferred verdict so the next relaunch may try again`() {
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlocker.noteSymptom(context, "x")
        assertTrue(AutoBlocker.isBlocking(context))
        AutoBlocker.noteKeyChanged(context)
        assertFalse(AutoBlocker.isBlocking(context))
    }

    @Test fun `the debug fake on and off replace only the read`() {
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        assertEquals(AutoBlockerVerdict.CONFIRMED, AutoBlocker.verdict(context))
        AutoBlockerFault.set(context, AutoBlockerFault.OFF)
        assertEquals(AutoBlockerVerdict.NOT_BLOCKING, AutoBlocker.verdict(context))
        AutoBlockerFault.set(context, null)
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
    }

    @Test fun `the report line shows the verdict, the probes and a debug fake`() {
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        val line = AutoBlocker.reportLine(context)
        assertTrue(line, line.contains("ON (the rampart_blocked_adb_cmd key reads 1)"))
        assertTrue(line, line.contains("key=ON") && line.contains("com.samsung.android.rampart present"))
        assertTrue(line, line.contains("DEBUG FAKE 'on'"))
    }

    @Test fun `the shell read while a recorder is alive is kept for the report`() {
        installRampart()
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("setting_rampart_blocked_adb_cmd", any()) } returns "0"
        every { recorder.diagnosticDump("setting_rampart_main_switch", any()) } returns "1"
        every { recorder.diagnosticDump("setting_rampart_auto_enabled", any()) } returns "null"
        RecorderConnection.onBinderReceived(recorder)
        AutoBlocker.recordShellRead(context, force = true)
        val line = AutoBlocker.reportLine(context)
        assertTrue(line, line.contains("blocked_adb_cmd=0 main_switch=1 turn_on_automatically=0"))
        assertTrue(events().contains("Auto Blocker as the shell reads it (recorder alive)"))
    }

    @Test fun `no recorder to ask learns nothing and writes nothing`() {
        installRampart()
        AutoBlocker.recordShellRead(context, force = true)
        assertFalse(AutoBlocker.reportLine(context).contains("last shell read"))
    }
}
