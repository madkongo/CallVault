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
import org.junit.After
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
}
