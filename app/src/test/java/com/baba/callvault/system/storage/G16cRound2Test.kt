/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.recordings.DrivePresencePass
import com.baba.callvault.data.recordings.OwnPublishLedger
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.storage.DriveCopyProtocol.ProofMode
import com.baba.callvault.system.storage.DriveCopyProtocol.Verify
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Calendar

/**
 * G16-C round 2 (rv-g16c-r1-general C1, H1, M1-M3 and the LOWs that change behaviour), through the production wiring where one exists.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class G16cRound2Test {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val hour = 3_600_000L
    private val day = 24 * hour
    private val call = "20261101_100000.000+0200_out_123.ogg"
    private val size = 50_000L
    private lateinit var wm: WorkManager

    /** A device side whose key, size and time always match, recording deletes. */
    private class Device : MoveProof.DeviceSide {
        val deleted = ArrayList<android.net.Uri>()
        override fun key(uri: android.net.Uri, size: Long, mode: ProofMode) = "key"
        override fun reRead(uri: android.net.Uri) = 50_000L to 1_000L
        override fun delete(uri: android.net.Uri, name: String): Boolean { deleted += uri; return true }
    }

    @Before
    fun setUp() {
        wm = workManager.start()
        DriveSweepHarness.reset()
        Robolectric.setupContentProvider(DriveSweepHarness.Source::class.java, DriveSweepHarness.SOURCE)
        prefs.setRecordingFolderUri(DriveSweepHarness.sourceTree)
        prefs.setDriveFolderUri(DriveSweepHarness.driveTree)
        prefs.setStorageTarget(StorageTarget.DRIVE)
        prefs.setDriveWifiOnly(false)
        AfterCallPendingSeam.binding = AfterCallPendingSeam.DEFAULT
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        SyncSweepWorker.copierFactory = null
        SyncSweepWorker.proofNetworkForTest = null
        SyncSweepWorker.proofDeviceForTest = null
        DriveCatchUp.copierFactory = null
        DriveCatchUp.deviceForTest = null
        DriveCatchUp.networkForTest = null
        OwnPublishLedger.file(context).delete()
    }

    private suspend fun catalogue(name: String, lastModified: Long, seenAt: Long) {
        DriveSweepHarness.files[name] = size
        RecordingCatalog.recordLocal(context, name, DriveSweepHarness.deviceUri(name), size, lastModified, RecordingOrigin.RECORDED)
        RecordingCatalog.markDrive(context, name, DriveSweepHarness.driveUri(name), size, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        RecordingDatabase.get(context).recordingDao().setSeenEqualIfNull(listOf(name), seenAt)
    }

    // ---- C1: every GONE goes through ONE upload, no lookup, never a delete ----

    @Test
    fun `C1 - Immediate Drive-only, a lying Drive entry with an equal size, catch-up GONE - the phone copy is kept and a fresh upload happens`() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        prefs.setSyncScheduleMode(SyncScheduleMode.IMMEDIATE)
        catalogue(call, now - 30 * day, now - 30 * hour)
        val device = Device()
        val copier = DriveSweepHarness.Copier(drive = linkedMapOf(call to size), verify = { Verify.GONE }).apply { lyingEntry = true }
        DriveCatchUp.copierFactory = { copier }
        DriveCatchUp.deviceForTest = device
        DriveCatchUp.networkForTest = { DrivePresencePass.Network(true, true) }

        DriveCatchUp.run(context, now, DriveCatchUp.DEFAULT_MIN_AGE_MS, ignoreBackoff = false)

        assertTrue("the phone copy is kept", device.deleted.isEmpty() && call in DriveSweepHarness.files)
        val upload = copier.copyRequests.single { it.name == call }
        assertFalse("no name lookup", upload.lookup)
        assertNull("no existing copy", upload.existing)
        assertTrue("no after-call copy (lookup + delete) was queued", wm.getWorkInfosForUniqueWork(StorageRouter.copyWorkName(call)).get().isEmpty())
        assertEquals(RecordingDatabase.get(context).recordingDao().findByName(call)!!.localUri, DriveSweepHarness.deviceUri(call).toString())
    }

    @Test
    fun `C1 - the sweep's GONE goes through the same upload (L5 wiring)`() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        prefs.setSyncScheduleMode(SyncScheduleMode.DAILY)
        catalogue(call, now - 30 * day, now - 30 * hour)
        val device = Device()
        val copier = DriveSweepHarness.Copier(drive = linkedMapOf(call to size), verify = { Verify.GONE }).apply { lyingEntry = true }
        SyncSweepWorker.copierFactory = { copier }
        SyncSweepWorker.proofNetworkForTest = { DrivePresencePass.Network(true, true) }
        SyncSweepWorker.proofDeviceForTest = device
        TestListenableWorkerBuilder<SyncSweepWorker>(context).build().doWork()
        assertTrue(device.deleted.isEmpty() && call in DriveSweepHarness.files)
        val upload = copier.copyRequests.single { it.name == call }
        assertFalse(upload.lookup)
        assertNull(upload.existing)
    }

    @Test
    fun `C1 - the shared upload stamps nothing when the copier says already there`() = runBlocking<Unit> {
        catalogue(call, 1L, 1L)
        val before = RecordingDatabase.get(context).recordingDao().findByName(call)!!.driveUri
        val c = MoveProof.Candidate(call, DriveSweepHarness.deviceUri(call), size, 1L, DriveSweepHarness.driveUri(call), size, 1L)
        val liar = object : DriveCopier {
            override val where = "liar"
            override suspend fun call(what: Int, data: android.os.Bundle, timeoutMs: Long) = DriveCopyClient.Outcome.Reply(
                DriveCopyProtocol.copyReply(SafHelper.CopyResult.AlreadyPresent(DriveSweepHarness.driveUri("other")), CopyTimings(), size, call),
            )
            override fun close() = Unit
        }
        assertFalse(GoneUpload.upload(context, liar, c, DriveSweepHarness.driveTree) {})
        assertEquals(before, RecordingDatabase.get(context).recordingDao().findByName(call)!!.driveUri)
    }

    // ---- H1 / M2: the Wi-Fi notice only for copies that are due now and blocked, withdrawn when they go ----

    private fun rows(vararg times: Long) = times.mapIndexed { i, t -> RecordingEntry("n$i.ogg", localUri = "u$i", lastModified = t, origin = RecordingOrigin.RECORDED) }
    private fun t5(r: List<RecordingEntry>) = FileOwnership.of(r.associate { it.displayName to it.origin }, emptySet(), "{date}")

    @Test
    fun `H1 - Daily - a call newer than the last scheduled time is not waiting for Wi-Fi, an older one is while no sweep ran since`() {
        val lastDue = 10_000L
        val r = rows(9_000L, 12_000L)
        val d = SyncScheduleMode.DAILY
        assertEquals(1, DriveWifiWait.waitingCount(true, StorageTarget.BOTH, d, lastDue, unmeteredSeenAt = 5_000L, rows = r, ownership = t5(r), held = emptySet()))
        assertEquals("a sweep started since the due time", 0, DriveWifiWait.waitingCount(true, StorageTarget.BOTH, d, lastDue, 11_000L, r, t5(r), emptySet()))
        val fresh = rows(12_000L)
        assertEquals("only calls after the due time: waiting for the schedule", 0, DriveWifiWait.waitingCount(true, StorageTarget.BOTH, d, lastDue, 0L, fresh, t5(fresh), emptySet()))
        assertEquals("held calls never count", 0, DriveWifiWait.waitingCount(true, StorageTarget.BOTH, SyncScheduleMode.IMMEDIATE, null, 0L, r, t5(r), setOf("n0.ogg", "n1.ogg")))
        assertEquals(2, DriveWifiWait.waitingCount(true, StorageTarget.BOTH, SyncScheduleMode.IMMEDIATE, null, 0L, r, t5(r), emptySet()))
    }

    @Test
    fun `H1 - the last scheduled time for Daily and Weekly`() {
        val c = Calendar.getInstance().apply { set(2026, Calendar.NOVEMBER, 28, 12, 0, 0); set(Calendar.MILLISECOND, 0) } // a Saturday, noon
        val now = c.timeInMillis
        val daily = DriveWifiWait.lastScheduledAt(SyncScheduleMode.DAILY, 14, 0, 0, now)!!
        assertEquals("yesterday 14:00", now - 22 * hour, daily)
        val weekly = DriveWifiWait.lastScheduledAt(SyncScheduleMode.WEEKLY, 10, 0, Calendar.SATURDAY, now)!!
        assertEquals("today 10:00", now - 2 * hour, weekly)
        val weeklyLater = DriveWifiWait.lastScheduledAt(SyncScheduleMode.WEEKLY, 14, 0, Calendar.SATURDAY, now)!!
        assertEquals("a week ago", now - 7 * day + 2 * hour, weeklyLater)
        assertNull(DriveWifiWait.lastScheduledAt(SyncScheduleMode.IMMEDIATE, 14, 0, 0, now))
    }

    private fun wifiNotices(): Int = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.size

    @Test
    fun `H1 and M2 - Daily on Wi-Fi after a call - no notice, Immediate blocked - notice, withdrawn once a copy ran and when the setting goes off`() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        prefs.setStorageTarget(StorageTarget.BOTH)
        prefs.setDriveWifiOnly(true)
        prefs.setUnmeteredSeenAt(now - 2 * day)
        DriveSweepHarness.files[call] = size
        RecordingCatalog.recordLocal(context, call, DriveSweepHarness.deviceUri(call), size, now - hour, RecordingOrigin.RECORDED)
        prefs.setSyncScheduleMode(SyncScheduleMode.DAILY)
        prefs.setSyncTimeHour(Calendar.getInstance().apply { timeInMillis = now - 3 * hour }.get(Calendar.HOUR_OF_DAY))
        DriveWifiWait.check(context, now)
        assertEquals("Daily: the call waits for its scheduled time, not for Wi-Fi", 0, wifiNotices())
        prefs.setSyncScheduleMode(SyncScheduleMode.IMMEDIATE)
        DriveWifiWait.check(context, now)
        assertEquals(1, wifiNotices())
        prefs.setUnmeteredSeenAt(now) // a copy worker started on unmetered Wi-Fi
        DriveWifiWait.check(context, now)
        assertEquals("withdrawn after the copy ran", 0, wifiNotices())
        prefs.setUnmeteredSeenAt(0L)
        DriveWifiWait.check(context, now)
        assertEquals(1, wifiNotices())
        prefs.setDriveWifiOnly(false)
        DriveWifiWait.check(context, now)
        assertEquals("withdrawn when the setting goes off", 0, wifiNotices())
    }

    // ---- M1: the requeue leaves sidecar copies queued ----

    @Test
    fun `M1 - the Wi-Fi requeue cancels the queued audio copy but leaves the sidecar copy of a recording already in Drive`() {
        prefs.setStorageTarget(StorageTarget.BOTH)
        prefs.setSyncScheduleMode(SyncScheduleMode.IMMEDIATE)
        prefs.setWriteMetadataFileEnabled(true)
        StorageRouter.route(context, DriveSweepHarness.deviceUri(call), call, "audio/ogg")
        val json = call.removeSuffix(".ogg") + ".json"
        StorageRouter.routeSidecarUri(context, call, json, DriveSweepHarness.deviceUri(json), "application/json", fromCatchUp = false)
        val sidecar = wm.getWorkInfosForUniqueWork(StorageRouter.copyWorkName(json)).get().single()
        val audio = wm.getWorkInfosForUniqueWork(StorageRouter.copyWorkName(call)).get().single()
        assertTrue(StorageRouter.SIDECAR_TAG in sidecar.tags)
        prefs.setDriveWifiOnly(true)
        DriveCopyRequeue.applyNetwork(context)
        assertEquals(WorkInfo.State.CANCELLED, wm.getWorkInfoById(audio.id).get()!!.state)
        assertEquals(WorkInfo.State.ENQUEUED, wm.getWorkInfoById(sidecar.id).get()!!.state)
    }

    // ---- M3: a later runNow with weaker flags never replaces the requeue's ----

    @Test
    fun `M3 - Upload again after the Wi-Fi requeue keeps the requeue's ignore-back-off catch-up, and itself ignores back-off`() {
        prefs.setSyncScheduleMode(SyncScheduleMode.IMMEDIATE)
        DriveCatchUpWorker.runNow(context, minAgeMs = 0L, ignoreBackoff = true)
        val requeue = wm.getWorkInfosForUniqueWork(DriveCatchUpWorker.nowWorkName(0L, true)).get().single()
        DriveCatchUpWorker.runNow(context, minAgeMs = DriveCatchUp.DEFAULT_MIN_AGE_MS, ignoreBackoff = false)
        assertEquals(WorkInfo.State.ENQUEUED, wm.getWorkInfoById(requeue.id).get()!!.state)
        runBlocking { DriveUploadAgain.run(context, DriveUploadAgain.Snapshot(0, 0L)) } // nothing to clear: no run
        RecordingDatabase.get(context).recordingDao().let { dao ->
            runBlocking {
                dao.upsert(RecordingEntry(call, localUri = "u", lastModified = 1L, driveGoneAt = 5L, origin = RecordingOrigin.RECORDED))
                DriveUploadAgain.run(context, DriveUploadAgain.Snapshot(1, 10L))
            }
        }
        val infos = wm.getWorkInfosForUniqueWork(DriveCatchUpWorker.nowWorkName(0L, true)).get().filter { !it.state.isFinished }
        assertEquals("one pending catch-up that ignores back-off", 1, infos.size)
    }

    // ---- LOWs that change behaviour ----

    @Test
    fun `L1 - the catch-up never queues a no-audio stub`() {
        val stub = RecordingEntry(call, localUri = "u", localSizeBytes = 100L, lastModified = 1L, origin = RecordingOrigin.RECORDED)
        val pick = DriveCatchUp.select(listOf(stub), t5(listOf(stub)), emptySet(), emptySet(), emptyMap(), now = 10 * day, minAgeMs = 0L, ignoreBackoff = false)
        assertTrue(pick.queue.isEmpty())
    }

    @Test
    fun `L4 - a new Drive copy forgets the first sighting`() = runBlocking<Unit> {
        catalogue(call, 1L, 5L)
        val dao = RecordingDatabase.get(context).recordingDao()
        dao.setDrive(call, DriveSweepHarness.driveUri(call).toString(), size + 1)
        assertEquals("the same copy keeps it", 5L, dao.findByName(call)!!.driveSeenEqualAt)
        dao.setDrive(call, "content://drive/other", size)
        assertNull(dao.findByName(call)!!.driveSeenEqualAt)
    }

    @Test
    fun `Kotlin L1 - a torn last ledger line does not swallow the next entry`() {
        OwnPublishLedger.file(context).writeText("abc") // a torn line with no newline
        assertTrue(OwnPublishLedger.append(context, call, RecordingOrigin.RECORDED, "content://dev/x"))
        val read = OwnPublishLedger.read(context)!!
        assertEquals(listOf("content://dev/x"), read.entries.map { it.uri })
        assertEquals(1, read.unreadable)
    }

    @Test
    fun `L2 - Upload again in Daily or Weekly says it waits for the next scheduled backup`() {
        assertTrue(com.baba.callvault.ui.screens.DriveRowsRules.uploadAgainWaitsForSchedule(SyncScheduleMode.DAILY))
        assertFalse(com.baba.callvault.ui.screens.DriveRowsRules.uploadAgainWaitsForSchedule(SyncScheduleMode.IMMEDIATE))
    }
}
