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
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16 §4.4 (M5), `DriveCatchUpTest` of §7: the catch-up runs in Immediate mode only; it re-queues an own call with a device copy and no
 * Drive copy as ONE unique copy tagged `cv_drive_copy`; a call marked deleted in Drive is skipped, here AND in the Daily/Weekly sweep; a
 * name that keeps failing backs off 1, 3, 7, then 30 days; the give-up notice is posted once per episode; foreign files are never queued.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DriveCatchUpTest {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val day = 24 * 60 * 60_000L
    private var now = 1_800_000_000_000L
    private val call = "20261128_100000.000+0200_out_123.ogg"
    private val gone = "20261128_090000.000+0200_in_456.ogg"
    private val foreign = "memo-from-another-app.ogg"
    private lateinit var wm: WorkManager

    @Before
    fun setUp() {
        wm = workManager.start()
        DriveSweepHarness.reset()
        Robolectric.setupContentProvider(DriveSweepHarness.Source::class.java, DriveSweepHarness.SOURCE)
        prefs.setRecordingFolderUri(DriveSweepHarness.sourceTree)
        prefs.setDriveFolderUri(DriveSweepHarness.driveTree)
        prefs.setStorageTarget(StorageTarget.BOTH)
        prefs.setSyncScheduleMode(SyncScheduleMode.IMMEDIATE)
    }

    @After
    fun tearDown() {
        SyncSweepWorker.copierFactory = null
    }

    private suspend fun catalogue(name: String, origin: RecordingOrigin) {
        DriveSweepHarness.files[name] = 50_000L
        RecordingCatalog.recordLocal(context, name, DriveSweepHarness.deviceUri(name), 50_000L, now - 2 * day, origin)
    }

    /** Marks [name] deleted in Drive the way the presence pass does (a Drive reference, then the second listed GONE). */
    private suspend fun markDeleted(name: String) {
        val dao = RecordingDatabase.get(context).recordingDao()
        dao.setDrive(name, "content://drive/x-$name", 50_000L)
        assertEquals(1, dao.dropDriveAsGone(name, "content://drive/x-$name", now - day))
    }

    private fun queuedCopies(): List<WorkInfo> = wm.getWorkInfosByTag(StorageRouter.COPY_TAG).get().filter { it.state == WorkInfo.State.ENQUEUED }

    @Test
    fun `Immediate only - a Daily schedule queues nothing`() = runBlocking<Unit> {
        prefs.setSyncScheduleMode(SyncScheduleMode.DAILY)
        catalogue(call, RecordingOrigin.RECORDED)
        val r = DriveCatchUp.run(context, now, DriveCatchUp.DEFAULT_MIN_AGE_MS, ignoreBackoff = false)!!
        assertEquals(0, r.requeued)
        assertTrue(queuedCopies().isEmpty())
    }

    @Test
    fun `an own call is queued once under its unique name, a marked or foreign one is not, the line counts it`() = runBlocking<Unit> {
        catalogue(call, RecordingOrigin.RECORDED)
        catalogue(gone, RecordingOrigin.RECORDED)
        markDeleted(gone)
        catalogue(foreign, RecordingOrigin.FOUND)
        val r = DriveCatchUp.run(context, now, DriveCatchUp.DEFAULT_MIN_AGE_MS, ignoreBackoff = false)!!
        assertEquals(DriveCatchUp.Report(requeued = 1, backoff = 0, goneByUser = 1), r)
        val copies = queuedCopies()
        assertEquals(1, copies.size)
        assertEquals(1, wm.getWorkInfosForUniqueWork(StorageRouter.copyWorkName(call)).get().size)
        // A second request for the same name (the call end's own copy, or another catch-up) is KEPT, not doubled.
        StorageRouter.route(context, DriveSweepHarness.deviceUri(call), call, "audio/ogg")
        assertEquals(1, queuedCopies().size)
        assertTrue(UsbDebuggingEvents.readForReport(context).orEmpty().contains("drive catch-up: requeued=1 backoff=0 gone_by_user=1"))
    }

    @Test
    fun `a name that keeps failing backs off 1, 3, 7, then 30 days`() = runBlocking<Unit> {
        catalogue(call, RecordingOrigin.RECORDED)
        val dao = RecordingDatabase.get(context).driveCatchUpDao()
        val waits = ArrayList<Long>()
        repeat(5) {
            val r = DriveCatchUp.run(context, now, DriveCatchUp.DEFAULT_MIN_AGE_MS, ignoreBackoff = false)!!
            assertEquals("attempt ${it + 1} queues it", 1, r.requeued)
            val row = dao.find(call)!!
            assertEquals(it + 1, row.attempts)
            waits += (row.nextAt - now) / day
            // Inside the wait: counted as back-off, not queued.
            val inside = DriveCatchUp.run(context, row.nextAt - 1, DriveCatchUp.DEFAULT_MIN_AGE_MS, ignoreBackoff = false)!!
            assertEquals(0, inside.requeued)
            assertEquals(1, inside.backoff)
            now = row.nextAt
            wm.cancelAllWork().result.get() // the copy "failed": nothing queued is left for KEEP to keep
        }
        assertEquals(listOf(1L, 3L, 7L, 30L, 30L), waits)
        assertEquals("ignoreBackoff (the Wi-Fi requeue) queues it anyway", 1,
            DriveCatchUp.run(context, now - 1, 0L, ignoreBackoff = true)!!.requeued)
    }

    @Test
    fun `a Drive copy appearing ends the episode`() = runBlocking<Unit> {
        catalogue(call, RecordingOrigin.RECORDED)
        DriveCatchUp.run(context, now, DriveCatchUp.DEFAULT_MIN_AGE_MS, ignoreBackoff = false)
        RecordingCatalog.markDrive(context, call, android.net.Uri.parse("content://drive/x"), 50_000L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        DriveCatchUp.run(context, now + day, DriveCatchUp.DEFAULT_MIN_AGE_MS, ignoreBackoff = false)
        assertEquals(null, RecordingDatabase.get(context).driveCatchUpDao().find(call))
    }

    @Test
    fun `one give-up notice per name per episode`() = runBlocking<Unit> {
        catalogue(call, RecordingOrigin.RECORDED)
        DriveCatchUp.run(context, now, DriveCatchUp.DEFAULT_MIN_AGE_MS, ignoreBackoff = false)
        assertTrue("the first catch-up give-up may notify", RecordingCopyWorker.mayPostGiveUpNotice(context, call, fromCatchUp = true, now))
        assertFalse("the episode's second may not", RecordingCopyWorker.mayPostGiveUpNotice(context, call, fromCatchUp = true, now + day))
        assertTrue("an after-call copy's give-up is not the catch-up's", RecordingCopyWorker.mayPostGiveUpNotice(context, call, fromCatchUp = false, now))
    }

    @Test
    fun `the Daily sweep skips a call marked deleted in Drive too`() = runBlocking<Unit> {
        prefs.setSyncScheduleMode(SyncScheduleMode.DAILY)
        catalogue(call, RecordingOrigin.RECORDED)
        catalogue(gone, RecordingOrigin.RECORDED)
        markDeleted(gone)
        val copier = DriveSweepHarness.Copier()
        SyncSweepWorker.copierFactory = { copier }
        TestListenableWorkerBuilder<SyncSweepWorker>(context).build().doWork()
        assertEquals(listOf(call), copier.copies)
    }
}
