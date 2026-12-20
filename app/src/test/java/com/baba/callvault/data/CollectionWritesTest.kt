/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.transcripts.Collections
import com.baba.callvault.data.trash.TrashedKeys
import com.baba.callvault.system.storage.MarkRemoval
import com.baba.callvault.system.storage.UnstarGuard
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import com.baba.callvault.data.transcripts.TagRepository
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.userdata.UserDataStore
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #690 D2, D3, D6: adding many calls to a collection is one FIFO item and one transaction, per-call presence, Starred refused. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CollectionWritesTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tdb get() = TranscriptDatabase.get(context)
    private val originalReads = UserWrites.reads
    private val refused = Collections.refusedKeys("Starred")

    @Before
    fun setUp() {
        UserWrites.reads = UserWrites.Reads({ _, _ -> true }, { _, _ -> true }, { null })
    }

    @After
    fun tearDown() {
        UserWrites.reads = originalReads
    }

    private fun settle() = runBlocking { UserWrites.barrier(context).await() }

    @Test
    fun `three calls are added in one go, each with its own ledger bump`() = runBlocking {
        val added = UserDataStore.addTagToMany(context, listOf("a", "b", "c"), "Work")

        assertEquals("none was already there", 0, added)
        assertEquals(setOf("a", "b", "c"), tdb.tagDao().namesTaggedWith("Work").toSet())
        assertEquals(setOf("a", "b", "c"), tdb.userSyncDao().dirtyNames().toSet())
    }

    @Test
    fun `calls already in the collection are counted as already there, not added again`() = runBlocking {
        tdb.tagDao().add(RecordingTagEntry("a", "Work"))

        val r = TagRepository.addToMany(context, listOf("a", "b"), "work", refused) as TagRepository.AddResult.Added

        assertEquals("the existing spelling, worked out inside the write", "Work", r.tag)
        assertEquals(1, r.added)
        assertEquals(1, r.already)
        assertEquals("only the newly added call is bumped", listOf("b"), tdb.userSyncDao().dirtyNames())
    }

    @Test
    fun `a call deleted while the add waited is skipped and counted, judged by its own copy keys`() {
        // The catalog cannot be read; the delete this process finished took a's copies, not b's.
        UserWrites.reads = UserWrites.Reads({ _, _ -> null }, { _, _ -> false }, { name -> if (name == "a") setOf("key-a") else emptySet() })
        var done: UserWrites.ManyResult? = null

        UserWrites.writeTagMany(context, mapOf("a" to setOf("key-a"), "b" to setOf("key-b")), "Work", refused) { done = it }
        settle()

        assertEquals(1, done!!.dropped)
        assertEquals(listOf("b"), runBlocking { tdb.tagDao().namesTaggedWith("Work") })
    }

    @Test
    fun `the Starred name is refused inside the write, for an add and for a rename`() = runBlocking {
        tdb.tagDao().add(RecordingTagEntry("a", "Work"))

        assertEquals(TagRepository.AddResult.Refused, TagRepository.addToMany(context, listOf("b"), " STARRED ", refused))
        assertEquals(TagRepository.RenameResult.Refused, TagRepository.rename(context, "Work", "starred", refused))
        assertTrue("nothing was written", tdb.tagDao().namesTaggedWith("starred").isEmpty() && tdb.tagDao().namesTaggedWith("STARRED").isEmpty())
        assertEquals(listOf("a"), tdb.tagDao().namesTaggedWith("Work"))
    }

    @Test
    fun `deleting a collection keeps the tag on a trashed call and on a call added after the check`() {
        runBlocking {
            tdb.tagDao().add(RecordingTagEntry("a", "Work"))
            tdb.tagDao().add(RecordingTagEntry("t", "Work"))
        }
        mockkObject(TrashedKeys)
        try {
            coEvery { TrashedKeys.snapshotOrNull(any()) } returns TrashedKeys.Snapshot(setOf("t"), emptySet())
            // Hold the FIFO so the delete's write waits behind it, as a slow earlier write would make it.
            val gate = CompletableDeferred<Unit>()
            UserWrites.write(context, UserWrites.Kind.TAGS, null) { gate.await() }

            val outcome = runBlocking { UnstarGuard.deleteCollection(context, "Work") }
            runBlocking { tdb.tagDao().add(RecordingTagEntry("late", "Work")) }
            gate.complete(Unit)
            settle()

            assertEquals(MarkRemoval.Outcome.Started, outcome)
            assertEquals(
                "the trashed call (never judged) and the call added after the check keep the tag",
                setOf("t", "late"), runBlocking { tdb.tagDao().namesTaggedWith("Work").toSet() },
            )
        } finally {
            unmockkObject(TrashedKeys)
        }
    }
}
