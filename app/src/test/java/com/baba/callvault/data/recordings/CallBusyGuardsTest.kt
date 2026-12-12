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
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.merge.CallBusy
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.storage.DriveCatchUp
import com.baba.callvault.system.storage.DriveCopyClient
import com.baba.callvault.system.storage.FileOwnership
import com.baba.callvault.system.storage.RecordingCopyWorker
import com.baba.callvault.testing.IsolatedDbRule
import io.mockk.coVerify
import io.mockk.justRun
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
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
import java.io.File

/**
 * While a merge or un-merge holds a call ([CallBusy]), nothing else deletes, trashes, renames, retention-sweeps or uploads it
 * (BabApps #582, review round 3). The deleter, the rename and the copy worker run for real; the paths that need a whole device
 * to run (trash, retention, the Drive sweep, the folder rescan) are held by source scans with a sample that must trip each one.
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
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
    }

    private fun item() = RecordingItem(uri = uri("dev", a), displayName = a, sizeBytes = 100L, lastModified = 1_000L, direction = null, displayDate = null, startedAtMillis = null, number = null)

    private fun <T> whileBusy(name: String, block: () -> T): T {
        val claim = CallBusy.claim(listOf(name))!!
        try {
            return block()
        } finally {
            CallBusy.release(claim)
        }
    }

    // ---- delete ----

    @Test
    fun `a delete of a call a merge or un-merge holds is refused, touches nothing and leaves no pending record`() = runBlocking {
        val whole = whileBusy(a) { runBlocking { RecordingDeleter.deleteRecordings(context, listOf(item())) } }
        val oneCopy = whileBusy(a) { runBlocking { RecordingDeleter.deleteCopies(context, listOf(uri("dev", a))) } }

        assertTrue(whole.failed && !whole.deleted)
        assertTrue(oneCopy.failed && !oneCopy.deleted)
        assertTrue("the file is still there", "dev/$a" in TwoFoldersProvider.files)
        assertNotNull(dao.findByName(a))
        assertTrue("a refusal is not a delete the app-start drain would finish later", RecordingDeleter.pendingNames(context).isEmpty())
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

    // ---- Drive upload ----

    @Test
    fun `the copy worker does not upload a call a merge or un-merge holds, and asks to be tried again`() = runBlocking {
        mockkConstructor(DriveCopyClient::class)
        justRun { anyConstructed<DriveCopyClient>().close() }

        val result = whileBusy(a) {
            runBlocking {
                TestListenableWorkerBuilder<RecordingCopyWorker>(context)
                    .setInputData(
                        workDataOf(
                            RecordingCopyWorker.KEY_SRC to uri("dev", a).toString(),
                            RecordingCopyWorker.KEY_DEST_FOLDER to "content://$authority/tree/drive",
                            RecordingCopyWorker.KEY_NAME to a,
                            RecordingCopyWorker.KEY_DELETE_LOCAL to true,
                        )
                    ).build().doWork()
            }
        }

        assertEquals(ListenableWorker.Result.retry(), result)
        coVerify(exactly = 0) { anyConstructed<DriveCopyClient>().call(any(), any(), any()) }
        assertTrue("the device copy is untouched", "dev/$a" in TwoFoldersProvider.files)
    }

    @Test
    fun `the catch-up does not queue a call a merge or un-merge holds`() {
        val row = RecordingEntry(a, localUri = "u", localSizeBytes = 100_000L, lastModified = 1L, origin = RecordingOrigin.RECORDED)
        val free = DriveCatchUp.select(listOf(row), FileOwnership.of(mapOf(a to row.origin), emptySet(), "{date}"), emptySet(), emptySet(), emptyMap(), now = 10 * 86_400_000L, minAgeMs = 0L, ignoreBackoff = false)
        val busy = whileBusy(a) { DriveCatchUp.select(listOf(row), FileOwnership.of(mapOf(a to row.origin), emptySet(), "{date}"), emptySet(), emptySet(), emptyMap(), now = 10 * 86_400_000L, minAgeMs = 0L, ignoreBackoff = false) }

        assertEquals("sanity: the same call is queued when free", 1, free.queue.size)
        assertTrue(busy.queue.isEmpty())
    }

    // ---- paths a whole device is needed to run: held by what they read ----

    private fun source(path: String): String =
        File(listOf(File("."), File("app")).first { File(it, "src/main/java/com/baba/callvault").isDirectory }, "src/main/java/com/baba/callvault/$path").readText()

    private fun code(src: String) = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\\n]*"), "")

    /** The text of [name]'s body, found by matching braces from its signature (not by a fixed window). */
    private fun body(src: String, name: String): String {
        val c = code(src)
        val start = c.indexOf("fun $name(")
        require(start >= 0) { "no function $name" }
        var i = c.indexOf('{', start)
        val from = i
        var depth = 0
        while (i < c.length) {
            if (c[i] == '{') depth++
            if (c[i] == '}' && --depth == 0) break
            i++
        }
        return c.substring(from, i + 1)
    }

    private fun asksCallBusy(code: String) = code.contains("CallBusy.isBusy") || code.contains("CallBusy.refuse")

    private fun guarded(path: String, function: String) = asksCallBusy(body(source(path), function))

    @Test
    fun `trash, retention, the sweep and the rescan all ask CallBusy before they act`() {
        assertTrue("trashItems", guarded("data/trash/TrashPut.kt", "trashItems"))
        assertTrue("trashUris", guarded("data/trash/TrashPut.kt", "trashUris"))
        assertTrue("retention lockedDelete", guarded("system/storage/RetentionSweepWorker.kt", "lockedDelete"))
        assertTrue("the Drive sweep, before the listing is used and before each copy", Regex("""CallBusy\.isBusy\(name\)""").findAll(code(source("system/storage/SyncSweepWorker.kt"))).count() >= 2)
        assertTrue("the rescan", code(source("data/recordings/DeviceFolderRescan.kt")).contains("CallBusy.isBusy(it.displayName)"))
        assertTrue("the catch-up's move step", guarded("system/storage/DriveCatchUpWorker.kt", "moveStepLocked"))
    }

    @Test
    fun `the source scan is not satisfied by a comment and trips on a function that never asks`() {
        val unguarded = "fun lockedDelete(name: String) {\n // CallBusy.isBusy(name)\n delete()\n}"
        assertFalse(asksCallBusy(body(unguarded, "lockedDelete")))
        assertTrue(asksCallBusy(body("fun x(){ if (CallBusy.isBusy(n)) return }", "x")))
    }
}
