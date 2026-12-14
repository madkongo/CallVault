/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.merge

import android.app.Application
import android.content.Intent
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.CatalogSeed
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.trash.*
import com.baba.callvault.system.storage.RetentionSweepWorker
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.testing.ViewModelScopes
import com.baba.callvault.ui.viewmodels.HomeViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Robolectric
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
abstract class HomeMergeFixture : MergeHarness() {
    @get:Rule val work = IsolatedWorkManagerRule()
    protected val p = TrashTestProvider
    protected val prefs get() = AppPreferences(context)
    protected lateinit var home: HomeViewModel
    private val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    // Compose owns Main in UI journeys. Only the headless fixture needs a dispatcher override.
    protected open val overrideMain = true
    protected open fun stopHome() = ViewModelScopes.end(home)

    @Before fun setupHome() = runBlocking {
        work.start(androidx.work.Configuration.Builder().setExecutor { }.build())
        if (overrideMain) Dispatchers.setMain(Dispatchers.Unconfined)
        CatalogSeed.write(RecordingDatabase.get(context), CatalogSeed.State.DONE)
        p.reset()
        Robolectric.setupContentProvider(TrashTestProvider::class.java, p.AUTHORITY)
        prefs.setRecordingFolderUri(p.tree("dev"))
        prefs.setRetentionLocalDays(0)
        prefs.setStorageCapBytes(0)
        context.contentResolver.takePersistableUriPermission(p.tree("dev"), flags)
        PreferencesTrashSettings(context).apply { setKeepDays(0); setDeleteDefault(DeleteDefault.PERMANENT) }
        for (row in dao.getAll()) {
            val path = "dev/" + row.displayName
            p.files[path] = TrashTestProvider.Doc(50,1000)
            p.audio[path] = File(context.filesDir,row.displayName)
            dao.upsert(row.copy(localUri=p.uri(path).toString()))
        }
        publishedUri = { file ->
            val path = "dev/" + file.name
            p.files[path] = TrashTestProvider.Doc(file.length(),1000)
            p.audio[path] = file
            p.uri(path)
        }
        home = HomeViewModel(context as Application)
    }

    @After fun endHome() {
        stopHome()
        MergeOffers.pending.value.forEach { MergeOffers.take(it) }
        context.contentResolver.releasePersistableUriPermission(p.tree("dev"),flags)
        prefs.setRetentionLocalDays(0)
        prefs.setStorageCapBytes(0)
        p.reset()
        if (overrideMain) Dispatchers.resetMain()
    }

    protected suspend fun item(name: String) = requireNotNull(RecordingsRepository.toItem(requireNotNull(dao.findByName(name))))
    internal suspend fun join(a: String = partA, b: String = partB): MergeOffer {
        val result = CompletableDeferred<MergeFailure?>()
        home.merge(item(a), listOf(item(b)), onDone = { result.complete(it) })
        assertNull(withTimeout(15000) { result.await() })
        return MergeOffers.pending.value.single()
    }

    internal suspend fun split(): MergeOffer {
        val j = merge(partA,partB)
        val result = CompletableDeferred<MergeFailure?>()
        home.unMerge(item(j), onDone = { result.complete(it) })
        assertNull(withTimeout(15000) { result.await() })
        return MergeOffers.pending.value.single()
    }

}

class HomeMergeOfferTest : HomeMergeFixture() {
    @Test fun replacedDuringPublication() = runBlocking {
        beforePublish = { p.audio.getValue("dev/$partB").writeBytes(ByteArray(50) { 3 }) }
        val offer = join()
        assertEquals(MergeIssue.SELECTION,offer.display(context))
        assertFalse(home.moveCreatedSelection(offer))
        assertTrue(p.moves.isEmpty())
    }

    @Test fun sameUriSourceAfterDisplay() = runBlocking {
        val offer = join()
        assertNull(offer.display(context))
        p.audio.getValue("dev/$partA").writeBytes(ByteArray(50) { 1 })
        assertFalse(home.moveCreatedSelection(offer))
        assertTrue(p.moves.isEmpty())
    }

