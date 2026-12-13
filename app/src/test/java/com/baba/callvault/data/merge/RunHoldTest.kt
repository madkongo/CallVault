/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.DriveCatalogRepair
import com.baba.callvault.data.recordings.OwnPublishDrain
import com.baba.callvault.data.recordings.OwnPublishLedger
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.system.storage.UploadLeases
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.ui.common.UnMergeParked
import com.baba.callvault.utils.safelog.SafeLine
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * BabApps #582, the hold itself (D1 to D5, D13, D15, D17): the run journal on disk is what holds a call, the merge guard reads it once per
 * process and keeps a mirror, an unreadable or damaged journal never frees a call, and an upload lease lets only its own stamp through a
 * claim that is still draining. Each test names its T-number from the design.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RunHoldTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private val lines = CopyOnWriteArrayList<String>()
    private var clock = 1_000_000L
    private val x = "20260901_143200.001+0300_out_5551234.m4a"
    private val y = "20260902_101010.000+0300_in_5559876.m4a"
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val journals get() = File(context.filesDir, RunJournal.FOLDER)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TestHolds.reset()
        mockkObject(CallEndLog)
        every { CallEndLog.record(any(), any()) } answers { lines += secondArg<SafeLine>().render() }
        MergeGuard.now = { clock }
        UploadLeases.now = { clock }
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        MergeGuard.listFolder = { it.listFiles() }
        MergeGuard.readFile = { it.readText() }
        MergeGuard.now = { android.os.SystemClock.elapsedRealtime() }
        MergeGuard.onRecovered = { com.baba.callvault.system.storage.DriveCatchUpWorker.runNow(it) }
        UploadLeases.now = { android.os.SystemClock.elapsedRealtime() }
        RunRoute.cancelCopy = { c, name -> androidx.work.WorkManager.getInstance(c).cancelUniqueWork(StorageRouter.copyWorkName(name)) }
        journals.deleteRecursively()
        TestHolds.reset()
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
    }

    private fun journal(kind: RunJournal.Kind, key: String, vararg names: String, step: RunJournal.Step = RunJournal.Step.CLAIMED) =
        RunJournal.Journal(kind, key, step, names.map { RunJournal.Named(if (it == key) RunJournal.Role.OUTPUT else RunJournal.Role.INPUT, it) })

    // ---- T24, T51: what is on disk decides, from the first question ----

    @Test
    fun `T24 a journal left on disk holds its calls at the first question of a new process`() = runBlocking {
        RunJournal.write(context.filesDir, journal(RunJournal.Kind.MERGE, y, y, x))
        MergeGuard.resetForTest() // a new process: nothing in memory

        assertEquals(MergeGuard.Verdict.HELD, MergeGuard.verdict(context, x))
        assertEquals(MergeGuard.Verdict.FREE, MergeGuard.verdict(context, "other.m4a"))
    }

    @Test
    fun `T51 with no journal folder at all every call is free and nothing is told`() = runBlocking {
        assertFalse(journals.exists())

        assertEquals(MergeGuard.Verdict.FREE, MergeGuard.verdict(context, x))
        assertFalse(MergeGuard.refuse(context, x, MergeGuard.Act.DELETE))
        assertFalse(MergeGuard.unreadable.value)
        assertTrue("$lines", lines.none { it.contains("cannot be read") })
    }

    // ---- T25, T34, T54: an unreadable folder holds everything, is told after 10 minutes, and recovers ----

    @Test
    fun `T25 T34 T54 an unlistable journal folder holds every call, is told after ten minutes, and the recovery is told once with one catch-up`() = runBlocking {
        journals.mkdirs()
        var kicks = 0
        MergeGuard.onRecovered = { kicks++ }
        MergeGuard.listFolder = { null }

        assertEquals(MergeGuard.Verdict.UNKNOWN, MergeGuard.verdict(context, x))
        assertTrue("unknown is never free", MergeGuard.refuse(context, x, MergeGuard.Act.DELETE))
        clock += 9 * 60_000L
        assertEquals(MergeGuard.Verdict.UNKNOWN, MergeGuard.verdict(context, x))
        assertFalse("not told before ten minutes", MergeGuard.unreadable.value)
        clock += 60_000L
        assertEquals(MergeGuard.Verdict.UNKNOWN, MergeGuard.verdict(context, x))
        assertTrue(MergeGuard.unreadable.value)
        assertEquals("$lines", 1, lines.count { it.contains("cannot be read for 10 min") })

        MergeGuard.listFolder = { it.listFiles() }
        clock += MergeGuard.RETRY_MS
        assertEquals(MergeGuard.Verdict.FREE, MergeGuard.verdict(context, x))
        assertFalse(MergeGuard.unreadable.value)
        assertEquals("$lines", 1, lines.count { it.contains("can be read again after 10 min") })
        assertEquals("one catch-up kick for what was held meanwhile", 1, kicks)
    }

    @Test
    fun `T25 a user delete while the journals cannot be read deletes nothing and is told as failed, not as held`() = runBlocking {
        journals.mkdirs()
        val file = File(context.filesDir, x).apply { writeBytes(ByteArray(10)) }
        RecordingCatalog.recordLocal(context, x, Uri.fromFile(file), 10L, 1_000L, origin = RecordingOrigin.RECORDED)
        MergeGuard.listFolder = { null }

        val outcome = RecordingDeleter.deleteCopies(context, listOf(Uri.fromFile(file)))

        assertFalse(outcome.deleted)
        assertTrue("unknown is a failure, never a silent success", outcome.failed)
        assertTrue("and never called held", outcome.held.isEmpty())
        assertTrue(file.exists())
        assertNotNull(dao.findByName(x))
    }

    // ---- T35, T36, T52: damaged, temporary and briefly unreadable files ----

    @Test
    fun `T35 a journal with no header is set aside, its names stay held across a restart, and Stop frees them`() = runBlocking {
        journals.mkdirs()
        val damaged = File(journals, "merge-0123456789abcdef01234567.tsv")
        damaged.writeText("#name\tinput\t$x\n#name\tinput\t$y\n")

        assertEquals(MergeGuard.Verdict.HELD, MergeGuard.verdict(context, x))
        val bad = File(journals, damaged.name + RunJournal.BAD_SUFFIX)
        assertTrue("renamed aside, never deleted", bad.isFile && !damaged.exists())
        assertTrue("$lines", lines.any { it.contains("without a header was set aside") })
        MergeGuard.resetForTest() // a restart
        assertEquals(MergeGuard.Verdict.HELD, MergeGuard.verdict(context, y))
        assertEquals(listOf(UnMergeParked.Row.DAMAGED), UnMergeParked.list(context).map { it.row })

        com.baba.callvault.ui.common.RunStop.stopDamaged(context, bad.name)

        assertFalse(bad.exists())
        assertEquals(MergeGuard.Verdict.FREE, MergeGuard.verdict(context, x))
        assertEquals(MergeGuard.Verdict.FREE, MergeGuard.verdict(context, y))
    }

    @Test
    fun `T36 a half-written journal is no hold`() = runBlocking {
        journals.mkdirs()
        File(journals, RunJournal.fileNameOf(RunJournal.Kind.MERGE, y) + RunJournal.TEMP_SUFFIX)
            .writeText(RunJournal.render(journal(RunJournal.Kind.MERGE, y, y, x)))

        assertEquals(MergeGuard.Verdict.FREE, MergeGuard.verdict(context, x))
    }

    @Test
    fun `T52 a read that throws once makes nothing damaged, and the next load holds the names`() = runBlocking {
        RunJournal.write(context.filesDir, journal(RunJournal.Kind.MERGE, y, y, x))
        MergeGuard.resetForTest()
        var throws = 1
        MergeGuard.readFile = { f -> if (throws-- > 0) throw IOException("busy") else f.readText() }

        assertEquals(MergeGuard.Verdict.UNKNOWN, MergeGuard.verdict(context, x))
        assertTrue("nothing set aside", journals.listFiles().orEmpty().none { it.name.endsWith(RunJournal.BAD_SUFFIX) })
        clock += MergeGuard.RETRY_MS
        assertEquals(MergeGuard.Verdict.HELD, MergeGuard.verdict(context, x))
    }

    // ---- T13, T21: same base name, and a held line that stays quiet ----

    @Test
    fun `T13 a held call holds its sidecars by base name, and nothing else`() = runBlocking {
        TestHolds.hold(context, listOf(x))

        assertEquals(MergeGuard.Verdict.HELD, MergeGuard.verdict(context, x.substringBeforeLast('.') + ".md"))
        assertEquals(MergeGuard.Verdict.HELD, MergeGuard.verdict(context, x.substringBeforeLast('.') + ".json"))
        assertEquals(MergeGuard.Verdict.FREE, MergeGuard.verdict(context, y.substringBeforeLast('.') + ".md"))
    }

    @Test
    fun `T21 a hundred refusals in ten minutes write one line, and the next one says how many it left out`() = runBlocking {
        TestHolds.hold(context, listOf(x))

        repeat(100) { MergeGuard.refuse(context, x, MergeGuard.Act.RESCAN) }
        assertEquals("$lines", 1, lines.count { it.contains("skipped: a merge or un-merge holds") })
        clock += MergeGuard.HELD_LINE_WINDOW_MS
        MergeGuard.refuse(context, x, MergeGuard.Act.RESCAN)

        assertEquals(2, lines.count { it.contains("skipped: a merge or un-merge holds") })
        assertTrue("$lines", lines.last { it.contains("skipped") }.contains("99 more"))
    }

    // ---- T4, T5, T6, T37, T40: upload leases ----

    @Test
    fun `T4 no lease is given on a held call, and a busy copy is queued again later each time`() = runBlocking {
        TestHolds.hold(context, listOf(x))

        assertNull(UploadLeases.acquire(context, x, 60_000L))
        assertNotNull(UploadLeases.acquire(context, y, 60_000L))
        assertEquals(listOf(5L, 30L, 120L, 360L, 360L), (0..4).map(StorageRouter::busyRequeueMinutes))
    }

    @Test
    fun `T5 a lease lets its own stamp through a draining claim, never its phone-copy delete, and nothing once the claim is active`() = runBlocking {
        val lease = UploadLeases.acquire(context, x, 60_000L)!!
        val claim = TestHolds.hold(context, listOf(x), draining = true)

        assertEquals(MergeGuard.Verdict.FREE, MergeGuard.verdict(context, x, MergeGuard.Act.STAMP, lease))
        assertEquals(MergeGuard.Verdict.HELD, MergeGuard.verdict(context, x, MergeGuard.Act.DEVICE_DELETE, lease))
        assertEquals("another caller's stamp is held", MergeGuard.Verdict.HELD, MergeGuard.verdict(context, x, MergeGuard.Act.STAMP))
        CallBusy.activate(claim)
        assertEquals(MergeGuard.Verdict.HELD, MergeGuard.verdict(context, x, MergeGuard.Act.STAMP, lease))
    }

    @Test
    fun `T40 a lease on a sidecar of the call holds up the drain, and no sidecar lease is given while the call is held`() = runTest {
        val sidecar = UploadLeases.acquire(context, x.substringBeforeLast('.') + ".md", 60_000L)!!

        assertFalse("the drain waits for the same base name", UploadLeases.awaitNone(context, listOf(x), maxMs = 3_000L))
        UploadLeases.release(sidecar)
        assertTrue(UploadLeases.awaitNone(context, listOf(x), maxMs = 3_000L))
        TestHolds.hold(context, listOf(x))
        assertNull(UploadLeases.acquire(context, x.substringBeforeLast('.') + ".json", 60_000L))
    }

    @Test
    fun `T6 T37 a lease past its deadline still holds up the drain, which gives up at two minutes and tells the overdue lease once`() = runTest {
        UploadLeases.acquire(context, x, 1_000L)!!
        clock += 5_000L // past its deadline, never released

        val drained = UploadLeases.awaitNone(context, listOf(x))

        assertFalse(drained)
        assertTrue("virtual time ran the whole two minutes", testScheduler.currentTime >= UploadLeases.LEASE_DRAIN_MAX_MS)
        assertEquals("$lines", 1, lines.count { it.contains("past its deadline") })
    }

    // ---- T17, T49, T18, T23: the claim ----

    private suspend fun row(name: String) =
        dao.upsert(RecordingEntry(name, localUri = "file:///x/$name", localSizeBytes = 10L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))

    @Test
    fun `T49 a folder document with the first free name is skipped for the next one`() = runBlocking {
        row(x); row(y)
        val stem = x.substringBeforeLast('.')
        val firstBump = MergeNaming.bumpedStem(stem, 1) + ".m4a"

        val held = (RunClaim.take(context, RunClaim.Request.Merge(listOf(x, y), setOf(firstBump))) as RunClaim.Taken.Ok).held

        assertEquals(MergeNaming.bumpedStem(stem, 2) + ".m4a", held.key)
        assertTrue(RunClaim.release(context, held, RunClaim.Release.CLEAR))
    }

    @Test
    fun `T17 when every bumped name is taken the merge is refused and no journal is left`() = runBlocking {
        row(x); row(y)
        val stem = x.substringBeforeLast('.')
        val taken = (1..999).mapTo(HashSet()) { MergeNaming.bumpedStem(stem, it) + ".m4a" }

        val taken2 = RunClaim.take(context, RunClaim.Request.Merge(listOf(x, y), taken))

        assertEquals(RunClaim.Taken.Refused(MergeFailure.NAME_UNAVAILABLE), taken2)
        assertTrue(journals.listFiles().orEmpty().none { it.name.endsWith(RunJournal.SUFFIX) })
        assertFalse(CallBusy.isBusy(x))
    }

    @Test
    fun `T23 a claim that cannot get the delete lock in thirty seconds is refused as busy deleting`() = runTest {
        val holder = launch { RecordingDeleter.withDeleteLock { delay(31_000L) } }
        testScheduler.runCurrent()

        val taken = RunClaim.take(context, RunClaim.Request.Merge(listOf(x, y), emptySet()))

        assertEquals(RunClaim.Taken.Refused(MergeFailure.BUSY_DELETING), taken)
        assertEquals(RunClaim.CLAIM_LOCK_WAIT_MS, testScheduler.currentTime)
        holder.join()
    }

    @Test
    fun `T12 retiring an original whose row is already gone deletes nothing and says so`() = runBlocking {
        assertEquals(MergeRetire.Retire.AlreadyGone, MergeRetire.deleteInputFiles(context, x))
        assertTrue("$lines", lines.any { it.contains("had no row any more") })
    }

    // ---- T7, T38: a hidden part and a merge output not yet kept are never shown ----

    @Test
    fun `T7 a Drive copy landing for a hidden merge part makes no row`() = runBlocking {
        RecordingDatabase.get(context).mergePartDao().insertAll(listOf(MergePartEntry(y, 1, x, 0, 10, 0L, 1_000_000L, 1L, 0L, 0L)))

        val result = RecordingCatalog.markDrive(context, x, Uri.parse("content://drive/document/$x"), 10L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)

        assertEquals(RecordingCatalog.StampResult.REFUSED_HIDDEN_PART, result)
        assertNull("the part stays hidden", dao.findByName(x))
        assertTrue("$lines", lines.any { it.contains("landed for a hidden merge part") })
        RecordingDatabase.get(context).mergePartDao().deleteParts(y)
    }

    @Test
    fun `T38 a merge output whose journal is below CATALOGUED is hidden from the lists`() = runBlocking {
        row(y)
        RunJournal.write(context.filesDir, journal(RunJournal.Kind.MERGE, y, y, x, step = RunJournal.Step.PUBLISHED))

        assertTrue(y in HiddenMergeParts.now(context))
        assertTrue(RecordingsRepository.visibleRows(context, listOf(dao.findByName(y)!!)).isEmpty())
        RunJournal.write(context.filesDir, journal(RunJournal.Kind.MERGE, y, y, x, step = RunJournal.Step.CATALOGUED))
        assertFalse(y in HiddenMergeParts.now(context))
        assertEquals(1, RecordingsRepository.visibleRows(context, listOf(dao.findByName(y)!!)).size)
    }

    // ---- T26: the card ----

    @Test
    fun `T26 the card lists a journal no live run holds and hides a live one`() = runBlocking {
        RunJournal.write(context.filesDir, journal(RunJournal.Kind.MERGE, y, y, x))
        val other = "20260903_090000.000+0300_out_5550000.m4a"
        TestHolds.hold(context, listOf(other), RunJournal.Kind.MERGE, key = other)

        val shown = UnMergeParked.list(context)

        assertEquals(listOf(y), shown.map { it.mergedName })
        assertEquals(UnMergeParked.Row.PENDING, shown.single().row)
        assertTrue("the live run's journal is still there", RunJournal.find(context.filesDir, RunJournal.Kind.MERGE, other) != null)
    }

    // ---- T22, T41: after the release ----

    @Test
    fun `T22 T41 after the release every released name's copy work is cancelled, the output is routed, a retired input is not`() = runBlocking {
        row(y); row(x)
        val cancelled = ArrayList<String>()
        RunRoute.cancelCopy = { _, name -> cancelled += name }
        mockkObject(StorageRouter)
        justRun { StorageRouter.route(any(), any(), any(), any()) }

        RunRoute.afterRelease(context, listOf(y, x), retired = setOf(x), first = listOf(y))

        assertEquals(listOf(y, x), cancelled)
        verify(exactly = 1) { StorageRouter.route(any(), any(), y, any()) }
        verify(exactly = 0) { StorageRouter.route(any(), any(), x, any()) }
    }

    @Test
    fun heldLedgerStaysPending() = runBlocking<Unit> {
        val uri = "content://dev/$x"
        val claim = TestHolds.hold(context, listOf(x))
        try {
            assertTrue(OwnPublishLedger.append(context, x, RecordingOrigin.RECORDED, uri))
            OwnPublishDrain.lookupForTest = { OwnPublishDrain.Doc.Found(x, 100, 1000) }
            assertEquals(1, OwnPublishDrain.drain(context).kept)
            assertNull(dao.findByName(x))
        } finally {
            TestHolds.release(context, claim)
            OwnPublishDrain.lookupForTest = null
            OwnPublishLedger.file(context).delete()
        }
    }

    @Test
    fun ledgerNeverOverwritesReplacement() = runBlocking<Unit> {
        val replacement = RecordingEntry(x, localUri = "content://dev/new", origin = RecordingOrigin.RECORDED)
        dao.upsert(replacement)
        try {
            assertTrue(OwnPublishLedger.append(context, x, RecordingOrigin.RECORDED, "content://dev/old"))
            OwnPublishDrain.lookupForTest = { OwnPublishDrain.Doc.Found(x, 100, 1000) }
            assertEquals(0, OwnPublishDrain.drain(context).recorded)
            assertEquals(replacement, dao.findByName(x))
        } finally {
            OwnPublishDrain.lookupForTest = null
            OwnPublishLedger.file(context).delete()
        }
    }

    @Test
    fun heldDoubtedReferenceSurvivesFolderRepair() = runBlocking<Unit> {
        val prefs = AppPreferences(context)
        val old = prefs.getDriveFolderUri()
        val row = RecordingEntry(x, localUri = "content://dev/$x", driveUri = "content://drive.test/tree/OLD/document/$x",
            driveGoneFirstAt = 1L, origin = RecordingOrigin.RECORDED)
        dao.upsert(row)
        val claim = TestHolds.hold(context, listOf(x))
        try {
            prefs.setDriveFolderUri(Uri.parse("content://drive.test/tree/NEW"))
            DriveCatalogRepair.reconcile(context)
            assertEquals(row, dao.findByName(x))
        } finally {
            TestHolds.release(context, claim)
            prefs.setDriveFolderUri(old)
        }
    }
}
