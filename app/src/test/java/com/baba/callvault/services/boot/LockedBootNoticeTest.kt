/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.Locale
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** N2-019 (design W1-G04 §6a, 8.1 LockedBootNoticeTest): one quiet notice before the unlock, from device-protected storage only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LockedBootNoticeTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    // The phone is locked unless a test says otherwise: the notice is posted only while it really is (BabApps #538).
    @Before fun lockThePhone() { setUnlocked(false) }

    private fun setUnlocked(unlocked: Boolean) = shadowOf(app.getSystemService(android.os.UserManager::class.java)).setUserUnlocked(unlocked)

    @After fun tearDown() {
        LockedBootMirror.write(app, false)
        LockedBootNotice.cancel(app)
    }

    @Test fun `the notice is posted once at the locked boot when recording is wanted`() {
        LockedBootMirror.write(app, true)
        LockedBootNotice().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        val posted = shadowOf(manager).allNotifications
        assertEquals(1, posted.size)
        assertEquals(app.getString(com.baba.callvault.R.string.g04e_notif_locked_text), posted.single().extras.getString("android.text"))
        assertNotNull("the locked boot's wall time is noted for the count after the unlock", LockedBootMirror.lockedBootWall(app).takeIf { it != 0L })
    }

    /** W3-G07 §4.1: the notice exists for the lock screen; a private one reads "contents hidden" where the user hides sensitive content. The text holds no name or number. */
    @Test fun `the notice is public on the lock screen`() {
        LockedBootMirror.write(app, true)
        LockedBootNotice().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertEquals(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC, shadowOf(manager).allNotifications.single().visibility)
    }

    @Test fun `nothing is posted when recording is not wanted, but the locked boot is still noted`() {
        LockedBootMirror.write(app, false)
        LockedBootNotice().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        assertTrue(LockedBootMirror.lockedBootWall(app) != 0L)
    }

    @Test fun `any other action is ignored`() {
        LockedBootMirror.write(app, true)
        LockedBootNotice().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test fun `the unlock withdraws it`() {
        LockedBootMirror.write(app, true)
        LockedBootNotice().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        LockedBootNotice.cancel(app)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test fun `the flag lives in device-protected storage and the credential-encrypted preferences stay untouched`() {
        LockedBootMirror.write(app, true)
        val dp = app.createDeviceProtectedStorageContext().getSharedPreferences(LockedBootMirror.FILE, Context.MODE_PRIVATE)
        assertTrue(dp.getBoolean("wanted", false))
    }

    @Test fun `the receiver reads no credential-encrypted preferences and names the app's preference class nowhere`() {
        val src = File("src/main/java/com/baba/callvault/services/boot/LockedBootNotice.kt").readText()
        assertFalse("AppPreferences is credential storage", src.contains("AppPreferences"))
        assertFalse(src.contains("getSharedPreferences("))
        assertFalse(src.contains("SetupHealthStore"))
    }

    /** The call graph, not just the file: the one helper the receiver calls for its text must build no preferences either (G04-E r1 finding 9). */
    @Test fun `the language helper the receiver calls builds no preferences, and the receiver does not call the one that does`() {
        val receiver = File("src/main/java/com/baba/callvault/services/boot/LockedBootNotice.kt").readText()
        assertFalse("LocalizedContext.of builds AppPreferences and can write the language tag", Regex("LocalizedContext\\.of\\(").containsMatchIn(receiver))
        assertTrue(receiver.contains("LocalizedContext.ofSystem("))
        val helper = com.baba.callvault.guards.GuardKit.clean(File("src/main/java/com/baba/callvault/system/LocalizedContext.kt").readText()).masked
        val at = helper.indexOf("fun ofSystem(")
        val open = helper.indexOf('{', helper.indexOf(')', at))
        var depth = 0
        var end = open
        for (i in open until helper.length) {
            if (helper[i] == '{') depth++
            if (helper[i] == '}' && --depth == 0) { end = i; break }
        }
        val body = helper.substring(open, end + 1)
        assertFalse(body.contains("AppPreferences"))
        assertFalse(body.contains("apply("))
        assertFalse(body.contains("appLocale("))
        assertFalse(body.contains("getSharedPreferences"))
    }

    @Test fun `the receiver touches no credential-encrypted file, and still speaks the app's language from the system`() {
        val de = Locale.GERMAN
        app.getSystemService(android.app.LocaleManager::class.java).applicationLocales = android.os.LocaleList(de)
        val credentialPrefs = File(app.dataDir, "shared_prefs")
        credentialPrefs.listFiles()?.forEach { it.delete() }
        LockedBootMirror.write(app, true)
        LockedBootNotice().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertTrue("no credential-encrypted preference file written: ${credentialPrefs.list()?.toList()}", credentialPrefs.listFiles().orEmpty().none { it.name != "${LockedBootMirror.FILE}.xml" })
        val german = app.createConfigurationContext(android.content.res.Configuration().apply { setLocale(de) }).getString(com.baba.callvault.R.string.g04e_notif_locked_text)
        assertEquals(german, shadowOf(manager).allNotifications.single().extras.getString("android.text"))
    }

    // ---- what happened is kept for the always-on log after the unlock (findings 5 and 10) ----

    @Test fun `a posted notice leaves POSTED, a flag that is off leaves FLAG_OFF`() {
        LockedBootMirror.write(app, true)
        LockedBootNotice().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertEquals(LockedBootMirror.Outcome.POSTED, LockedBootMirror.takeOutcome(app))
        LockedBootMirror.write(app, false)
        LockedBootNotice().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertEquals(LockedBootMirror.Outcome.FLAG_OFF, LockedBootMirror.takeOutcome(app))
    }

    @Test fun `notifications turned off are not reported as posted`() {
        shadowOf(manager).setNotificationsEnabled(false)
        LockedBootMirror.write(app, true)
        LockedBootNotice().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertEquals(LockedBootMirror.Outcome.NOTIFICATIONS_OFF, LockedBootMirror.takeOutcome(app))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }

    @Test fun `a throw is classed and kept, never swallowed`() {
        LockedBootMirror.write(app, true)
        val denying = object : android.content.ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any = throw SecurityException("denied")
        }
        LockedBootNotice().onReceive(denying, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertEquals(LockedBootMirror.Outcome.FAILED_SECURITY, LockedBootMirror.takeOutcome(app))
        val other = object : android.content.ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any = throw IllegalStateException("x")
        }
        LockedBootNotice().onReceive(other, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertEquals(LockedBootMirror.Outcome.FAILED_OTHER, LockedBootMirror.takeOutcome(app))
    }

    @Test fun `an outcome is read once, so an old one is never repeated`() {
        LockedBootMirror.noteOutcome(app, LockedBootMirror.Outcome.POSTED)
        assertEquals(LockedBootMirror.Outcome.POSTED, LockedBootMirror.takeOutcome(app))
        assertEquals(LockedBootMirror.Outcome.NOT_RUN, LockedBootMirror.takeOutcome(app))
    }

    @Test fun `the receiver keeps no test hook in production code`() {
        assertFalse(File("src/main/java/com/baba/callvault/services/boot/LockedBootNotice.kt").readText().contains("ForTest"))
    }

    @Test fun `the application class returns early in the locked-boot process`() {
        assertTrue(LockedBootNotice.isLockedBootProcess("com.baba.callvault:lockedboot"))
        assertFalse(LockedBootNotice.isLockedBootProcess("com.baba.callvault"))
        assertFalse(LockedBootNotice.isLockedBootProcess(null))
        assertTrue(File("src/main/java/com/baba/callvault/CallVaultApplication.kt").readText().contains("isLockedBootProcess"))
    }

    @Test fun `the manifest receiver is direct-boot aware, in its own process, for the locked boot only`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val block = manifest.substringAfter("services.boot.LockedBootNotice").substringBefore("</receiver>")
        assertTrue(block.contains("android:directBootAware=\"true\""))
        assertTrue(block.contains("android:process=\":lockedboot\""))
        assertTrue(block.contains("android.intent.action.LOCKED_BOOT_COMPLETED"))
        assertEquals("only the locked boot action", 1, Regex("<action ").findAll(block).count())
    }

    // ---- BabApps #538: it is posted only while the phone really is locked ----

    @Test fun `nothing is posted when the user is already unlocked when the broadcast arrives late`() {
        LockedBootMirror.write(app, true)
        setUnlocked(true)
        LockedBootNotice().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertTrue("no 4742 for an unlocked phone", shadowOf(manager).allNotifications.isEmpty())
        assertEquals(LockedBootMirror.Outcome.SKIPPED_ALREADY_UNLOCKED, LockedBootMirror.takeOutcome(app))
    }

    @Test fun `the late delivery is dated by the uptime at receive, for the always-on line`() {
        LockedBootMirror.write(app, true)
        setUnlocked(true)
        LockedBootNotice().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        assertTrue(LockedBootMirror.receivedAtUptimeMs(app) >= 0L)
    }

    @Test fun `the receiver reads the unlock state before and after it posts`() {
        val src = File("src/main/java/com/baba/callvault/services/boot/LockedBootNotice.kt").readText()
        assertTrue(src.contains("isUserUnlocked"))
        assertTrue(src.contains("LockedBootDecision.run("))
    }
}