    @Test fun sameUriSecondaryAfterDisplay() = runBlocking {
        val path = "drive/$partB"
        val other = File(context.filesDir,"secondary").apply { writeBytes(ByteArray(50)) }
        p.files[path] = TrashTestProvider.Doc(50,1000)
        p.audio[path] = other
        dao.upsert(requireNotNull(dao.findByName(partB)).copy(driveUri=p.uri(path).toString(),driveSizeBytes=50))
        val offer = join()
        assertNull(offer.display(context))
        other.writeBytes(ByteArray(50) { 2 })
        assertFalse(home.moveCreatedSelection(offer))
        assertTrue(p.moves.isEmpty())
    }

    @Test fun closeNeverMoves() = runBlocking {
        val offer = join()
        assertNull(offer.display(context))
        MergeOffers.close(offer)
        assertFalse(home.moveCreatedSelection(offer))
        assertTrue(p.moves.isEmpty() && MergeOffers.pending.value.isEmpty())
    }

    @Test fun chainedTrashAndUndo(): Unit = runBlocking {
        val j = merge(partA,partB)
        val offer = join(j,partC)
        assertEquals(listOf(j,partC),offer.items.map { it.displayName })
        assertNull(offer.display(context))
        assertTrue(home.moveCreatedSelection(offer))
        assertEquals(listOf(j,partC),home.trashSnack.value?.names)
        assertTrue("dev/$partA" in p.files && "dev/$partB" in p.files)
        val regular = join()
        assertNull(regular.display(context))
        var active = false
        p.onMove = { active = CallBusy.isBusy(published.last().name) }
        assertTrue(home.moveCreatedSelection(regular))
        assertTrue(active)
        assertFalse(home.moveCreatedSelection(regular))
        assertFalse(CallBusy.isBusy(published.last().name))
        assertEquals(listOf(partA,partB),home.trashSnack.value!!.names)
        assertEquals(4,p.moves.size)
        assertTrue(p.deletes.isEmpty())
        val snack = requireNotNull(home.trashSnack.value)
        home.undoTrash(snack.names)
        withTimeout(10000) {
            dao.observeCopies().first { rows -> rows.map { it.displayName }.containsAll(listOf(partA,partB)) }
        }
        assertTrue("dev/$partA" in p.files && "dev/$partB" in p.files)
        assertFalse(home.moveCreatedSelection(regular))
        assertTrue("dev/$partA" in p.files && "dev/$partB" in p.files)
    }

    @Test fun removedBeforeReturn() = runBlocking {
        val offer = join()
        p.files.remove("dev/" + published.last().name)
        assertTrue(published.last().delete())
        assertEquals(MergeIssue.OUTPUT, offer.display(context))
        assertFalse(home.moveCreatedSelection(offer))
        assertTrue(p.moves.isEmpty())
    }

    @Test fun sameLengthAfterDisplay() = runBlocking {
        val offer = join()
        assertNull(offer.display(context))
        published.last().writeBytes(ByteArray(100))
        assertFalse(home.moveCreatedSelection(offer))
        assertTrue(p.moves.isEmpty())
        assertFalse(CallBusy.isBusy(published.last().name))
    }

    @Test fun changedSourceAtDisplay() = runBlocking {
        val offer = join()
        p.failQuery.add("dev/$partB")
        assertEquals(MergeIssue.SELECTION,offer.display(context))
        p.failQuery.clear()
        assertFalse(home.moveCreatedSelection(offer))
        assertTrue(p.moves.isEmpty())
    }

    @Test fun selectionTimestamp() = runBlocking {
        val offer = join()
        assertNull(offer.display(context))
        dao.upsert(dao.findByName(partB)!!.copy(lastModified=9999))
        assertFalse(home.moveCreatedSelection(offer))
        assertTrue(p.moves.isEmpty())
    }

