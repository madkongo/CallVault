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
import com.baba.callvault.system.updates.UpdateInstallConsent.Verdict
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

/** W3-G17 3.3 and 14.2: a run whose consent no longer holds downloads, checks the file, tells the user, and installs nothing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadOnlyRunTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val context: Context = app
    private val release = GitHubReleases.ReleaseInfo("v9.9.9", "https://example.invalid/a.apk", 8)
    private val nm get() = shadowOf(context.getSystemService(NotificationManager::class.java))

    @Before fun setUp() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        AppPreferences(context).setPendingUpdateTag(null)
    }

    @After fun tearDown() = SharedStateReset.resetAll()

    private class Fake : UpdateManager.Steps {
        var installerCalls = 0
        var downloads = 0
        override fun download(release: GitHubReleases.ReleaseInfo, apk: File, onProgress: (Int) -> Unit, cancel: DownloadCancel, onEvent: (DownloadEvent, Int, DownloadCause?) -> Unit): Boolean { downloads++; return true }
        override fun isOffline(context: Context) = false
        override fun verify(context: Context, apk: File) = true
        override fun offWifiHold(context: Context, tag: String) = false
        override fun installViaShell(context: Context, apk: File): UpdateInstaller.ShellResult {
            installerCalls++
            return UpdateInstaller.ShellResult.DISPATCHED
        }
        override fun installViaSession(context: Context, apk: File): UpdateInstaller.SessionResult {
            installerCalls++
            return UpdateInstaller.SessionResult.COMMITTED
        }
    }

    private fun run(fake: Fake, verdict: Verdict) =
        UpdateManager.downloadAndInstall(context, release, true, {}, fake) { verdict }

    @Test fun `every verdict but INSTALL downloads, tells, and never calls an installer`() {
        Verdict.entries.filter { it != Verdict.INSTALL }.forEach { verdict ->
            val fake = Fake()
            assertEquals(verdict.name, InstallOutcome.DOWNLOADED_ONLY, run(fake, verdict))
            assertEquals(verdict.name, 1, fake.downloads)
            assertEquals(verdict.name, 0, fake.installerCalls)
            assertNotNull("the downloaded notice is up (id 4729)", nm.getNotification(4729))
            assertNull("no spinner", nm.getNotification(4731))
            assertNull("no pending install", AppPreferences(context).getPendingUpdateTag())
        }
    }

    @Test fun `an INSTALL verdict installs as before`() {
        val fake = Fake()
        assertEquals(InstallOutcome.COMMITTED, run(fake, Verdict.INSTALL))
        assertEquals(1, fake.installerCalls)
    }

    @Test fun `the default consent installs, so a caller that passes none keeps today's behaviour`() {
        val fake = Fake()
        assertEquals(InstallOutcome.COMMITTED, UpdateManager.downloadAndInstall(context, release, true, {}, fake))
    }

    @Test fun `a tap eleven minutes old through the real rule ends download-only`() {
        val fake = Fake()
        val record = UpdateInstallConsent.Record(5, 0L, release.tag)
        val outcome = UpdateManager.downloadAndInstall(context, release, true, {}, fake) { tag ->
            UpdateInstallConsent.decide(record, tag, 5, 11 * 60_000L)
        }
        assertEquals(InstallOutcome.DOWNLOADED_ONLY, outcome)
        assertEquals(0, fake.installerCalls)
    }
}
