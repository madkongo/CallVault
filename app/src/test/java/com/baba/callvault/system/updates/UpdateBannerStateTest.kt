/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** W3-G17 3.4: the banner says what a job that has not started waits for, and "Use mobile data" changes that same job. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateBannerStateTest {

    @get:Rule val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        workManagerRule.start(Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        AppPreferences(context).setAvailableUpdate("v9.9.9", 70_000_000L)
        AppPreferences(context).setUpdateInstallConsent(null)
    }

    private fun infos(): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(UpdateScheduler.INSTALL_WORK_NAME).get()

    @Test fun `no job is no wait`() {
        assertEquals(UpdateWait.NONE, UpdateBannerState.wait(emptyList(), UpdateNetworkRead.UNMETERED))
    }

    @Test fun `a queued job that needs an unmetered network says waiting for Wi-Fi`() {
        UpdateScheduler.enqueueInstallNow(context, UpdateDownloadNetwork.WIFI_ONLY)
        assertEquals(WorkInfo.State.ENQUEUED, infos().single().state)
        assertEquals(UpdateWait.WIFI, UpdateBannerState.wait(infos(), UpdateNetworkRead.METERED))
        assertEquals("with no network at all it says so", UpdateWait.NETWORK, UpdateBannerState.wait(infos(), UpdateNetworkRead.NONE))
    }

    @Test fun `a queued job that may use mobile data says waiting for a network that is not roaming`() {
        UpdateScheduler.enqueueInstallNow(context, UpdateDownloadNetwork.ANY)
        assertEquals(UpdateWait.ROAMING, UpdateBannerState.wait(infos(), UpdateNetworkRead.METERED))
        assertEquals(UpdateWait.NETWORK, UpdateBannerState.wait(infos(), UpdateNetworkRead.NONE))
    }

    @Test fun `use mobile data replaces the waiting job under the same unique name and grants a fresh consent`() {
        UpdateScheduler.enqueueInstallNow(context, UpdateDownloadNetwork.WIFI_ONLY)
        val id = infos().single().id
        assertEquals(UseMobileResult.CHANGED, UpdateTap.useMobileData(context))
        val after = infos().single { !it.state.isFinished }
        assertNotEquals("a fresh job, so WorkManager's run count starts at 0", id, after.id)
        assertEquals(NetworkType.NOT_ROAMING, after.constraints.requiredNetworkType)
        assertNotNull(AppPreferences(context).getUpdateInstallConsent())
    }

    @Test fun `use mobile data with no waiting job does nothing and leaves no consent`() {
        assertEquals(UseMobileResult.NOT_WAITING, UpdateTap.useMobileData(context))
        assertNull(AppPreferences(context).getUpdateInstallConsent())
    }

    @Test fun `a job that already ran and waits for its retry is not said to wait for Wi-Fi while on Wi-Fi`() {
        val wifi = UpdateNetworkRead.UNMETERED
        assertEquals(UpdateWait.WIFI, UpdateBannerState.waitFor(NetworkType.UNMETERED, 0, wifi))
        assertEquals("on Wi-Fi after a self-pause the job is only waiting out its back-off", UpdateWait.NONE, UpdateBannerState.waitFor(NetworkType.UNMETERED, 1, wifi))
        assertEquals("off Wi-Fi it does wait for Wi-Fi, and the button offers mobile data", UpdateWait.WIFI, UpdateBannerState.waitFor(NetworkType.UNMETERED, 1, UpdateNetworkRead.METERED))
        assertEquals(UpdateWait.WIFI, UpdateBannerState.waitFor(NetworkType.UNMETERED, 3, UpdateNetworkRead.METERED))
        assertEquals(UpdateWait.ROAMING, UpdateBannerState.waitFor(NetworkType.NOT_ROAMING, 0, UpdateNetworkRead.METERED))
        assertEquals("a retried mobile-data job waits out a delay, not roaming", UpdateWait.NONE, UpdateBannerState.waitFor(NetworkType.NOT_ROAMING, 2, UpdateNetworkRead.METERED))
    }

    @Test fun `no network at all says waiting for a network, for a first run and for a paused one, whatever the constraint`() {
        listOf(NetworkType.UNMETERED, NetworkType.NOT_ROAMING).forEach { required ->
            listOf(0, 1, 3).forEach { runs ->
                assertEquals("$required after $runs runs", UpdateWait.NETWORK, UpdateBannerState.waitFor(required, runs, UpdateNetworkRead.NONE))
            }
        }
    }

    @Test fun `a reading that could not be taken keeps the wording the job's own constraint gives`() {
        assertEquals(UpdateWait.WIFI, UpdateBannerState.waitFor(NetworkType.UNMETERED, 0, UpdateNetworkRead.UNKNOWN))
        assertEquals(UpdateWait.ROAMING, UpdateBannerState.waitFor(NetworkType.NOT_ROAMING, 0, UpdateNetworkRead.UNKNOWN))
        assertEquals(UpdateWait.NONE, UpdateBannerState.waitFor(NetworkType.NOT_ROAMING, 2, UpdateNetworkRead.UNKNOWN))
    }

    @Test fun `a queued job shows the percent already on disk, not zero`() {
        UpdateScheduler.enqueueInstallNow(context, UpdateDownloadNetwork.ANY)
        assertEquals(WorkInfo.State.ENQUEUED, infos().single().state)

        assertEquals(70, UpdateBannerState.percent(infos(), onDiskPercent = 70))
    }

    @Test fun `a queued job with nothing on disk has no percent to show, and a running job's own progress wins`() {
        UpdateScheduler.enqueueInstallNow(context, UpdateDownloadNetwork.ANY)

        assertEquals(-1, UpdateBannerState.percent(infos(), onDiskPercent = 0))
        assertEquals(-1, UpdateBannerState.percent(infos(), onDiskPercent = -1))
        assertEquals(-1, UpdateBannerState.percent(emptyList(), onDiskPercent = 70))
        assertEquals("a running job reports its own percent, which wins over the file", 40, UpdateBannerState.percentFor(progress = 40, onDiskPercent = 70))
        assertEquals(70, UpdateBannerState.percentFor(progress = -1, onDiskPercent = 70))
    }

    @Test fun `the percent on disk is the share of the advertised size, and unknown when it cannot be told`() {
        assertEquals(70, UpdateBannerState.onDiskPercent(remaining = 30L, size = 100L))
        assertEquals(0, UpdateBannerState.onDiskPercent(remaining = 100L, size = 100L))
        assertEquals(100, UpdateBannerState.onDiskPercent(remaining = 0L, size = 100L))
        assertEquals(-1, UpdateBannerState.onDiskPercent(remaining = null, size = 100L))
        assertEquals(-1, UpdateBannerState.onDiskPercent(remaining = 30L, size = 0L))
    }

    @Test fun `the install job backs off linearly from thirty seconds, so a pause never stalls for hours`() {
        val spec = UpdateScheduler.installRequest(UpdateDownloadNetwork.WIFI_ONLY).workSpec

        assertEquals(androidx.work.BackoffPolicy.LINEAR, spec.backoffPolicy)
        assertEquals(30_000L, spec.backoffDelayDuration)
    }

    @Test fun `the mobile-data change names its network explicitly and backs off the same way`() {
        UpdateScheduler.enqueueInstallNow(context, UpdateDownloadNetwork.WIFI_ONLY)
        assertEquals(UseMobileResult.CHANGED, UpdateTap.useMobileData(context))
        val id = infos().single { !it.state.isFinished }.id

        val stored = androidx.work.impl.WorkManagerImpl.getInstance(context).workDatabase.workSpecDao().getWorkSpec(id.toString())!!

        assertEquals("ANY", stored.input.getString(UpdateInstallWorker.KEY_NETWORK))
        assertEquals(androidx.work.BackoffPolicy.LINEAR, stored.backoffPolicy)
        assertEquals(30_000L, stored.backoffDelayDuration)
    }

    @Test fun `use mobile data on a job that already started keeps its day of consent`() {
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        UpdateScheduler.enqueueInstallNow(context, UpdateDownloadNetwork.WIFI_ONLY)
        UpdateInstallConsent.grant(context, "v9.9.9")
        UpdateInstallConsent.begin(context) // the job started in time and now waits for its rerun
        val kept = AppPreferences(context).getUpdateInstallConsent()

        assertEquals(UseMobileResult.CHANGED, UpdateTap.useMobileData(context))

        assertEquals("the record of the running job is not replaced by a ten-minute one", kept, AppPreferences(context).getUpdateInstallConsent())
    }

    // --- #563 final: the tap's consent window and the real continuation -------------------------------------------------------------

    private fun specs() = androidx.work.impl.WorkManagerImpl.getInstance(context).workDatabase.workSpecDao()

    @Test fun `use mobile data on a job that already ran many times starts at once, inside the ten-minute window, and keeps the tap`() {
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        UpdateScheduler.enqueueInstallNow(context, UpdateDownloadNetwork.WIFI_ONLY)
        val old = infos().single().id
        repeat(25) { specs().incrementWorkSpecRunAttemptCount(old.toString()) }
        val oldDelayMs = specs().getWorkSpec(old.toString())!!.calculateNextRunTime() - System.currentTimeMillis()
        assertTrue("the old job's own back-off would start it past the window: $oldDelayMs ms", oldDelayMs > UpdateInstallConsent.WINDOW_MS)

        assertEquals(UseMobileResult.CHANGED, UpdateTap.useMobileData(context))

        val fresh = specs().getWorkSpec(infos().single { !it.state.isFinished }.id.toString())!!
        assertEquals(0, fresh.runAttemptCount)
        val delayMs = fresh.calculateNextRunTime() - System.currentTimeMillis()
        assertTrue("the fresh job starts at once, inside the window: $delayMs ms", delayMs < UpdateInstallConsent.WINDOW_MS)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(maxOf(0L, delayMs)))
        val record = UpdateInstallConsent.begin(context)
        assertNotNull("the tap is not judged expired", record)
        assertTrue("it starts in time, so the job may install", record!!.continued)
        assertNotNull(AppPreferences(context).getUpdateInstallConsent())
    }

    @Test fun `the real Wi-Fi-only continuation of a job stores Wi-Fi-only constraints and input`() {
        UpdateScheduler.enqueueInstallNow(context, UpdateDownloadNetwork.ANY)
        val id = infos().single().id

        assertTrue(UpdateInstallWorker.continueAsWifiOnly(context, id))

        val stored = specs().getWorkSpec(id.toString())!!
        assertEquals(NetworkType.UNMETERED, stored.constraints.requiredNetworkType)
        assertEquals("WIFI_ONLY", stored.input.getString(UpdateInstallWorker.KEY_NETWORK))
        assertEquals("same job", id, infos().single().id)
    }

    @Test fun `the real Wi-Fi-only continuation of a job that does not exist says no`() {
        assertEquals(false, UpdateInstallWorker.continueAsWifiOnly(context, java.util.UUID.randomUUID()))
    }

    @Test fun `only an applied change lets the job go on as Wi-Fi only`() {
        val results = androidx.work.WorkManager.UpdateResult.values().associateWith { UpdateInstallWorker.acceptsContinuation(it) }

        assertEquals(true, results[androidx.work.WorkManager.UpdateResult.APPLIED_IMMEDIATELY])
        assertEquals("the running job's change applies to its next run", true, results[androidx.work.WorkManager.UpdateResult.APPLIED_FOR_NEXT_RUN])
        assertEquals(false, results[androidx.work.WorkManager.UpdateResult.NOT_APPLIED])
        assertEquals("an exception or a timeout gives no answer", false, UpdateInstallWorker.acceptsContinuation(null))
        assertEquals("every result is judged here", 3, results.size)
    }

    // --- #563 close-out: a job with nothing to show never reads "Downloading 0%" ------------------------------------------------------

    @Test fun `a waiting job says what it waits for, whatever the percent`() {
        assertEquals(UpdateSubtitle.WAITING, UpdateBannerState.subtitle(UpdateWait.WIFI, -1))
        assertEquals(UpdateSubtitle.WAITING, UpdateBannerState.subtitle(UpdateWait.NETWORK, 40))
    }

    @Test fun `a job with no percent and no waiting reason is preparing, not zero percent`() {
        assertEquals(UpdateSubtitle.PREPARING, UpdateBannerState.subtitle(UpdateWait.NONE, -1))
    }

    @Test fun `a job with a percent shows it, and a finished download shows installing`() {
        assertEquals(UpdateSubtitle.DOWNLOADING, UpdateBannerState.subtitle(UpdateWait.NONE, 0))
        assertEquals(UpdateSubtitle.DOWNLOADING, UpdateBannerState.subtitle(UpdateWait.NONE, 99))
        assertEquals(UpdateSubtitle.INSTALLING, UpdateBannerState.subtitle(UpdateWait.NONE, 100))
    }
}
