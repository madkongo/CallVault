/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.testing.SharedStateReset
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** W3-G17 2.5: the tap on the confirm notice. The §2.5 table: only a FREE gate opens the dialog; the rest hold; missing extras fail loudly. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateConfirmActivityTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm get() = shadowOf(app.getSystemService(NotificationManager::class.java))

    @Before fun setUp() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        AppPreferences(app).setPendingUpdateTag("v9.9.9")
    }

    @After fun tearDown() = SharedStateReset.resetAll()

    @Test fun `only a free read opens the dialog`() {
        assertEquals(UpdateConfirmActivity.Action.OPEN, UpdateConfirmActivity.decide(UpdateCallGate.Verdict.FREE))
        assertEquals(UpdateConfirmActivity.Action.HOLD, UpdateConfirmActivity.decide(UpdateCallGate.Verdict.UP))
        assertEquals(UpdateConfirmActivity.Action.HOLD, UpdateConfirmActivity.decide(UpdateCallGate.Verdict.UNKNOWN))
    }

    @Test fun `a tap with its extras missing fails loudly and finishes`() {
        val controller = Robolectric.buildActivity(UpdateConfirmActivity::class.java, Intent(app, UpdateConfirmActivity::class.java)).create()
        assertEquals(true, controller.get().isFinishing)
        assertNull(AppPreferences(app).getPendingUpdateTag())
        assertNotNull(nm.getNotification(4730))
    }

    @Test fun `a dialog that cannot open clears the update and tells the user`() {
        UpdateConfirmActivity.onOpenFailed(app, UpdateInstallReceiver.NO_SESSION, IllegalStateException("x"))
        assertNull(AppPreferences(app).getPendingUpdateTag())
        assertNotNull(nm.getNotification(4730))
    }

    @Test fun `a held tap puts the same notice back`() {
        val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL")
        UpdateNotifications.showConfirm(app, confirm, 5)
        app.getSystemService(NotificationManager::class.java).cancel(4731)
        UpdateNotifications.showConfirm(app, confirm, 5)
        assertNotNull(nm.getNotification(4731))
    }
}