    @Test fun changedSelection() = runBlocking {
        val offer = join()
        assertNull(offer.display(context))
        val newPath = "dev/replacement/$partB"
        p.files[newPath] = TrashTestProvider.Doc(50,1000)
        p.audio[newPath] = File(context.filesDir,partB)
        dao.upsert(dao.findByName(partB)!!.copy(localUri=p.uri(newPath).toString()))
        assertFalse(home.moveCreatedSelection(offer))
        assertTrue(p.moves.isEmpty())
    }

    @Test fun splitOnlyJoin() = runBlocking {
        val offer = split()
        assertNull(offer.display(context))
        assertTrue(home.moveCreatedSelection(offer))
        assertEquals(listOf(published.first().name),home.trashSnack.value!!.names)
        assertTrue(published.drop(1).all { "dev/" + it.name in p.files })
    }

    @Test fun offScreen() = runBlocking {
        val j = merge(partA,partB)
        val ready = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        beforePublish = { ready.complete(Unit); resume.await(5,TimeUnit.SECONDS) }
        home.unMerge(item(j), onDone = {})
        withTimeout(10000) { ready.await() }
        stopHome()
        resume.countDown()
        val offer = withTimeout(10000) { MergeOffers.pending.first { it.isNotEmpty() }.single() }
        assertNull(offer.display(context))
        assertEquals(j,offer.items.single().displayName)
        assertTrue(p.moves.isEmpty())
    }

    @Test fun workerResult() = runBlocking {
        TestListenableWorkerBuilder<AppCallJoinWorker>(context)
            .setInputData(androidx.work.workDataOf(AppCallJoinWorker.KEY_FIRST to partA,AppCallJoinWorker.KEY_THEN to partB))
            .build().doWork()
        assertEquals(1,MergeOffers.pending.value.size)
        val offer = MergeOffers.pending.value.single()
        assertEquals(listOf(partA,partB),offer.items.map { it.displayName })
        assertNull(offer.display(context))
        assertTrue(p.moves.isEmpty())
    }

    @Test fun lockedReplacement() = runBlocking {
        val original = item(partA)
        dao.upsert(dao.findByName(partA)!!.copy(localUri=p.uri("dev/$partC").toString()))
        val routed = TrashDeleteRouter.deleteWhole(context,listOf(original),DeleteChoice.TRASH)
        assertTrue((routed as TrashDeleteRouter.Routed.Trashed).outcome.trashed.isEmpty())
        assertTrue(p.moves.isEmpty())
    }

