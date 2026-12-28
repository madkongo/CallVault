/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.merge.TestHolds
import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.DrivePresencePass.Network
import com.baba.callvault.data.recordings.FakePresenceCopier.Answer
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.storage.DriveCopyHandler
import com.baba.callvault.system.storage.DriveCopyProtocol.Presence
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException

/**
 * G16 §3.1 answers table and §4.4 (r3 N1, BabApps #446), `DriveGoneMarkTest`, the cases the presence pass owns: a Drive copy the user
 * deleted is marked only after TWO listed GONE answers at least 24 h apart. A blind GONE drops the reference with no mark (it heals by
 * re-upload, as today); one listed GONE keeps the reference; two less than a day apart mark nothing; a FileNotFound without a validated
 * network is UNKNOWN (decided in the copier). (The notice, the sweep skip and "Upload again" read the mark and are G16-C's.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DriveGoneMarkTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    // Upload again (G16-C) may queue the catch-up.
    @get:Rule
    val workManager = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val copier = FakePresenceCopier()
    private var clock = 1_000_000_000_000L
    private val hour = 3_600_000L
    private val call = "20260101_101010.000+0200_in_0501111111.ogg"
    private val listedOther = "20260102_101010.000+0200_in_0502222222.ogg"
    private val driveUri = "content://drive.test/tree/root/document/$call"

    private fun pass() = DrivePresencePass(context, copier.factory(), network = { Network(true, true) }, inCall = { false }, now = { clock })

    @Before
    fun setUp(): Unit = runBlocking {
        workManager.start()
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        DrivePresenceStamps.clearForTest(context)
        AppPreferences(context).setDriveFolderUri("content://drive.test/tree/root".toUri())
        dao.upsert(RecordingEntry(call, localUri = "content://dev/$call", driveUri = driveUri, localSizeBytes = 9L, driveSizeBytes = 9L, lastModified = 5L, origin = RecordingOrigin.RECORDED,
            driveEvidenceUri = driveUri, driveEvidenceSize = 9L, driveEvidenceKind = com.baba.callvault.system.storage.DriveEvidence.UPLOAD, driveEvidenceMtime = 77L))
        dao.upsert(RecordingEntry(listedOther, driveUri = "content://drive.test/tree/root/document/$listedOther", lastModified = 5L, origin = RecordingOrigin.RECORDED))
        copier.answers[driveUri] = Answer.Of(Presence.GONE)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        AppPreferences(context).setDriveFolderUri(null)
    }

    private fun markedNotices(): Int {
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        return org.robolectric.Shadows.shadowOf(nm).allNotifications.size
    }

    private suspend fun markByTwoPasses() {
        copier.listing = listOf(listedOther)
        pass().run()
        clock += 24 * hour
        assertEquals(1, pass().run().marked)
    }

    @Test
    fun `G16-C - the marking pass posts one notice and the always-on line, a pass that marks nothing posts none`() = runBlocking {
        org.robolectric.Shadows.shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        copier.listing = listOf(listedOther)
        pass().run()
        assertEquals("the first listed GONE marks nothing and says nothing", 0, markedNotices())
        clock += 24 * hour
        pass().run()
        assertEquals(1, markedNotices())
        val log = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains("drive: 1 call(s) marked deleted in Drive after two checks a day apart; not re-uploaded"))
    }

    @Test
    fun `G16-C - Upload again clears only the snapshot's rows`() = runBlocking {
        markByTwoPasses()
        val snapshot = com.baba.callvault.system.storage.DriveUploadAgain.snapshot(context, now = clock)!!
        assertEquals(1, snapshot.count)
        // A call marked after the row was drawn is not swept along (checklist 9).
        val later = "20260103_101010.000+0200_in_0503333333.ogg"
        dao.upsert(RecordingEntry(later, localUri = "content://dev/$later", lastModified = 5L, driveGoneAt = clock + 1, origin = RecordingOrigin.RECORDED))
        assertEquals(1, com.baba.callvault.system.storage.DriveUploadAgain.run(context, snapshot))
        val row = dao.findByName(call)!!
        assertNull(row.driveGoneAt)
        assertNull(row.driveGoneFirstAt)
        assertEquals(clock + 1, dao.findByName(later)!!.driveGoneAt)
    }

    @Test
    fun `G16-C carry (b) - a re-uploaded copy clears both marks`() = runBlocking {
        markByTwoPasses()
        RecordingCatalog.markDrive(context, call, "content://drive.test/tree/root/document/new-$call".toUri(), 9L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)
        val row = dao.findByName(call)!!
        assertNull(row.driveGoneAt)
        assertNull("retention no longer waits for the next listed pass (rv-g16b L1(a))", row.driveGoneFirstAt)
        // Round 4 (Q36): the new copy needs its own strong evidence before retention may rely on it.
        assertEquals(false, com.baba.callvault.system.storage.RetentionPolicy.deviceCopyMayGo(com.baba.callvault.data.StorageTarget.BOTH, row))
        com.baba.callvault.system.storage.DriveEvidence.record(context, call, "content://drive.test/tree/root/document/new-$call".toUri(), 9L, com.baba.callvault.system.storage.DriveEvidence.PROOF, providerMtime = 77L)
        assertEquals(true, com.baba.callvault.system.storage.RetentionPolicy.deviceCopyMayGo(com.baba.callvault.data.StorageTarget.BOTH, dao.findByName(call)!!))
    }

    @Test
    fun `a blind GONE drops the reference and marks nothing`() = runBlocking {
        copier.listing = emptyList()

        pass().run()

        val row = dao.findByName(call)!!
        assertNull(row.driveUri)
        assertNull(row.driveGoneFirstAt)
        assertNull(row.driveGoneAt)
    }

    @Test
    fun `one listed GONE keeps the reference and only notes the first reading`() = runBlocking {
        copier.listing = listOf(listedOther)

        pass().run()

        val row = dao.findByName(call)!!
        assertEquals(driveUri, row.driveUri)
        assertEquals(clock, row.driveGoneFirstAt)
        assertNull(row.driveGoneAt)
    }

    @Test
    fun `two listed GONEs a day apart drop the reference and mark the row`() = runBlocking {
        copier.listing = listOf(listedOther)
        val first = clock
        pass().run()
        clock += 24 * hour

        val r = pass().run()

        val row = dao.findByName(call)!!
        assertNull(row.driveUri)
        assertEquals(first, row.driveGoneFirstAt)
        assertEquals(clock, row.driveGoneAt)
        assertEquals("content://dev/$call", row.localUri)
        assertEquals(1, r.marked)
    }

    @Test
    fun `while the first reading stands, retention and the size cap no longer trust the Drive copy`() = runBlocking {
        // The reference is kept for a day after one listed GONE (r3 N1); before G16-B one GONE dropped it at once. In that day the
        // row must not count as "Drive holds it", or retention could delete the device copy, the only one left.
        val before = dao.findByName(call)!!
        assertEquals(true, com.baba.callvault.system.storage.RetentionPolicy.deviceCopyMayGo(com.baba.callvault.data.StorageTarget.BOTH, before))
        copier.listing = listOf(listedOther)

        pass().run()

        val after = dao.findByName(call)!!
        assertEquals(driveUri, after.driveUri)
        assertEquals(false, com.baba.callvault.system.storage.RetentionPolicy.deviceCopyMayGo(com.baba.callvault.data.StorageTarget.BOTH, after))
        assertEquals(false, com.baba.callvault.system.storage.RetentionPolicy.deviceCopyMayGo(com.baba.callvault.data.StorageTarget.DRIVE, after))
    }

    @Test
    fun `two listed GONEs less than a day apart mark nothing`() = runBlocking {
        copier.listing = listOf(listedOther)
        val first = clock
        pass().run()
        assertEquals("precondition: the first listed GONE was noted", first, dao.findByName(call)!!.driveGoneFirstAt)
        clock += 23 * hour

        pass().run()

        val row = dao.findByName(call)!!
        assertEquals(driveUri, row.driveUri)
        assertNull(row.driveGoneAt)
        assertEquals("the 23 h reading does not re-stamp the first", first, row.driveGoneFirstAt)
        assertEquals("both passes opened it", listOf(driveUri, driveUri), copier.presenceCalls())
    }

    @Test
    fun `a listing that shows the name again clears the first reading`() = runBlocking {
        copier.listing = listOf(listedOther)
        pass().run()
        assertEquals("precondition: the first listed GONE was noted", clock, dao.findByName(call)!!.driveGoneFirstAt)
        clock += 7 * hour
        copier.listing = listOf(listedOther, call)

        pass().run()

        assertNull(dao.findByName(call)!!.driveGoneFirstAt)
    }

    @Test
    fun `in the copier FileNotFound is GONE only with a validated network, and anything else is UNKNOWN`() {
        val notFound: () -> ParcelFileDescriptor? = { throw FileNotFoundException("StorageFileLoadException[io_error]") }
        assertEquals(Presence.GONE, DriveCopyHandler.classifyOpen(notFound) { true })
        assertEquals(Presence.UNKNOWN, DriveCopyHandler.classifyOpen(notFound) { false })
        assertEquals(Presence.UNKNOWN, DriveCopyHandler.classifyOpen({ throw SecurityException("no grant") }) { true })
        assertEquals(Presence.UNKNOWN, DriveCopyHandler.classifyOpen({ null }) { true })
        val f = File.createTempFile("presence", ".bin").apply { writeText("x"); deleteOnExit() }
        assertEquals(Presence.PRESENT, DriveCopyHandler.classifyOpen({ ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY) }) { false })
    }

    @Test
    fun heldRowSurvivesSecondGone() = runBlocking<Unit> {
        copier.listing = listOf(listedOther)
        pass().run()
        clock += 24 * hour
        val before = dao.findByName(call)!!
        assertTrue(before.driveGoneFirstAt != null)
        val claim = TestHolds.hold(context, listOf(call))
        try {
            assertEquals(0, pass().run().marked)
            assertEquals(before, dao.findByName(call))
        } finally {
            TestHolds.release(context, claim)
            TestHolds.reset()
        }
    }

    private fun goneLines() = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty().lines().filter { "gone" in it && "stamp=" in it }

    @Test
    fun `701 a call marked as deleted in Drive is named by its stamp, and a pass that takes nothing names none`() = runBlocking {
        copier.listing = listOf(listedOther)
        pass().run()
        assertEquals("the first listed GONE changes nothing", emptyList<String>(), goneLines())
        clock += 24 * hour
        assertEquals(1, pass().run().marked)
        assertEquals("${goneLines()}", 1, goneLines().size)
        assertTrue(goneLines().single(), goneLines().single().endsWith("stamp=20260101101010000.ogg"))
    }
}
