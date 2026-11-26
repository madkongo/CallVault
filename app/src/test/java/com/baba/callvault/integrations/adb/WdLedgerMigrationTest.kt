/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G04-A (BabApps #434): an existing user's two old flags (written by the build before this one, into the app's own preferences file)
 * are carried into the ledger, once, without ever turning into "the user wants it off" or into ownership that cannot be proven.
 * Driven through the real [AppPreferences] readers and the real release decision, which is what the rest of the app asks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdLedgerMigrationTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    private fun oldFlags(turnedOffByUser: Boolean, enabledByUs: Boolean) {
        app.getSharedPreferences("callvault_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("wd_turned_off_by_user", turnedOffByUser).putBoolean("wd_enabled_by_us", enabledByUs).commit()
        app.getSharedPreferences("cv_wd_ledger", Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** A process that starts after the update: a ledger that has never read the old flags. */
    private fun freshProcessLedger(): WdLedger {
        WdLedger.forgetForTest()
        return WdLedger.of(app)
    }

    @Test
    fun `a user whose old flag says the user turned it off is asked, never held off for good`() {
        oldFlags(turnedOffByUser = true, enabledByUs = false)
        Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 0)
        val ledger = freshProcessLedger()
        assertEquals(UserWdWish.ASKING, ledger.wish)
        assertTrue("until answered, nothing switches it on", AppPreferences(app).wasWirelessDebuggingTurnedOffByUser())
        assertFalse(ledger.askedForCurrent)
    }

    @Test
    fun `a user whose old flag says we enabled it keeps ownership while it still reads on`() {
        oldFlags(turnedOffByUser = false, enabledByUs = true)
        Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 1)
        val ledger = freshProcessLedger()
        assertEquals(WdActor.OURS, ledger.onOwner)
        assertTrue(AppPreferences(app).wasWirelessDebuggingEnabledByUs())
        assertEquals("ours, so the normal rules may still release it", WirelessDebuggingRelease.SWITCH_OFF, AdbShell.releaseDecision(app, WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD))
    }

    @Test
    fun `a user whose old flag says we enabled it but it reads off now is not given ownership`() {
        oldFlags(turnedOffByUser = false, enabledByUs = true)
        Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 0)
        val ledger = freshProcessLedger()
        assertEquals(WdActor.UNKNOWN, ledger.onOwner)
        assertFalse(AppPreferences(app).wasWirelessDebuggingEnabledByUs())
        assertEquals(WirelessDebuggingRelease.LEAVE_USERS_SWITCH, AdbShell.releaseDecision(app, WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD))
    }

    @Test
    fun `a user with neither flag starts with an empty ledger`() {
        oldFlags(turnedOffByUser = false, enabledByUs = false)
        val ledger = freshProcessLedger()
        assertEquals(UserWdWish.NONE, ledger.wish)
        assertNull(ledger.onOwner)
    }

    @Test
    fun `the migration runs once, a later start does not read the old flags again`() {
        oldFlags(turnedOffByUser = true, enabledByUs = false)
        freshProcessLedger().setWish(UserWdWish.WANTS_ON, "the user answered")
        assertEquals(UserWdWish.WANTS_ON, freshProcessLedger().wish)
    }

    @Test
    fun `the AppPreferences setters write the ledger, and clearing the old name clears a question`() {
        oldFlags(turnedOffByUser = false, enabledByUs = false)
        val prefs = AppPreferences(app)
        prefs.setWirelessDebuggingTurnedOffByUser(true)
        assertEquals(UserWdWish.WANTS_OFF, WdLedger.of(app).wish)
        prefs.setWirelessDebuggingTurnedOffByUser(false)
        assertEquals(UserWdWish.NONE, WdLedger.of(app).wish)
        prefs.setWirelessDebuggingEnabledByUs(true)
        assertEquals(WdActor.OURS, WdLedger.of(app).onOwner)
        prefs.setWirelessDebuggingEnabledByUs(false)
        assertNull(WdLedger.of(app).onOwner)
    }

    @Test
    fun `a wish to have it on is never released by us even when the on is ours`() {
        oldFlags(turnedOffByUser = false, enabledByUs = false)
        WdLedger.of(app).apply { setOnOwner(WdActor.OURS); setWish(UserWdWish.WANTS_ON, "user asked") }
        assertEquals(WirelessDebuggingRelease.LEAVE_USERS_SWITCH, AdbShell.releaseDecision(app, WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD))
    }

    @Test
    fun `an old user-off flag with the switch reading on is a stale flag, nobody is asked`() {
        oldFlags(turnedOffByUser = true, enabledByUs = false)
        Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 1)
        val ledger = freshProcessLedger()
        assertEquals(UserWdWish.NONE, ledger.wish)
        assertFalse(AppPreferences(app).wasWirelessDebuggingTurnedOffByUser())
    }

    @Test
    fun `an old user-off flag with the switch unreadable is asked about`() {
        oldFlags(turnedOffByUser = true, enabledByUs = false)
        AdbSettingsFault.set(app, true) // the app's read is redacted and no recorder can say
        try {
            assertEquals(UserWdWish.ASKING, freshProcessLedger().wish)
        } finally { AdbSettingsFault.set(app, false) }
    }

    @Test
    fun `the ledger is made and migrated off the main looper when the main looper asks first`() {
        oldFlags(turnedOffByUser = false, enabledByUs = false)
        WdLedger.forgetForTest()
        WdLedger.of(app) // the test thread is the main looper in Robolectric
        assertEquals("cv-wd-ledger-init", WdLedger.lastCreatedOnThreadForTest)
    }

    @Test
    fun `the upgrade burst asks once, a migrated question and a real unknown off a minute later are one question`() {
        oldFlags(turnedOffByUser = true, enabledByUs = false)
        Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 0)
        val ledger = freshProcessLedger()
        val original = WdAsking.poster
        WdAsking.poster = { _, _ -> true }
        try { WdAsking.askIfDue(app) } finally { WdAsking.poster = original }
        assertTrue("the migrated question was put", ledger.askedForCurrent)
        ledger.setWish(UserWdWish.NONE, "answered")
        ledger.setWish(UserWdWish.ASKING, "a real unknown off")
        assertFalse("inside the rate limit the same notification stands", WdAsking.askOnce(app, ledger, nobodyKnows = true))
    }
}
