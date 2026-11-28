/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * G16 §4.1 (#371, M6), `WifiOnlyConstraintTest` of §7: T6 per job (the after-call copy and the sweep wait for UNMETERED while the setting
 * is on, NOT_ROAMING while it is off; the rule is in the sweep's signature); the requeue cancels the ENQUEUED copies, leaves a RUNNING one,
 * and the catch-up rebuilds them from the catalog under the new rule; G01's user sidecars are not gated; the stale notice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WifiOnlyConstraintTest {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val call = "20261128_100000.000+0200_out_123.ogg"
    private lateinit var wm: WorkManager

    @Before
    fun setUp() {
        wm = workManager.start()
        Robolectric.setupContentProvider(DriveSweepHarness.Source::class.java, DriveSweepHarness.SOURCE)
        prefs.setRecordingFolderUri(DriveSweepHarness.sourceTree)
        prefs.setDriveFolderUri(DriveSweepHarness.driveTree)
        prefs.setStorageTarget(StorageTarget.BOTH)
        prefs.setSyncScheduleMode(SyncScheduleMode.IMMEDIATE)
        prefs.setDriveWifiOnly(false)
    }

    private fun copyNetwork(): NetworkType =
        wm.getWorkInfosByTag(StorageRouter.COPY_TAG).get().single { it.state == WorkInfo.State.ENQUEUED }.constraints.requiredNetworkType

    @Test
    fun `T6 - the after-call copy waits for NOT_ROAMING when off and UNMETERED when on`() {
        StorageRouter.route(context, DriveSweepHarness.deviceUri(call), call, "audio/ogg")
        assertEquals(NetworkType.NOT_ROAMING, copyNetwork())
        wm.cancelAllWork().result.get()
        prefs.setDriveWifiOnly(true)
        StorageRouter.route(context, DriveSweepHarness.deviceUri(call), call, "audio/ogg")
        assertEquals(NetworkType.UNMETERED, copyNetwork())
    }

    @Test
    fun `T6 - the sweep waits for UNMETERED when on, and the rule changes its signature`() {
        prefs.setSyncScheduleMode(SyncScheduleMode.DAILY)
        SyncScheduler.apply(context)
        val off = wm.getWorkInfosForUniqueWork(SyncScheduler.WORK_NAME).get().single { !it.state.isFinished }
        assertEquals(NetworkType.NOT_ROAMING, off.constraints.requiredNetworkType)
        assertEquals("the default keeps 2.5.1's signature (nothing reschedules on update)", "net-connected", DriveNetworkRule.signature(context))
        prefs.setDriveWifiOnly(true)
        SyncScheduler.apply(context)
        val on = wm.getWorkInfosForUniqueWork(SyncScheduler.WORK_NAME).get().single { !it.state.isFinished }
        assertEquals(NetworkType.UNMETERED, on.constraints.requiredNetworkType)
        assertNotEquals("a fresh request", off.id, on.id)
    }

    @Test
    fun `the requeue cancels only ENQUEUED copies and the catch-up rebuilds them from the catalog under the new rule`() = runBlocking<Unit> {
        DriveSweepHarness.files[call] = 50_000L
        RecordingCatalog.recordLocal(context, call, DriveSweepHarness.deviceUri(call), 50_000L, 1_000L, RecordingOrigin.RECORDED)
        StorageRouter.route(context, DriveSweepHarness.deviceUri(call), call, "audio/ogg")
        val enqueued = wm.getWorkInfosByTag(StorageRouter.COPY_TAG).get().single()
        val running = WorkInfo(UUID.randomUUID(), WorkInfo.State.RUNNING, setOf(StorageRouter.COPY_TAG), Data.EMPTY, Data.EMPTY, 0, 0)
        assertEquals("a RUNNING copy is left to finish", listOf(enqueued.id), DriveCopyRequeue.idsToCancel(listOf(enqueued, running)))
        prefs.setDriveWifiOnly(true)
        DriveCopyRequeue.applyNetwork(context)
        assertEquals(WorkInfo.State.CANCELLED, wm.getWorkInfoById(enqueued.id).get()!!.state)
        // The catch-up asked by the requeue (minAge 0, no back-off) queues the call again, now waiting for unmetered Wi-Fi.
        val r = DriveCatchUp.run(context, System.currentTimeMillis(), 0L, ignoreBackoff = true)!!
        assertEquals(1, r.requeued)
        assertEquals(NetworkType.UNMETERED, copyNetwork())
    }

    @Test
    fun `G01's user sidecars are not gated by the setting`() {
        prefs.setDriveWifiOnly(true)
        com.baba.callvault.data.userdata.UserDataStore.requestWrite(context)
        val infos = wm.getWorkInfosForUniqueWork(com.baba.callvault.data.userdata.UserDataStore.SIDECAR_WORK).get()
        assertTrue(infos.isNotEmpty())
        infos.forEach { assertNotEquals(NetworkType.UNMETERED, it.constraints.requiredNetworkType) }
    }

    @Test
    fun `the stale notice counts the waiting calls only while no unmetered network was seen since the oldest`() {
        val rows = listOf(
            RecordingEntry("a.ogg", localUri = "u1", lastModified = 100L, origin = RecordingOrigin.RECORDED),
            RecordingEntry("b.ogg", localUri = "u2", lastModified = 200L, origin = RecordingOrigin.RECORDED),
            RecordingEntry("c.ogg", localUri = "u3", driveUri = "d", lastModified = 50L, origin = RecordingOrigin.RECORDED),
        )
        val t5 = FileOwnership.of(rows.associate { it.displayName to it.origin }, emptySet(), "{date}")
        val i = SyncScheduleMode.IMMEDIATE
        assertEquals(2, DriveWifiWait.waitingCount(true, StorageTarget.BOTH, i, null, unmeteredSeenAt = 99L, rows = rows, ownership = t5, held = emptySet()))
        assertEquals(0, DriveWifiWait.waitingCount(true, StorageTarget.BOTH, i, null, unmeteredSeenAt = 150L, rows = rows, ownership = t5, held = emptySet()))
        assertEquals(0, DriveWifiWait.waitingCount(false, StorageTarget.BOTH, i, null, unmeteredSeenAt = 0L, rows = rows, ownership = t5, held = emptySet()))
    }
}
