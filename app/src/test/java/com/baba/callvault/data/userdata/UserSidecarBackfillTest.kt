/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.data.transcripts.TranscriptCascade
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #431 section 6: stars, tags and merge outputs marked BEFORE the user block existed are written beside their calls
 * by the first run of this version, resumably, starred first. Every star is already in the database, so the clean-up keeps
 * them meanwhile.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserSidecarBackfillTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private lateinit var context: Context
    private lateinit var io: FakeSidecarFolderIo
    private val device = "content://fake.docs/tree/primary%3ARec"
    private val tdb get() = TranscriptDatabase.get(context)
    private val starred = listOf("20250101_101010.000+0200_in_0501111111.ogg", "20250102_101010.000+0200_in_0501111112.ogg")
    private val tagged = "20250103_101010.000+0200_in_0501111113.ogg"
    private val merged = "20250104_101010.000+0200_in_0501111114.ogg"
    private val plain = "20250105_101010.000+0200_in_0501111115.ogg"
    private val all get() = starred + tagged + merged + plain

    @Before
    fun setUp(): Unit = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        io = FakeSidecarFolderIo()
        UserSidecar.ioFactory = { io }
        AppPreferences(context).setRecordingFolderUri(Uri.parse(device))
        AppPreferences(context).setDriveFolderUri(null)
        all.forEach { n ->
            io.put(device, n, "audio")
            RecordingCatalog.recordLocal(context, n, Uri.parse("$device/document/$n"), 10L, 1_000L, origin = RecordingOrigin.RECORDED)
        }
        starred.forEach { tdb.favouriteDao().add(it) }
        tdb.tagDao().add(RecordingTagEntry(tagged, "work"))
        RecordingDatabase.get(context).mergePartDao().insertAll(listOf(MergePartEntry(merged, 1, "part-x.ogg", 0, 5, 0L, 1_000_000L, 9L, 0L, 0L)))
    }

    @After
    fun tearDown(): Unit = runBlocking {
        UserSidecar.ioFactory = { SafSidecarFolderIo(it) }
        all.forEach { TranscriptCascade.deleteFor(context, listOf(it), CascadeReason.USER_DELETE); RecordingCatalog.removeName(context, it, CascadeReason.USER_DELETE) }
        RecordingDatabase.get(context).mergePartDao().deleteParts(merged)
    }

    private fun jsonOf(n: String) = n.substringBeforeLast('.') + ".json"

    @Test
    fun `every marked call gets its block, an unmarked one gets no file`() = runBlocking {
        val report = UserSidecarBackfill.runBatches(context)

        assertEquals(UserSidecarBackfill.Report(written = 4, failed = 0, moreWaiting = false), report)
        starred.forEach { assertTrue((UserBlockFormat.read(io.text(device, jsonOf(it))) as UserRead.Present).block.starred) }
        assertEquals(listOf("work"), (UserBlockFormat.read(io.text(device, jsonOf(tagged))) as UserRead.Present).block.tags)
        assertEquals("the merge output's manifest travels in its block", "part-x.ogg",
            (UserBlockFormat.read(io.text(device, jsonOf(merged))) as UserRead.Present).block.mergedFrom.single().name)
        assertNull(io.text(device, jsonOf(plain)))
        assertEquals(0, tdb.userSyncDao().dirtyCount())
    }

    @Test
    fun `starred calls are written first`() = runBlocking {
        val order = mutableListOf<String>()
        val recording = object : SidecarFolderIo by io {
            override fun put(folder: Uri, name: String, existing: Uri?, text: String): Uri? = io.put(folder, name, existing, text).also { order += name }
        }

        UserSidecarBackfill.runBatches(context, writer = UserSidecar(context, recording))

        assertEquals(starred.map(::jsonOf).toSet(), order.take(2).toSet())
        assertEquals(jsonOf(tagged), order[2])
        assertEquals(jsonOf(merged), order[3])
    }

    @Test
    fun `a kill halfway loses nothing - the next run finds the rest still dirty and finishes`() = runBlocking {
        var clock = 0L
        // A tick per clock read: the budget (checked at the top of every pass and before each row) is spent after three rows.
        val first = UserSidecarBackfill.runBatches(context, budgetMs = 5L, now = { clock++ })
        assertTrue(first.moreWaiting)
        assertTrue("some, not all", tdb.userSyncDao().dirtyCount() in 1..3)

        val second = UserSidecarBackfill.runBatches(context)

        assertFalse(second.moreWaiting)
        assertEquals(0, tdb.userSyncDao().dirtyCount())
        assertEquals("all four blocks are there", 4, io.names(device).count { it.endsWith(".json") })
    }

    @Test
    fun `a row that fails is recorded and passed over, and the rest are written`() = runBlocking {
        val failing = object : SidecarFolderIo by io {
            override fun put(folder: Uri, name: String, existing: Uri?, text: String): Uri? =
                if (name == jsonOf(tagged)) null else io.put(folder, name, existing, text)
        }

        val report = UserSidecarBackfill.runBatches(context, writer = UserSidecar(context, failing))

        assertEquals(1, report.failed)
        assertEquals(3, report.written)
        assertEquals("the failed row stays dirty for a later run", 1, tdb.userSyncDao().dirtyCount())
        assertTrue(tdb.userSyncDao().find(tagged)!!.lastError != null)
    }

    @Test
    fun `seeding twice changes nothing - a name with a ledger row keeps it`() = runBlocking {
        UserSidecarBackfill.runBatches(context)
        val before = tdb.userSyncDao().all().associateBy { it.displayName }

        UserSidecarBackfill.seed(context)

        assertEquals(before, tdb.userSyncDao().all().associateBy { it.displayName })
    }

    @Test
    fun `a details file that already exists keeps its BCR keys`() = runBlocking {
        io.put(device, jsonOf(starred[0]), """{"timestamp_unix_ms":5,"callvault":{"version":1,"near_channel":"A"}}""")

        UserSidecarBackfill.runBatches(context)

        val text = io.text(device, jsonOf(starred[0]))!!
        assertTrue(text.contains("timestamp_unix_ms"))
        assertTrue(text.contains("near_channel"))
        assertTrue((UserBlockFormat.read(text) as UserRead.Present).block.starred)
    }

    // ---- round 4, M2: a drain that keeps re-dirtying rows must end the run, and must not ask for an immediate continuation
    @Test
    fun `a drain that re-dirties the same rows every pass ends the run within the cap and is not called again at once`() = runBlocking {
        UserDataReconciler.enqueue(context, listOf(plain))
        var passes = 0
        val churn: suspend (Context) -> Unit = {
            passes++
            if (passes > 500) throw AssertionError("no progress guard: $passes passes")
            UserDataStore.markDirty(it, starred[0]) // every pass leaves a dirty row, the queue never shrinks
        }

        val report = UserSidecarBackfill.runBatches(context, drainer = churn)

        assertTrue("stopped by the guard", report.stalled)
        assertFalse("no zero-delay continuation for a run that did not progress", report.moreWaiting)
        assertTrue("within the cap: $passes", passes <= UserSidecarBackfill.passCap(dirtyAtStart = 4, batch = UserSidecarBackfill.BATCH))
    }

    // ---- lows row 23: a long, honest backlog must not be cut off by the stall guard
    @Test
    fun `the pass cap grows with the backlog so 5000 dirty rows are not cut at 100 passes`() {
        assertEquals(UserSidecarBackfill.MAX_PASSES, UserSidecarBackfill.passCap(0, UserSidecarBackfill.BATCH))
        assertTrue("5000 rows need 100 write passes of 50, so the cap must exceed them", UserSidecarBackfill.passCap(5_000, UserSidecarBackfill.BATCH) >= 100 + 100)
        assertEquals(UserSidecarBackfill.MAX_PASSES + 1, UserSidecarBackfill.passCap(1, UserSidecarBackfill.BATCH))
        assertEquals("a zero batch does not divide by zero", UserSidecarBackfill.MAX_PASSES + 7, UserSidecarBackfill.passCap(7, 0))
    }

    // ---- lows row 25: a rescan that changed nothing does not queue an immediate worker
    @Test
    fun `a rescan queues the immediate worker only when something was deferred and the queue moved`() {
        val same = Triple(3, 1, 2)
        assertFalse("nothing deferred", UserDataReconciler.shouldScheduleNow(0, same, Triple(2, 1, 3)))
        assertFalse("deferred but no progress", UserDataReconciler.shouldScheduleNow(5, same, same))
        assertTrue("deferred and progressed", UserDataReconciler.shouldScheduleNow(5, same, Triple(2, 1, 2)))
    }
}
