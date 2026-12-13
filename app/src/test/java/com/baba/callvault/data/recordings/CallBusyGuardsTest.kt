/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.recordings

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.merge.CallBusy
import com.baba.callvault.data.merge.MergeGuard
import com.baba.callvault.data.merge.RunClaim
import com.baba.callvault.data.merge.TestHolds
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.storage.DriveCatchUp
import com.baba.callvault.system.storage.FileOwnership
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** T9: the most any one wait of the test may take before it fails instead of hanging. */
private const val T9_WAIT_MS = 5_000L

/**
 * While a merge or un-merge holds a call ([CallBusy]), nothing else deletes, trashes, renames, retention-sweeps, rescans or uploads it
 * (BabApps #582, rounds 3 and 4). All of it runs for real: the deleter, the rename, the rescan and the copy worker here; the trash in
 * `TrashHeldCallTest`; the sweep, the move step and retention in `UploadClaimedMidwayTest`. A held call is named in the outcome.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallBusyGuardsTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(context).recordingDao()
    private val authority = "busy.guards"
    private val a = "20240101_101010.000+0200_in_0501111111.ogg"
    private val renamed = "renamed-20240101_101010.000+0200_in_0501111111.ogg"

    private fun uri(root: String, name: String): Uri = "content://$authority/tree/$root/document/$root%2F$name".toUri()

    @Before
    fun setUp(): Unit = runBlocking {
        TwoFoldersProvider.reset()
        Robolectric.setupContentProvider(TwoFoldersProvider::class.java, authority)
        AppPreferences(context).apply {
            setRecordingFolderUri("content://$authority/tree/dev".toUri())
            setDriveFolderUri("content://$authority/tree/drive".toUri())
        }
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        val pending = RecordingDatabase.get(context).pendingUserDeleteDao()
        pending.clear(pending.names())
        TwoFoldersProvider.files += listOf("dev/$a")
        dao.upsert(RecordingEntry(a, localUri = uri("dev", a).toString(), localSizeBytes = 100L, lastModified = 1_000L, origin = RecordingOrigin.RECORDED))
    }

    @After
    fun tearDown(): Unit = runBlocking {
        unmockkAll()
        TestHolds.reset()
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
    }

    private fun item() = RecordingItem(uri = uri("dev", a), displayName = a, sizeBytes = 100L, lastModified = 1_000L, direction = null, displayDate = null, startedAtMillis = null, number = null)

    private fun <T> whileBusy(name: String, block: () -> T): T {
        val claim = TestHolds.hold(context, listOf(name))
        try {
            return block()
        } finally {
            TestHolds.release(context, claim)
        }
    }

    // ---- delete ----

    @Test
    fun `a delete of a call a merge or un-merge holds is refused with its own outcome, touches nothing and leaves no pending record`() = runBlocking {
        val whole = whileBusy(a) { runBlocking { RecordingDeleter.deleteRecordings(context, listOf(item())) } }
        val oneCopy = whileBusy(a) { runBlocking { RecordingDeleter.deleteCopies(context, listOf(uri("dev", a))) } }

        assertEquals("the held call is named, so the dialog can say why", listOf(a), whole.held)
        assertEquals(listOf(a), oneCopy.held)
        assertFalse("a held call is not the generic failure", whole.failed || oneCopy.failed)
        assertFalse(whole.isComplete || oneCopy.isComplete)
        assertTrue(!whole.deleted && !oneCopy.deleted)
        assertTrue("the file is still there", "dev/$a" in TwoFoldersProvider.files)
        assertNotNull(dao.findByName(a))
        assertTrue("a refusal is not a delete the app-start drain would finish later", RecordingDeleter.pendingNames(context).isEmpty())
    }

    @Test
    fun `a mixed delete deletes the free call and names the held one`() = runBlocking {
        val b = "20240102_101010.000+0200_in_0502222222.ogg"
        TwoFoldersProvider.files += "dev/$b"
        dao.upsert(RecordingEntry(b, localUri = uri("dev", b).toString(), localSizeBytes = 100L, lastModified = 2_000L, origin = RecordingOrigin.RECORDED))
        val itemB = item().copy(uri = uri("dev", b), displayName = b)

        val outcome = whileBusy(a) { runBlocking { RecordingDeleter.deleteRecordings(context, listOf(item(), itemB)) } }

        assertTrue("the free call went", outcome.deleted)
        assertFalse("dev/$b" in TwoFoldersProvider.files)
        assertNull(dao.findByName(b))
        assertEquals(listOf(a), outcome.held)
        assertFalse("not reported as all done", outcome.isComplete)
        assertFalse("a held call is not a failure", outcome.failed)
        assertTrue("dev/$a" in TwoFoldersProvider.files)
        assertNotNull(dao.findByName(a))
    }

    @Test
    fun `T10 a delete of two copies deletes the free one and names the held one (D13)`() = runBlocking {
        val b = "20240102_101010.000+0200_in_0502222222.ogg"
        TwoFoldersProvider.files += "dev/$b"
        dao.upsert(RecordingEntry(b, localUri = uri("dev", b).toString(), localSizeBytes = 100L, lastModified = 2_000L, origin = RecordingOrigin.RECORDED))

        val outcome = whileBusy(a) { runBlocking { RecordingDeleter.deleteCopies(context, listOf(uri("dev", a), uri("dev", b))) } }

        assertEquals(listOf(a), outcome.held)
        assertTrue("the free copy went", outcome.deleted)
        assertFalse("dev/$b" in TwoFoldersProvider.files)
        assertTrue("dev/$a" in TwoFoldersProvider.files)
        assertFalse("a held call is not a failure", outcome.failed)
    }

    @Test
    fun `a merge or un-merge takes its claim through the delete lock, so it waits for a delete that passed its check (D3)`() = runBlocking {
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val holder = kotlinx.coroutines.GlobalScope.launch { RecordingDeleter.withDeleteLock { assertFalse(CallBusy.isBusy(a)); entered.complete(Unit); release.await() } }
        entered.await()

        val claiming = kotlinx.coroutines.GlobalScope.async { RunClaim.take(context, RunClaim.Request.Merge(listOf(a), emptySet())) }
        kotlinx.coroutines.delay(200)

        assertFalse("the claim waits behind the lock: the delete inside it cannot be overlapped", claiming.isCompleted)
        assertFalse(CallBusy.isBusy(a))
        release.complete(Unit)
        holder.join()
        val held = (claiming.await() as RunClaim.Taken.Ok).held
        assertTrue(CallBusy.isBusy(a))
        assertEquals("the journal is on disk before the claim is answered (D1)", MergeGuard.Verdict.HELD, MergeGuard.verdict(context, a))
        assertTrue(RunClaim.release(context, held, RunClaim.Release.CLEAR))
        assertEquals(MergeGuard.Verdict.FREE, MergeGuard.verdict(context, a))
    }

    @Test
    fun `the re-check right before an action runs it for a free call and skips it for a held one`() = runBlocking {
        var ran = 0
        val free = MergeGuard.unlessHeld(context, a, MergeGuard.Act.UPLOAD) { ran++; "done" }
        assertEquals("a free call: the action runs and its result comes back", "done", free)
        assertEquals(1, ran)

        val claim = TestHolds.hold(context, listOf(a))
        try {
            val refused = MergeGuard.unlessHeld(context, a, MergeGuard.Act.UPLOAD) { ran++; "done" }
            assertNull("a call held since the last look: nothing runs and the result says so", refused)
            assertEquals("the action was not run", 1, ran)
        } finally {
            TestHolds.release(context, claim)
        }
    }

    @Test
    fun `an un-merge starts its run through the delete lock`() = runBlocking {
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val holder = kotlinx.coroutines.GlobalScope.launch { RecordingDeleter.withDeleteLock { entered.complete(Unit); release.await() } }
        entered.await()

        val run = kotlinx.coroutines.GlobalScope.async { com.baba.callvault.data.merge.MergeService.unMerge(context, a) }
        kotlinx.coroutines.delay(200)

        assertFalse("the un-merge is waiting for the lock, so it has claimed nothing", run.isCompleted || CallBusy.isBusy(a))
        release.complete(Unit)
        holder.join()
        run.await()
        assertFalse("its claim is released at the end", CallBusy.isBusy(a))
    }

    @Test
    fun `the same delete goes through once the call is free`() = runBlocking {
        val outcome = RecordingDeleter.deleteRecordings(context, listOf(item()))

        assertTrue(outcome.deleted)
        assertFalse("dev/$a" in TwoFoldersProvider.files)
        assertNull(dao.findByName(a))
    }

    // ---- rename ----

    @Test
    fun `a rename seen in the folder is held back while a merge or un-merge holds the call`() = runBlocking {
        val rename = RenameMatcher.Rename(
            RenameMatcher.Gone(a, uri("dev", a).toString(), 100L, 1_000L, null),
            DeviceFolderRescan.Listed(renamed, uri("dev", renamed).toString(), 100L, 1_000L),
        )

        val result = whileBusy(a) { runBlocking { DeviceFolderRescan.applyRename(context, rename) } }

        assertEquals(DeviceFolderRescan.RenameResult.DEFERRED, result)
        assertNotNull("the call keeps its name", dao.findByName(a))
        assertNull(dao.findByName(renamed))
    }

    @Test
    fun `T9 a rename waits for the delete lock, so a claim made under the lock meanwhile defers it (D14)`() = runBlocking {
        val rename = RenameMatcher.Rename(
            RenameMatcher.Gone(a, uri("dev", a).toString(), 100L, 1_000L, null),
            DeviceFolderRescan.Listed(renamed, uri("dev", renamed).toString(), 100L, 1_000L),
        )
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        var held: RunClaim.Held? = null
        val holder = kotlinx.coroutines.GlobalScope.launch {
            RecordingDeleter.withDeleteLock {
                entered.complete(Unit)
                release.await()
                // takeLocked, never take(): the lock is not re-entrant (F11)
                held = (RunClaim.takeLocked(context, RunClaim.Request.Merge(listOf(a), emptySet())) as RunClaim.Taken.Ok).held
            }
        }
        // Every wait is bounded and the lock is always let go: a rename that does not wait must fail this test, never hang the class
        // behind a delete lock left held (the static lock outlives the test).
        try {
            kotlinx.coroutines.withTimeout(T9_WAIT_MS) { entered.await() }
            val renaming = kotlinx.coroutines.GlobalScope.async { DeviceFolderRescan.applyRename(context, rename) }
            kotlinx.coroutines.delay(200)
            val waited = !renaming.isCompleted
            release.complete(Unit)
            kotlinx.coroutines.withTimeout(T9_WAIT_MS) { holder.join() }
            val result = kotlinx.coroutines.withTimeout(T9_WAIT_MS) { renaming.await() }

            assertTrue("the rename waits for the lock", waited)
            assertEquals(DeviceFolderRescan.RenameResult.DEFERRED, result)
            assertNotNull("the call keeps its name", dao.findByName(a))
            assertNull(dao.findByName(renamed))
            assertTrue(RunClaim.release(context, held!!, RunClaim.Release.CLEAR))
            held = null
        } finally {
            release.complete(Unit)
            if (kotlinx.coroutines.withTimeoutOrNull(T9_WAIT_MS) { holder.join() } == null) holder.cancel()
            held?.let { RunClaim.release(context, it, RunClaim.Release.CLEAR) }
        }
    }

    // ---- Drive upload ----

    @Test
    fun `the catch-up does not queue a call a merge or un-merge holds`() {
        val row = RecordingEntry(a, localUri = "u", localSizeBytes = 100_000L, lastModified = 1L, origin = RecordingOrigin.RECORDED)
        val free = DriveCatchUp.select(listOf(row), FileOwnership.of(mapOf(a to row.origin), emptySet(), "{date}"), emptySet(), emptySet(), emptyMap(), now = 10 * 86_400_000L, minAgeMs = 0L, ignoreBackoff = false)
        val busy = whileBusy(a) {
            val held = runBlocking { MergeGuard.heldPredicate(context) }
            DriveCatchUp.select(listOf(row), FileOwnership.of(mapOf(a to row.origin), emptySet(), "{date}"), emptySet(), emptySet(), emptyMap(), now = 10 * 86_400_000L, minAgeMs = 0L, ignoreBackoff = false, mergeHeld = held)
        }

        assertEquals("sanity: the same call is queued when free", 1, free.queue.size)
        assertTrue(busy.queue.isEmpty())
    }

    // ---- the rescan ----

    private fun listed(name: String, modified: Long) = DeviceFolderRescan.Listed(name, uri("dev", name).toString(), 100L, modified)

    private fun known(name: String, modified: Long) = RecordingEntry(name, localUri = uri("dev", name).toString(), localSizeBytes = 100L, lastModified = modified, origin = RecordingOrigin.MERGED)

    private fun plan(audio: List<DeviceFolderRescan.Listed>, names: Set<String>?, catalog: List<RecordingEntry>, held: Set<String>) =
        DeviceFolderRescan.plan(
            com.baba.callvault.data.StorageTarget.LOCAL, audio, names, catalog, { true }, now = 100_000_000L, isHeld = { it in held },
        )

    @Test
    fun `the plan neither adds nor forgets nor renames a held call, and a free one is planned as before`() {
        val row = known(a, 5_000L)
        // The held call: its row is in the catalog and its file is listed (known, so never "new"), and a held call whose row is gone is not added.
        val heldKnown = plan(listOf(listed(a, 9_000L)), setOf(a), listOf(row), setOf(a))
        val heldNoRow = plan(listOf(listed(a, 9_000L)), setOf(a), emptyList(), setOf(a))
        // A held call whose file left the folder is no forget candidate; the same call free is one.
        val heldMissing = plan(emptyList(), emptySet(), listOf(row), setOf(a))
        val freeMissing = plan(emptyList(), emptySet(), listOf(row), emptySet())
        val freeNoRow = plan(listOf(listed(a, 9_000L)), setOf(a), emptyList(), emptySet())

        assertTrue(heldKnown.add.isEmpty() && heldKnown.forgetCandidates.isEmpty())
        assertTrue("a held name with no row is not added (that would recreate a ghost row)", heldNoRow.add.isEmpty())
        assertTrue(heldMissing.forgetCandidates.isEmpty() && heldMissing.renames.isEmpty())
        assertEquals("sanity: the same missing call is a candidate when free", 1, freeMissing.forgetCandidates.size)
        assertEquals("sanity: the same new file is added when free", 1, freeNoRow.add.size)
    }

    private fun rescan() = runBlocking {
        mockkObject(com.baba.callvault.system.storage.SafHelper)
        io.mockk.every { com.baba.callvault.system.storage.SafHelper.isFolderValid(any(), any()) } returns true
        DeviceFolderRescan.run(context)
    }

    @Test
    fun `a held merged call keeps its date and origin through a rescan that lists its file`() = runBlocking {
        dao.upsert(known(a, 5_000L))

        whileBusy(a) { rescan() }

        val row = dao.findByName(a)!!
        assertEquals("the date was not reset to the listing's", 5_000L, row.lastModified)
        assertEquals(RecordingOrigin.MERGED, row.origin)
    }

    @Test
    fun `no ghost row appears for a held call whose row was deleted, and the next rescan sees the file again`() = runBlocking {
        dao.deleteByName(a)

        whileBusy(a) { rescan() }
        assertNull("the held call is not re-added", dao.findByName(a))

        rescan()
        assertNotNull("once free it is seen as before", dao.findByName(a))
    }

    @Test
    fun `a held call whose file is missing is not forgotten by a rescan, a free one is`() = runBlocking {
        TwoFoldersProvider.files -= "dev/$a"
        dao.upsert(known(a, 1_000L))

        whileBusy(a) { rescan() }
        assertNotNull(dao.findByName(a))

        rescan()
        assertNull(dao.findByName(a))
    }

    // ---- the one site no test can reach: a claim landing between the sweep's listing and its copy call ----

    private fun source(path: String): String =
        java.io.File(listOf(java.io.File("."), java.io.File("app")).first { java.io.File(it, "src/main/java/com/baba/callvault").isDirectory }, "src/main/java/com/baba/callvault/$path").readText()

    private fun code(src: String) = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\\n]*"), "")

    /** The text between [from] and [to], comments removed. */
    private fun between(src: String, from: String, to: String): String {
        val c = code(src)
        val start = c.indexOf(from)
        require(start >= 0) { "no $from" }
        return c.substring(start, c.indexOf(to, start))
    }

    /** True when the upload takes its lease and a refused lease leaves the loop before the copy: `if (lease == null) { kept++; continue }`. */
    private fun gates(code: String) =
        Regex("""lease\s*=\s*UploadLeases\.acquire\(""").containsMatchIn(code) &&
            Regex("""if\s*\(\s*lease\s*==\s*null\s*\)\s*\{?[^{}]*?\b(?:continue|return|break)\b""").containsMatchIn(code)

    @Test
    fun `the sweep takes an upload lease between its listing and its copy call, and a refused lease skips the copy (D5, T31)`() {
        val site = between(source("system/storage/SyncSweepWorker.kt"), "val fileStart", "copier.call(")

        assertTrue("the lease gates the copy: $site", gates(site))
    }

    @Test
    fun `the gate check trips on a lease that does not gate and on no lease at all`() {
        assertTrue(gates("lease = UploadLeases.acquire(c, name, 1L)\nif (lease == null) { kept++; continue }"))
        assertFalse("a lease whose refusal does not leave", gates("lease = UploadLeases.acquire(c, name, 1L)\nif (lease == null) kept++"))
        assertFalse("no lease", gates("if (lease == null) continue"))
    }
}
