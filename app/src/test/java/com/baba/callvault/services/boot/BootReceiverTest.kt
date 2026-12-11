/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Review C57: the boot receiver starts three services, and the system may refuse a start (a background-start limit,
 * or a boot action sent by something other than the system). One refusal must not crash the receiver or skip the other two.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootReceiverTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private class RefusingContext(base: Context) : ContextWrapper(base) {
        val asked = mutableListOf<String>()
        override fun startForegroundService(service: Intent): ComponentName? {
            asked += service.component?.className.orEmpty()
            throw IllegalStateException("startForegroundService() not allowed due to mAllowStartForeground false")
        }
        override fun startService(service: Intent): ComponentName? {
            asked += service.component?.className.orEmpty()
            throw IllegalStateException("not allowed")
        }
    }

    @Test
    fun `a refused service start does not crash the receiver or stop the others being tried`() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        val context = RefusingContext(app)

        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertTrue("the connection service was tried", context.asked.any { it.endsWith("AdbConnectionService") })
        assertTrue("the call monitor was still tried", context.asked.any { it.endsWith("CallMonitorService") })
        assertTrue("the keep-alive was still tried", context.asked.any { it.endsWith("DaemonKeepAliveService") })
    }

    private fun receiverAt(uptimeMs: Long) = BootReceiver().also { it.uptimeMs = { uptimeMs } }

    private fun askedAfter(action: String, uptimeMs: Long): List<String> {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        val context = RefusingContext(app)
        receiverAt(uptimeMs).onReceive(context, Intent(action))
        return context.asked
    }

    @Test
    fun `a real BOOT_COMPLETED runs the boot path whatever the uptime`() {
        // A very slow phone, or a work profile unlocking late: only the system can send this action.
        assertTrue(askedAfter(Intent.ACTION_BOOT_COMPLETED, uptimeMs = 3 * 60 * 60 * 1000L).any { it.endsWith("DaemonKeepAliveService") })
        assertTrue(askedAfter(Intent.ACTION_BOOT_COMPLETED, uptimeMs = 5_000L).any { it.endsWith("DaemonKeepAliveService") })
    }

    private fun setBootCount(n: Int) { android.provider.Settings.Global.putInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, n) }

    @Test
    fun `a BOOT_COMPLETED with the same boot count as the last one opens no new call-monitor window, the other two starts still run`() {
        setBootCount(7)
        assertTrue("the first one of this boot gets its window", askedAfter(Intent.ACTION_BOOT_COMPLETED, 5_000L).any { it.endsWith("CallMonitorService") })
        val again = askedAfter(Intent.ACTION_BOOT_COMPLETED, 3 * 60 * 60 * 1000L) // Android 16 after a force-stop: no reboot
        assertFalse("no second window without a reboot", again.any { it.endsWith("CallMonitorService") })
        assertTrue(again.any { it.endsWith("AdbConnectionService") })
        assertTrue(again.any { it.endsWith("DaemonKeepAliveService") })
        setBootCount(7)
        assertTrue("an unchanged count with a LOW uptime is a real boot whose count did not move: the window stays", askedAfter(Intent.ACTION_BOOT_COMPLETED, 5_000L).any { it.endsWith("CallMonitorService") })
        setBootCount(8)
        assertTrue("a real reboot changes the count and gets its window", askedAfter(Intent.ACTION_BOOT_COMPLETED, 5_000L).any { it.endsWith("CallMonitorService") })
    }

    @Test
    fun `an unreadable or never-stored boot count is not a repeat, so the window opens as before`() {
        assertFalse(RepeatedBootBroadcast.isRepeat(RepeatedBootBroadcast.NONE, 7))
        assertFalse(RepeatedBootBroadcast.isRepeat(7, RepeatedBootBroadcast.NONE))
        assertFalse(RepeatedBootBroadcast.isRepeat(7, 8))
        assertTrue(RepeatedBootBroadcast.isRepeat(7, 7))
    }

    @Test
    fun `QUICKBOOT_POWERON shortly after boot runs the boot path`() {
        assertTrue(askedAfter("android.intent.action.QUICKBOOT_POWERON", uptimeMs = 60_000L).any { it.endsWith("DaemonKeepAliveService") })
    }

    @Test
    fun `QUICKBOOT_POWERON long after boot is ignored`() {
        // Anyone can send it; with the phone up for hours it is not a boot.
        assertTrue(askedAfter("android.intent.action.QUICKBOOT_POWERON", uptimeMs = 3 * 60 * 60 * 1000L).isEmpty())
        assertFalse(BootReceiver.isGenuineBoot("android.intent.action.QUICKBOOT_POWERON", BootReceiver.FAKE_BOOT_UPTIME_LIMIT_MS))
        assertTrue(BootReceiver.isGenuineBoot("android.intent.action.QUICKBOOT_POWERON", BootReceiver.FAKE_BOOT_UPTIME_LIMIT_MS - 1))
    }

    @Test
    fun `QUICKBOOT_POWERON after this boot's BOOT_COMPLETED was handled does nothing`() {
        // L3 (security review 2.5.2): the action is unprotected, so any app can send it in the first 10 minutes. Once the
        // system's own BOOT_COMPLETED has run the boot path, a QUICKBOOT_POWERON (real or spoofed) must start nothing.
        setBootCount(11)
        assertTrue(askedAfter(Intent.ACTION_BOOT_COMPLETED, 30_000L).any { it.endsWith("DaemonKeepAliveService") })
        assertTrue("nothing is started again", askedAfter("android.intent.action.QUICKBOOT_POWERON", 60_000L).isEmpty())
    }

    @Test
    fun `only the first QUICKBOOT_POWERON of a boot runs the boot path, and a new boot gets its own`() {
        setBootCount(12)
        assertTrue(askedAfter("android.intent.action.QUICKBOOT_POWERON", 60_000L).any { it.endsWith("DaemonKeepAliveService") })
        assertTrue("a second one in the same boot is ignored", askedAfter("android.intent.action.QUICKBOOT_POWERON", 90_000L).isEmpty())
        setBootCount(13)
        assertTrue("a new boot is handled", askedAfter("android.intent.action.QUICKBOOT_POWERON", 60_000L).any { it.endsWith("DaemonKeepAliveService") })
    }

    @Test
    fun `other actions are never a boot`() {
        assertFalse(BootReceiver.isGenuineBoot("android.intent.action.MY_PACKAGE_REPLACED", uptimeMs = 1_000L))
    }
}
