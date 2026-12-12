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
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.testing.SharedStateReset
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * W3-G17 2.3 (N2-098): one outcome for every exit of [UpdateManager.downloadAndInstall], and one rule for the spinner (notification
 * 4731): left only while the install is committed, cancelled on every other exit, a thrown one included.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InstallOutcomeTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val context: Context = app
    private val release = GitHubReleases.ReleaseInfo("v9.9.9", "https://example.invalid/a.apk", 8)
    private val nm get() = shadowOf(context.getSystemService(NotificationManager::class.java))

    @Before fun setUp() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        AppPreferences(context).setPendingUpdateTag(null)
    }

    @After fun tearDown() = SharedStateReset.resetAll()

    private class Fake(
        var downloaded: Boolean = true,
        var valid: Boolean = true,
        var hold: Boolean = false,
        var shell: UpdateInstaller.ShellResult = UpdateInstaller.ShellResult.DISPATCHED,
        var session: UpdateInstaller.SessionResult = UpdateInstaller.SessionResult.COMMITTED,
        var throwAtShell: Boolean = false,
    ) : UpdateManager.Steps {
        override fun download(release: GitHubReleases.ReleaseInfo, apk: File, onProgress: (Int) -> Unit, cancel: DownloadCancel, onEvent: (DownloadEvent, Int, DownloadCause?) -> Unit) = downloaded
        override fun isOffline(context: Context) = false
        override fun verify(context: Context, apk: File) = valid
        override fun offWifiHold(context: Context, tag: String) = hold
        override fun installViaShell(context: Context, apk: File): UpdateInstaller.ShellResult {
            if (throwAtShell) error("boom")
            return shell
        }
        override fun installViaSession(context: Context, apk: File) = session
    }

    private fun run(fake: Fake, interactive: Boolean = true) =
        UpdateManager.downloadAndInstall(context, release, interactive, {}, fake)

    private fun spinnerUp() = nm.getNotification(4731) != null

    @Test fun `a committed shell install leaves the spinner and the pending tag`() {
        assertEquals(InstallOutcome.COMMITTED, run(Fake()))
        assertEquals(true, spinnerUp())
        assertEquals("v9.9.9", AppPreferences(context).getPendingUpdateTag())
    }

    @Test fun `a committed session leaves the spinner for the confirm receiver`() {
        assertEquals(InstallOutcome.COMMITTED, run(Fake(shell = UpdateInstaller.ShellResult.UNAVAILABLE)))
        assertEquals(true, spinnerUp())
    }

    @Test fun `no shell and a failed session clears the spinner, the tag, and tells the user`() {
        val outcome = run(Fake(shell = UpdateInstaller.ShellResult.UNAVAILABLE, session = UpdateInstaller.SessionResult.FAILED))
        assertEquals(InstallOutcome.FAILED_INSTALL, outcome)
        assertEquals(false, spinnerUp())
        assertNull(AppPreferences(context).getPendingUpdateTag())
        assertNotNull("the failure is said, not silent", nm.getNotification(4730))
    }

    @Test fun `a session called off by a call defers, clears the spinner and owes the ready notice`() {
        val outcome = run(Fake(shell = UpdateInstaller.ShellResult.UNAVAILABLE, session = UpdateInstaller.SessionResult.CALLED_OFF_CALL))
        assertEquals(InstallOutcome.DEFERRED_CALL, outcome)
        assertEquals(false, spinnerUp())
        assertNull(AppPreferences(context).getPendingUpdateTag())
        assertEquals(true, AppPreferences(context).isUpdateReadyPending())
    }

    @Test fun `a shell that defers for a call is the same deferral`() {
        assertEquals(InstallOutcome.DEFERRED_CALL, run(Fake(shell = UpdateInstaller.ShellResult.DEFERRED_CALL_IN_PROGRESS)))
        assertEquals(false, spinnerUp())
        assertEquals(true, AppPreferences(context).isUpdateReadyPending())
    }

    @Test fun `a pm rejection is a failed install with the spinner cleared`() {
        assertEquals(InstallOutcome.FAILED_INSTALL, run(Fake(shell = UpdateInstaller.ShellResult.FAILED)))
        assertEquals(false, spinnerUp())
        assertNotNull(nm.getNotification(4730))
    }

    @Test fun `no shell and no fallback is its own outcome with the spinner cleared`() {
        assertEquals(InstallOutcome.UNAVAILABLE_NO_FALLBACK, run(Fake(shell = UpdateInstaller.ShellResult.UNAVAILABLE), interactive = false))
        assertEquals(false, spinnerUp())
        assertNull(AppPreferences(context).getPendingUpdateTag())
    }

    @Test fun `a failed download and a refused APK clear the spinner`() {
        assertEquals(InstallOutcome.FAILED_DOWNLOAD, run(Fake(downloaded = false)))
        assertEquals(false, spinnerUp())
        assertEquals(InstallOutcome.FAILED_VERIFY, run(Fake(valid = false)))
        assertEquals(false, spinnerUp())
    }

    @Test fun `an off-Wi-Fi hold clears the spinner`() {
        assertEquals(InstallOutcome.HELD_OFF_WIFI, run(Fake(hold = true)))
        assertEquals(false, spinnerUp())
    }

    @Test fun `anything thrown clears the spinner and the tag and posts a failure`() {
        assertEquals(InstallOutcome.FAILED_EXCEPTION, run(Fake(throwAtShell = true)))
        assertEquals(false, spinnerUp())
        assertNull(AppPreferences(context).getPendingUpdateTag())
        assertNotNull(nm.getNotification(4730))
    }

    @Test fun `only a stop, an earlier download still running and a pause for no network ask WorkManager for another run`() {
        assertEquals(
            setOf(InstallOutcome.STOPPED, InstallOutcome.EARLIER_DOWNLOAD_RUNNING, InstallOutcome.PAUSED_OFFLINE),
            InstallOutcome.entries.filter { it.retriesLater }.toSet(),
        )
    }
}