    @Test fun partialAndSweep(): Unit = runBlocking {
        val offer = join()
        val name = published.last().name
        val uri = p.uri("dev/$name")
        assertNull(offer.display(context))
        val worker = TestListenableWorkerBuilder<RetentionSweepWorker>(context).build()
        val moving = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        p.onMove = {
            p.failQuery.add("dev/$partB")
            moving.complete(Unit)
            resume.await(5,TimeUnit.SECONDS)
        }
        val routed = async(Dispatchers.Default) { home.moveCreatedSelection(offer) }
        withTimeout(10000) { moving.await() }
        val sweep = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            worker.lockedDelete(name,uri) { true }
        }
        resume.countDown()
        assertFalse(withTimeout(10000) { sweep.await() })
        assertTrue(withTimeout(10000) { routed.await() })
        assertEquals(listOf(partA),home.trashSnack.value!!.names)
        assertTrue(worker.lockedDelete(name,uri) { true })
    }

    @Test fun policyCap() = runBlocking {
        val offer = join()
        prefs.setStorageCapBytes(1)
        assertEquals(MergeIssue.OUTPUT,offer.display(context))
        assertFalse(home.moveCreatedSelection(offer))
    }

    @Test fun failedRun() = runBlocking {
        val result = CompletableDeferred<MergeFailure?>()
        home.merge(item(partA),emptyList(),onDone = { result.complete(it) })
        assertEquals(MergeFailure.NEEDS_TWO,withTimeout(10000) { result.await() })
        assertTrue(MergeOffers.pending.value.isEmpty())
    }

    @Test fun splitExpiry() = runBlocking {
        val offer = split()
        assertEquals(listOf(published.first().name),offer.items.map { it.displayName })
        assertNull(offer.display(context))
        prefs.setRetentionLocalDays(7)
        assertFalse(home.moveCreatedSelection(offer))
        assertTrue(published.none { CallBusy.isBusy(it.name) })
    }

    @Test fun sweepBeforeReturn() = runBlocking {
        val offer = split()
        val restored = published.last().name
        val j = published.first().name
        tdb.favouriteDao().add(j)
        prefs.setRetentionLocalDays(7)
        TestListenableWorkerBuilder<RetentionSweepWorker>(context).build().doWork()
        assertTrue("retention reached a restored part", "dev/$restored" !in p.files || dao.findByName(restored)?.localUri == null)
        prefs.setRetentionLocalDays(0)
        assertNotNull(offer.display(context))
        assertFalse(home.moveCreatedSelection(offer))
    }

    @Test fun postCloseExpiry() = runBlocking {
        val offer = split()
        assertNull(offer.display(context))
        val old = MergeIO.stream
        try {
            MergeIO.stream = { c,u ->
                object : java.io.FilterInputStream(old(c,u)) {
                    override fun close() {
                        super.close()
                        if (u == p.uri("dev/" + published.last().name)) prefs.setRetentionLocalDays(7)
                    }
                }
            }
            assertFalse(home.moveCreatedSelection(offer))
            assertTrue(p.moves.isEmpty())
        } finally { MergeIO.stream = old }
    }

    @Test fun pendingDelete() = runBlocking {
        val offer = join()
        assertNull(offer.display(context))
        val pending = RecordingDatabase.get(context).pendingUserDeleteDao()
        val name = published.last().name
        pending.insertAll(listOf(com.baba.callvault.data.recordings.db.PendingUserDeleteEntry(name,1L)))
        assertFalse(home.moveCreatedSelection(offer))
        assertTrue(p.moves.isEmpty())
    }

    @Test fun heldOutput() = runBlocking {
        val offer = join()
        val name = published.last().name
        val claim = requireNotNull(CallBusy.claim(listOf(name),"other"))
        try {
            assertEquals(MergeIssue.OUTPUT,offer.display(context))
        } finally { CallBusy.release(claim) }
        assertFalse(home.moveCreatedSelection(offer))
        assertTrue(p.moves.isEmpty())
    }

    @Test fun changedRowId() = runBlocking {
        val offer = join()
        val row = dao.findByName(published.last().name)!!
        dao.upsert(row)
        assertEquals(MergeIssue.OUTPUT,offer.display(context))
        assertFalse(home.moveCreatedSelection(offer))
    }

    @Test fun cancelDuringProof(): Unit = runBlocking {
        val offer = join()
        assertNull(offer.display(context))
        val opened = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val old = MergeIO.stream
        try {
            MergeIO.stream = { c,u -> opened.countDown(); resume.await(5,TimeUnit.SECONDS); old(c,u) }
            val task = launch(Dispatchers.Default) { home.moveCreatedSelection(offer) }
            assertTrue(opened.await(5,TimeUnit.SECONDS))
            task.cancel()
            resume.countDown()
            withTimeout(10000) { task.join() }
            assertFalse(CallBusy.isBusy(published.last().name))
            assertTrue(p.moves.isEmpty())
        } finally { resume.countDown(); MergeIO.stream = old }
    }

    @Test fun stalledPart() = runBlocking {
        val offer = split()
        assertNull(offer.display(context))
        val old = MergeIO.stream
        val resume = CountDownLatch(1)
        try {
            MergeIO.limitForTest = 100
            MergeIO.stream = { c,u ->
                if (u == p.uri("dev/" + published.last().name)) resume.await(5,TimeUnit.SECONDS)
                old(c,u)
            }
            assertFalse(home.moveCreatedSelection(offer))
            assertTrue(published.none { CallBusy.isBusy(it.name) })
        } finally { resume.countDown(); MergeIO.stream = old }
    }
}
