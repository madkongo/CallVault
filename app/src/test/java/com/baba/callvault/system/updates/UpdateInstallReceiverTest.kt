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
import android.content.pm.PackageInstaller
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.testing.SharedStateReset
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * W3-G17 2.4 (#150): the system confirm dialog never opens while a call is up. Every row of the table, through real Intents and the
 * real notification manager. RED today: the receiver launches whatever the call state and returns silently on a missing intent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateInstallReceiverTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL").putExtra("marker", 1)

    @Before fun setUp() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        AppPreferences(app).setPendingUpdateTag("v9.9.9")
    }

    @After fun tearDown() = SharedStateReset.resetAll()

    private fun launched(): Intent? = shadowOf(app).nextStartedActivity

    @Test fun `a free gate posts the notice and tries the direct launch`() {
        UpdateInstallReceiver.onPendingUserAction(app, confirm, 5, UpdateCallGate.Verdict.FREE)
        assertNotNull("the notice is posted", nm.getNotification(4731))
        assertEquals("the system dialog is launched", 1, launched()?.getIntExtra("marker", 0))
        assertEquals("the watch is on while the dialog is open", 5, UpdateConfirmWatch.armedSessionForTest())
    }

    @Test fun `a call up posts the notice and never launches the dialog`() {
        UpdateInstallReceiver.onPendingUserAction(app, confirm, 5, UpdateCallGate.Verdict.UP)
        assertNotNull(nm.getNotification(4731))
        assertNull("no dialog during a call", launched())
        assertNull(UpdateConfirmWatch.armedSessionForTest())
    }

    @Test fun `an unreadable gate is held like a call`() {
        UpdateInstallReceiver.onPendingUserAction(app, confirm, 5, UpdateCallGate.Verdict.UNKNOWN)
        assertNotNull(nm.getNotification(4731))
        assertNull(launched())
    }

    @Test fun `a missing confirm intent clears the update and tells the user instead of returning silently`() {
        UpdateInstallReceiver.onPendingUserAction(app, null, UpdateInstallReceiver.NO_SESSION, UpdateCallGate.Verdict.FREE)
        assertNull(AppPreferences(app).getPendingUpdateTag())
        assertNotNull("the failure is said", nm.getNotification(4730))
        assertNull(launched())
    }

    @Test fun `the notice carries our own trampoline, the confirm intent and the session`() {
        val inside = UpdateNotifications.confirmIntent(app, confirm, 5)
        assertTrue(inside.component?.className?.endsWith("UpdateConfirmActivity") == true)
        assertEquals(5, inside.getIntExtra(UpdateConfirmActivity.EXTRA_SESSION_ID, -1))
        @Suppress("DEPRECATION")
        assertEquals(1, inside.getParcelableExtra<Intent>(UpdateConfirmActivity.EXTRA_CONFIRM)?.getIntExtra("marker", 0))
    }

    @Test fun `a failure status clears the pending tag and says so`() {
        UpdateInstallReceiver.onFailureStatus(app, PackageInstaller.STATUS_FAILURE, 5)
        assertNull(AppPreferences(app).getPendingUpdateTag())
        assertNotNull(nm.getNotification(4730))
    }

    @Test fun `a failure of a session abandoned for a call is not told as a failure`() {
        UpdateConfirmWatch.verifier = { UpdateCallGate.Verdict.UP }
        UpdateConfirmWatch.abandoner = { _, _ -> true }
        UpdateConfirmWatch.registrar = UpdateConfirmWatch.Registrar { _, _ -> UpdateConfirmWatch.Handle { } }
        UpdateConfirmWatch.arm(app, 5)
        UpdateConfirmWatch.onSignal(app)

        UpdateInstallReceiver.onFailureStatus(app, PackageInstaller.STATUS_FAILURE_ABORTED, 5)

        assertNull("no failure notice for an install a call called off", nm.getNotification(4730))
        assertNull(nm.getNotification(4731))
    }

    @Test fun `the receiver ignores another action`() {
        UpdateInstallReceiver().onReceive(app, Intent("not.ours"))
        assertNull(nm.getNotification(4731))
        assertEquals("v9.9.9", AppPreferences(app).getPendingUpdateTag())
    }

    @Test fun `a failure broadcast goes through onReceive to the failure branch`() {
        val intent = Intent(UpdateInstaller.ACTION_INSTALL_STATUS)
            .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            .putExtra(PackageInstaller.EXTRA_SESSION_ID, 5)
        UpdateInstallReceiver().onReceive(app, intent)
        assertNull(AppPreferences(app).getPendingUpdateTag())
        assertNotNull(nm.getNotification(4730))
    }

    private fun installerWithOldSession(oldId: Int): PackageInstaller {
        val info = mockk<PackageInstaller.SessionInfo> {
            every { sessionId } returns oldId
            every { appPackageName } returns app.packageName
        }
        return mockk(relaxed = true) { every { mySessions } returns listOf(info) }
    }

    @Test fun `the abort of an older session we abandoned leaves a newer attempt's tag, notice and watch alone`() {
        // The user ignored the confirm notice and tapped Update again: the new attempt owns the tag and a watch.
        UpdateConfirmWatch.registrar = UpdateConfirmWatch.Registrar { _, _ -> UpdateConfirmWatch.Handle { } }
        UpdateConfirmWatch.arm(app, 9)
        val installer = installerWithOldSession(4)
        assertEquals(1, UpdateInstaller.abandonOwnSessions(app, app.packageName, installer) { })
        verify { installer.abandonSession(4) }

        UpdateInstallReceiver.onFailureStatus(app, PackageInstaller.STATUS_FAILURE_ABORTED, 4)

        assertEquals("the new attempt's tag stays", "v9.9.9", AppPreferences(app).getPendingUpdateTag())
        assertNull("no false failure", nm.getNotification(4730))
        assertEquals("the new watch stays", 9, UpdateConfirmWatch.armedSessionForTest())
    }

    @Test fun `the abort after the replace recovery abandoned a leftover session says nothing`() {
        AppPreferences(app).setPendingUpdateTag(null)
        UpdateInstaller.abandonOwnSessions(app, app.packageName, installerWithOldSession(4)) { }

        UpdateInstallReceiver.onFailureStatus(app, PackageInstaller.STATUS_FAILURE_ABORTED, 4)

        assertNull("no 'update failed' right after a successful update", nm.getNotification(4730))
    }

    @Test fun `an abandoned id is consumed once so a later real failure on it is told`() {
        UpdateInstaller.abandon(app, installerWithOldSession(4), 4, AbandonPlace.SESSION_API) { }
        UpdateInstallReceiver.onFailureStatus(app, PackageInstaller.STATUS_FAILURE_ABORTED, 4)
        UpdateInstallReceiver.onFailureStatus(app, PackageInstaller.STATUS_FAILURE, 4)
        assertNull(AppPreferences(app).getPendingUpdateTag())
        assertNotNull(nm.getNotification(4730))
    }

    @Test fun `the abandoned ids survive the process and stay bounded`() {
        (1..20).forEach { UpdateInstaller.abandon(app, installerWithOldSession(it), it, AbandonPlace.SESSION_API) { } }
        assertTrue(AppPreferences(app).getAbandonedUpdateSessions().orEmpty().split(',').size <= 8)
        UpdateInstallReceiver.onFailureStatus(app, PackageInstaller.STATUS_FAILURE_ABORTED, 20)
        assertEquals("v9.9.9", AppPreferences(app).getPendingUpdateTag())
    }

    @Test fun `an abandon that threw is not remembered`() {
        val installer = mockk<PackageInstaller>(relaxed = true) { every { abandonSession(4) } throws SecurityException() }
        UpdateInstaller.abandon(app, installer, 4, AbandonPlace.SESSION_API) { }
        UpdateInstallReceiver.onFailureStatus(app, PackageInstaller.STATUS_FAILURE, 4)
        assertNotNull(nm.getNotification(4730))
    }
}
