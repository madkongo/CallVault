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
import java.io.File

/**
 * BabApps #563: a run that WorkManager stopped reports nothing (no "update failed" notice, no failed banner), and a corrupt
 * full-size download is deleted so the next tap fetches it again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StoppedUpdateRunTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val context: Context = app
    private val release = GitHubReleases.ReleaseInfo("v9.9.9", "https://example.invalid/a.apk", 8)
    private val nm get() = shadowOf(context.getSystemService(NotificationManager::class.java))
    private val apkFile get() = File(File(context.cacheDir, "updates"), "CallVault-v9.9.9.apk")

    @Before fun setUp() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        AppPreferences(context).setPendingUpdateTag(null)
    }

    @After fun tearDown() = SharedStateReset.resetAll()

    private class Fake(
        val onDownload: (File, DownloadCancel) -> Boolean,
        val valid: Boolean = true,
        val onVerify: () -> Unit = {},
        val onHold: () -> Unit = {},
        val onEvent: ((DownloadEvent, Int, DownloadCause?) -> Unit) -> Unit = {},
        val offline: Boolean = false,
    ) : UpdateManager.Steps {
        var verified = 0
        var installs = 0
        override fun download(release: GitHubReleases.ReleaseInfo, apk: File, onProgress: (Int) -> Unit, cancel: DownloadCancel, onEvent: (DownloadEvent, Int, DownloadCause?) -> Unit): Boolean {
            this.onEvent(onEvent)
            return onDownload(apk, cancel)
        }
        override fun isOffline(context: Context): Boolean = offline
        override fun verify(context: Context, apk: File): Boolean { verified++; onVerify(); return valid }
        override fun offWifiHold(context: Context, tag: String): Boolean { onHold(); return false }
        override fun installViaShell(context: Context, apk: File): UpdateInstaller.ShellResult {
            installs++
            return UpdateInstaller.ShellResult.DISPATCHED
        }
        override fun installViaSession(context: Context, apk: File): UpdateInstaller.SessionResult {
            installs++
            return UpdateInstaller.SessionResult.COMMITTED
        }
    }

    private fun run(fake: Fake, cancel: DownloadCancel) =
        UpdateManager.downloadAndInstall(context, release, true, {}, fake, cancel)

    @Test fun `a download that ended because the run was stopped posts no failure and is not a failed outcome`() {
        val cancel = DownloadCancel()
        val fake = Fake({ _, c -> c.cancel(); false })

        assertEquals(InstallOutcome.STOPPED, run(fake, cancel))

        assertNull("no 'update failed' notice (id 4730)", nm.getNotification(4730))
        assertNull("no spinner left behind", nm.getNotification(4731))
        assertEquals(0, fake.verified)
        assertEquals(0, fake.installs)
    }

    @Test fun `a run stopped just after its download finished does not verify or install`() {
        val cancel = DownloadCancel()
        val fake = Fake({ _, c -> c.cancel(); true })

        assertEquals(InstallOutcome.STOPPED, run(fake, cancel))

        assertEquals(0, fake.verified)
        assertEquals(0, fake.installs)
        assertNull(AppPreferences(context).getPendingUpdateTag())
    }

    @Test fun `a stop while the file is being verified starts no install and deletes nothing`() {
        val cancel = DownloadCancel()
        val fake = Fake({ apk, _ -> apk.parentFile!!.mkdirs(); apk.writeBytes(ByteArray(8)); true }, onVerify = { cancel.cancel() })

        assertEquals(InstallOutcome.STOPPED, run(fake, cancel))

        assertEquals(0, fake.installs)
        assertEquals("the downloaded file stays for the rerun", true, apkFile.exists())
        assertNull(nm.getNotification(4730))
        assertNull(AppPreferences(context).getPendingUpdateTag())
    }

    @Test fun `a stop after a failed verification is not reported as a failed verification`() {
        val cancel = DownloadCancel()
        val fake = Fake({ apk, _ -> apk.parentFile!!.mkdirs(); apk.writeBytes(ByteArray(8)); true }, valid = false, onVerify = { cancel.cancel() })

        assertEquals(InstallOutcome.STOPPED, run(fake, cancel))

        assertNull(nm.getNotification(4730))
    }

    @Test fun `a stop while the consent is asked starts no install`() {
        val cancel = DownloadCancel()
        val fake = Fake({ apk, _ -> apk.parentFile!!.mkdirs(); apk.writeBytes(ByteArray(8)); true })

        val outcome = UpdateManager.downloadAndInstall(context, release, true, {}, fake, cancel) {
            cancel.cancel()
            UpdateInstallConsent.Verdict.INSTALL
        }

        assertEquals(InstallOutcome.STOPPED, outcome)
        assertEquals(0, fake.installs)
    }

    @Test fun `a stop at the last look before the install starts no install and leaves no pending tag`() {
        val cancel = DownloadCancel()
        val fake = Fake({ apk, _ -> apk.parentFile!!.mkdirs(); apk.writeBytes(ByteArray(8)); true }, onHold = { cancel.cancel() })

        assertEquals(InstallOutcome.STOPPED, run(fake, cancel))

        assertEquals(0, fake.installs)
        assertNull(AppPreferences(context).getPendingUpdateTag())
        assertNull("no installing spinner", nm.getNotification(4731))
    }

    @Test fun `a download paused because the network no longer fits is a stop, not a failure`() {
        val cancel = DownloadCancel(networkAllowed = { false }, recheckDelayMs = 1L)
        val fake = Fake({ _, c -> c.stopIfNetworkNotAllowed(); false })

        assertEquals(InstallOutcome.STOPPED, run(fake, cancel))

        assertEquals(true, cancel.pausedForNetwork)
        assertNull(nm.getNotification(4730))
    }

    @Test fun `an exception thrown by a stopped run is not reported as a failure either`() {
        val cancel = DownloadCancel()
        val fake = Fake({ _, c -> c.cancel(); error("socket closed") })

        assertEquals(InstallOutcome.STOPPED, run(fake, cancel))
        assertNull(nm.getNotification(4730))
    }

    @Test fun `a real download failure of a run nobody stopped still tells the user`() {
        val fake = Fake({ _, _ -> false })

        assertEquals(InstallOutcome.FAILED_DOWNLOAD, run(fake, DownloadCancel()))
        assertNotNull(nm.getNotification(4730))
    }

    @Test fun `a thrown failure of a run nobody stopped still tells the user`() {
        val fake = Fake({ _, _ -> error("boom") })

        assertEquals(InstallOutcome.FAILED_EXCEPTION, run(fake, DownloadCancel()))
        assertNotNull(nm.getNotification(4730))
    }

    @Test fun `a full-size download that fails verification is deleted, so the next tap fetches it again`() {
        val fake = Fake({ apk, _ -> apk.parentFile!!.mkdirs(); apk.writeBytes(ByteArray(8)); true }, valid = false)

        assertEquals(InstallOutcome.FAILED_VERIFY, run(fake, DownloadCancel()))

        assertFalse("the corrupt file is gone", apkFile.exists())
        assertNotNull(nm.getNotification(4730))
    }

    @Test fun `an earlier download still running is no failure of this run - no notice, no verify, a retry`() {
        val fake = Fake({ _, _ -> false }, onEvent = { it(DownloadEvent.WRITER_WAIT_TIMEOUT, 0, null) })

        assertEquals(InstallOutcome.EARLIER_DOWNLOAD_RUNNING, run(fake, DownloadCancel()))

        assertNull("no 'update failed' notice", nm.getNotification(4730))
        assertNull("no spinner left behind", nm.getNotification(4731))
        assertEquals(0, fake.verified)
        assertEquals(0, fake.installs)
    }

    @Test fun `an earlier download still running writes its own always-on line`() {
        com.baba.callvault.system.diagnostics.AlwaysOnWriter.resetForTest()
        val fake = Fake({ _, _ -> false }, onEvent = { it(DownloadEvent.WRITER_WAIT_TIMEOUT, 0, null) })

        run(fake, DownloadCancel())

        com.baba.callvault.system.diagnostics.AlwaysOnWriter.drainForTest()
        val text = File(context.filesDir, "usb_debugging_events.txt").readText()
        assertTrue(text, text.contains("an earlier download of this file is still running"))
        com.baba.callvault.system.diagnostics.AlwaysOnWriter.resetForTest()
    }

    @Test fun `a wait timeout that was also a stop is still just a stop`() {
        val cancel = DownloadCancel()
        val fake = Fake({ _, c -> c.cancel(); false }, onEvent = { it(DownloadEvent.WRITER_WAIT_TIMEOUT, 0, null) })

        assertEquals(InstallOutcome.STOPPED, run(fake, cancel))
    }

    // --- BabApps #563 round 4: a give-up while the phone is offline is a pause, not a failure ----------------------------------------

    private fun gaveUp(cause: DownloadCause?): (((DownloadEvent, Int, DownloadCause?) -> Unit)) -> Unit =
        { emit -> emit(DownloadEvent.GAVE_UP, 6, cause) }

    @Test fun `a give-up while the network reads as none is paused for the network, with no notice`() {
        val fake = Fake({ _, _ -> false }, onEvent = gaveUp(DownloadCause(httpStatus = 500)), offline = true)

        val outcome = run(fake, DownloadCancel())

        assertEquals(InstallOutcome.PAUSED_OFFLINE, outcome)
        assertTrue(outcome.retriesLater)
        assertNull("no 'update failed' notice", nm.getNotification(4730))
        assertNull("no spinner left behind", nm.getNotification(4731))
    }

    @Test fun `a give-up whose last cause is a no-network exception is a failure with its notice when the reading says online`() {
        // A blocked download host (Private DNS, an ad blocker, a firewall) with the API reachable: the exception alone is no outage.
        listOf(java.net.UnknownHostException::class.java, java.net.ConnectException::class.java, java.net.NoRouteToHostException::class.java).forEach { error ->
            val fake = Fake({ _, _ -> false }, onEvent = gaveUp(DownloadCause(error = error)), offline = false)

            assertEquals(error.simpleName, InstallOutcome.FAILED_DOWNLOAD, run(fake, DownloadCancel()))
            assertNotNull(error.simpleName, nm.getNotification(4730))
            context.getSystemService(NotificationManager::class.java).cancel(4730)
        }
    }

    @Test fun `a give-up with a no-network exception pauses when the reading says there is no network`() {
        val fake = Fake({ _, _ -> false }, onEvent = gaveUp(DownloadCause(error = java.net.UnknownHostException::class.java)), offline = true)

        assertEquals(InstallOutcome.PAUSED_OFFLINE, run(fake, DownloadCancel()))
        assertNull(nm.getNotification(4730))
    }

    @Test fun `the pauses in a row are counted and the last allowed one ends in the failure notice`() {
        com.baba.callvault.system.diagnostics.AlwaysOnWriter.resetForTest()
        val fake = Fake({ _, _ -> false }, onEvent = gaveUp(DownloadCause(error = java.net.UnknownHostException::class.java)), offline = true)

        repeat(UpdateOfflinePauses.MAX_PAUSES - 1) { assertEquals("pause ${it + 1}", InstallOutcome.PAUSED_OFFLINE, run(fake, DownloadCancel())) }
        assertNull("no notice while pausing", nm.getNotification(4730))
        assertEquals(UpdateOfflinePauses.MAX_PAUSES - 1, UpdateOfflinePauses(context).get())

        assertEquals(InstallOutcome.FAILED_DOWNLOAD, run(fake, DownloadCancel()))

        assertNotNull("the user is told", nm.getNotification(4730))
        assertEquals("the count starts again for the next job", 0, UpdateOfflinePauses(context).get())
        com.baba.callvault.system.diagnostics.AlwaysOnWriter.drainForTest()
        val text = File(app.filesDir, "usb_debugging_events.txt").readText()
        assertTrue(text, text.contains("update download: gave up after ${UpdateOfflinePauses.MAX_PAUSES} pauses"))
        com.baba.callvault.system.diagnostics.AlwaysOnWriter.resetForTest()
    }

    @Test fun `a real outage pauses, and the rerun that finds the network downloads and installs and resets the count`() {
        val offline = Fake({ _, _ -> false }, onEvent = gaveUp(DownloadCause(error = java.net.UnknownHostException::class.java)), offline = true)
        assertEquals(InstallOutcome.PAUSED_OFFLINE, run(offline, DownloadCancel()))
        assertEquals(1, UpdateOfflinePauses(context).get())

        val back = Fake({ apk, _ -> apk.parentFile!!.mkdirs(); apk.writeBytes(ByteArray(8)); true })

        assertEquals(InstallOutcome.COMMITTED, run(back, DownloadCancel()))
        assertEquals(0, UpdateOfflinePauses(context).get())
        assertEquals(1, back.installs)
    }

    @Test fun `a fresh tap starts the count of pauses again`() {
        UpdateOfflinePauses(context).set(5)
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)

        UpdateInstallConsent.grant(context, "v9.9.9")

        assertEquals(0, UpdateOfflinePauses(context).get())
    }

    @Test fun `a give-up on a server answer while the network is there is still a failure with its notice`() {
        val fake = Fake({ _, _ -> false }, onEvent = gaveUp(DownloadCause(httpStatus = 500)), offline = false)

        assertEquals(InstallOutcome.FAILED_DOWNLOAD, run(fake, DownloadCancel()))

        assertNotNull(nm.getNotification(4730))
    }

    @Test fun `a give-up on another exception while the network is there is still a failure`() {
        val fake = Fake({ _, _ -> false }, onEvent = gaveUp(DownloadCause(error = java.net.SocketTimeoutException::class.java)), offline = false)

        assertEquals(InstallOutcome.FAILED_DOWNLOAD, run(fake, DownloadCancel()))
    }

    @Test fun `the pause writes its own always-on line and keeps the consent for the rerun`() {
        com.baba.callvault.system.diagnostics.AlwaysOnWriter.resetForTest()
        val fake = Fake({ _, _ -> false }, onEvent = gaveUp(DownloadCause(error = java.net.UnknownHostException::class.java)), offline = true)
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        UpdateInstallConsent.grant(context, "v9.9.9")
        UpdateInstallConsent.begin(context)

        val outcome = run(fake, DownloadCancel())
        UpdateInstallConsent.settle(context, outcome)

        assertNotNull("the consent survives the pause", AppPreferences(context).getUpdateInstallConsent())
        com.baba.callvault.system.diagnostics.AlwaysOnWriter.drainForTest()
        val text = File(app.filesDir, "usb_debugging_events.txt").readText()
        assertTrue(text, text.contains("update download paused: no network"))
        assertTrue("the give-up line itself is still written: $text", text.contains("GAVE_UP"))
    }

    @Test fun `an unreadable network is not none - Wi-Fi only still waits and mobile data still goes on`() {
        assertFalse(UpdateDownloadNetwork.WIFI_ONLY.allows(UpdateNetworkRead.UNKNOWN))
        assertTrue(UpdateDownloadNetwork.ANY.allows(UpdateNetworkRead.UNKNOWN))
    }

    @Test fun `a none reading still never pauses a mobile-data download mid-stream`() {
        assertTrue(UpdateDownloadNetwork.ANY.allows(UpdateNetworkRead.NONE))
    }
}
