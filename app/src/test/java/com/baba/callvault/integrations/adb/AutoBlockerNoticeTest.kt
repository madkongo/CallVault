/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.AutoBlockerSettings
import com.baba.callvault.system.health.SilentFailureNotifier
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The Auto Blocker notification through the real notifier, store and settings intent (BabApps #418). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutoBlockerNoticeTest {
    /** Any one symptom line: the tests are about when the verdict changes, not about the words. */
    private val WHY = SafeLine.of(AdbLines.AB_SYMPTOM_SHIZUKU_GONE)

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val rampart = ComponentName(AutoBlocker.PACKAGE, "com.samsung.android.rampart.ui.MainSettingActivity")

    @Before
    fun setUp() {
        context.getSharedPreferences(AutoBlockerStore.FILE, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("cv_health_alerts", Context.MODE_PRIVATE).edit().clear().commit()
        AutoBlocker.forgetLogStateForTest()
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        context.getSystemService(NotificationManager::class.java).cancelAll()
        AutoBlockerNotice.promptActive = { false }
    }

    @After
    fun tearDown() {
        AutoBlockerFault.set(context, null)
        AutoBlockerFault.setFakePackage(context, false)
    }

    private fun installRampartActivity() {
        val pm = shadowOf(context.packageManager)
        pm.installPackage(PackageInfo().apply { packageName = AutoBlocker.PACKAGE })
        pm.addOrUpdateActivity(ActivityInfo().apply { packageName = rampart.packageName; name = rampart.className; exported = true })
    }

    private fun posted(): Notification? = shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(NOTIF_ID)

    private fun text(n: Notification) = n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    @Test fun `nothing is said on a phone with no sign of Auto Blocker`() {
        assertEquals(AutoBlockerTold.NONE, AutoBlockerNotice.evaluate(context))
        assertNull(posted())
    }

    @Test fun `a confirmed block posts one notification that names it, says how to turn it off and the 30 minutes`() {
        installRampartActivity()
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        assertEquals(AutoBlockerTold.CONFIRMED, AutoBlockerNotice.evaluate(context))
        val n = posted()
        assertNotNull(n)
        val body = text(n!!)
        assertTrue(body, body.contains("Samsung Auto Blocker is on") && body.contains("USB and Wireless debugging"))
        assertTrue(body, body.contains("Security and privacy") && body.contains("30 minutes"))
        assertEquals("one button that opens Auto Blocker", 1, n.actions.size)
        assertEquals("Open Auto Blocker", n.actions[0].title.toString())
    }

    @Test fun `the tap and the button open Samsung's Auto Blocker screen`() {
        installRampartActivity()
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        AutoBlockerNotice.evaluate(context)
        val n = posted()!!
        val tap = shadowOf(n.contentIntent).savedIntent
        val button = shadowOf(n.actions[0].actionIntent).savedIntent
        assertEquals(rampart, tap.component)
        assertEquals(rampart, button.component)
    }

    @Test fun `without Samsung's screen the tap opens the Security settings instead`() {
        AutoBlockerFault.set(context, AutoBlockerFault.ON) // the fake says the package is there; the screen is not
        AutoBlockerNotice.evaluate(context)
        assertEquals(Settings.ACTION_SECURITY_SETTINGS, AutoBlockerSettings.intent(context).action)
        assertEquals(Settings.ACTION_SECURITY_SETTINGS, shadowOf(posted()!!.contentIntent).savedIntent.action)
    }

    @Test fun `an inferred block is worded as what CallVault sees, not as a fact`() {
        installRampartActivity()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlocker.noteSymptom(context, WHY)
        assertEquals(AutoBlockerTold.INFERRED, AutoBlockerNotice.evaluate(context))
        assertTrue(text(posted()!!).startsWith("CallVault cannot keep USB and Wireless debugging on,"))
        assertEquals("uncertain title", "Samsung Auto Blocker may be blocking CallVault", posted()!!.extras.getString(Notification.EXTRA_TITLE))
        assertTrue(text(posted()!!).contains("Turn on automatically") && text(posted()!!).contains("Developer options"))
    }

    @Test fun `the Wi-Fi prompt notice wins over a guess, and nothing stands down on the guess`() {
        installRampartActivity()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlocker.noteSymptom(context, WHY)
        AutoBlockerNotice.promptActive = { true }
        assertEquals(AutoBlockerTold.NONE, AutoBlockerNotice.evaluate(context))
        assertNull(posted())
        assertFalse(AutoBlocker.isBlocking(context))
        assertTrue(com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty().contains("Wi-Fi prompt"))
        val notice = com.baba.callvault.services.recording.ReadinessNoticeText.current(context, ready = false)
        assertTrue("the readiness notice is not Auto Blocker's: $notice", notice != com.baba.callvault.services.recording.ReadinessNotice.AUTO_BLOCKER)
    }

    @Test fun `the paired off stands the readiness notice down onto Auto Blocker, worded as a guess`() {
        installRampartActivity()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlocker.noteSwitchEvent(isUsb = true, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true)
        AutoBlocker.noteSwitchEvent(isUsb = false, ownOnWriteRecent = true, thisReadsOff = true, otherReadsOff = true)
        assertEquals(AutoBlockerTold.INFERRED, AutoBlockerNotice.evaluate(context))
        assertEquals(com.baba.callvault.services.recording.ReadinessNotice.AUTO_BLOCKER, com.baba.callvault.services.recording.ReadinessNoticeText.current(context, ready = false))
        assertEquals(com.baba.callvault.R.string.notif_autoblocker_maybe_text, com.baba.callvault.services.recording.ReadinessNoticeText.textNow(context, com.baba.callvault.services.recording.ReadinessNotice.AUTO_BLOCKER))
    }

    @Test fun `the same state is told once, and is not re-posted at every tick`() {
        installRampartActivity()
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        AutoBlockerNotice.evaluate(context)
        context.getSystemService(NotificationManager::class.java).cancelAll() // the user swiped it
        AutoBlockerNotice.evaluate(context)
        assertNull("still the same state: not nagged again", posted())
    }

    @Test fun `a change from inferred to confirmed is a new state and is told`() {
        installRampartActivity()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlocker.noteSymptom(context, WHY)
        AutoBlockerNotice.evaluate(context)
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        assertEquals(AutoBlockerTold.CONFIRMED, AutoBlockerNotice.evaluate(context))
        assertTrue(text(posted()!!).startsWith("Samsung Auto Blocker is on."))
    }

    @Test fun `when it clears the notification goes, and a later block is told again`() {
        installRampartActivity()
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        AutoBlockerNotice.evaluate(context)
        AutoBlockerFault.set(context, AutoBlockerFault.OFF)
        assertEquals(AutoBlockerTold.NONE, AutoBlockerNotice.evaluate(context))
        assertNull(posted())
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        assertEquals(AutoBlockerTold.CONFIRMED, AutoBlockerNotice.evaluate(context))
        assertNotNull(posted())
    }

    @Test fun `an inferred hold that runs out keeps the notice while the recorder is down, and clears when a recorder answers`() {
        installRampartActivity()
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlocker.noteSymptom(context, WHY)
        AutoBlockerNotice.evaluate(context)
        AutoBlocker.applyKeyChange(context) // the symptom is dropped: nothing says either way now
        assertEquals(AutoBlockerVerdict.NO_SIGNAL, AutoBlocker.verdict(context))
        assertEquals(AutoBlockerTold.INFERRED, AutoBlockerNotice.evaluate(context))
        assertNotNull("still up: the recorder is still down", posted())
        RecorderConnection.onBinderReceived(io.mockk.mockk<com.baba.callvault.server.IRecorderService>(relaxed = true).also {
            io.mockk.every { it.asBinder().isBinderAlive } returns true
        })
        assertEquals(AutoBlockerTold.NONE, AutoBlockerNotice.evaluate(context))
        assertNull(posted())
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
    }

    @Test fun `a post that could not be shown is not marked as told`() {
        installRampartActivity()
        shadowOf(context as android.app.Application).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        AutoBlockerNotice.evaluate(context)
        shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        AutoBlockerNotice.evaluate(context)
        assertNotNull("told once it could be shown", posted())
    }

    @Test fun `the notification id is its own and listed with the others`() {
        assertTrue(SilentFailureNotifier.ALL_IDS.contains(NOTIF_ID))
        assertEquals(SilentFailureNotifier.ALL_IDS.size, SilentFailureNotifier.ALL_IDS.toSet().size)
        assertFalse(listOf(4738, 4739, 4720).contains(NOTIF_ID))
    }

    @Test fun `what the notice says is kept in the always-on log`() {
        installRampartActivity()
        AutoBlockerFault.set(context, AutoBlockerFault.ON)
        AutoBlockerNotice.evaluate(context)
        assertTrue(UsbDebuggingEvents.readForReport(context).orEmpty().contains("Auto Blocker notice shown"))
    }

    private companion object { const val NOTIF_ID = 4740 }

    // --- G04-B: prevention, told BEFORE the block lands (design W1-G04 §2.3) ---

    @Test fun `armed while the recorder lives posts 4740 first, naming Turn on automatically, with the button to Auto Blocker`() {
        installRampartActivity()
        android.provider.Settings.Global.putInt(context.contentResolver, "boot_count", 3)
        val recorder = io.mockk.mockk<com.baba.callvault.server.IRecorderService>(relaxed = true)
        io.mockk.every { recorder.asBinder().isBinderAlive } returns true
        com.baba.callvault.server.RecorderConnection.onBinderReceived(recorder)
        AutoBlockerFault.set(context, AutoBlockerFault.UNREADABLE)
        AutoBlockerFault.setShell(context, blocked = 0, auto = 1, main = 1)
        try {
            AutoBlocker.recordShellRead(context, force = true)
            assertEquals(AutoBlockerTold.ARMED, AutoBlockerNotice.evaluate(context))
            val n = posted()
            assertNotNull("told while the recorder still lives, before any block", n)
            val body = text(n!!)
            assertTrue(body, body.contains("\"Turn on automatically\"") && body.contains("30 minutes") && body.contains("Calls still record now"))
            assertEquals("Open Auto Blocker", n.actions[0].title.toString())
            assertFalse("nothing stands down on the warning", AutoBlocker.isBlocking(context))
        } finally {
            AutoBlockerFault.setShell(context, null, null, null)
            com.baba.callvault.server.RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        }
    }
}
