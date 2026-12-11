/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import android.database.sqlite.SQLiteFullException
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.UserWrites.Presence
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/**
 * #268, N2-043 (G11-A §2.1): the process-level writer. Saves survive the composition's scope, land in one FIFO, never bring a
 * deleted recording's note back, and a failed save is kept and retried. The Room write and the sidecar are seams; the FIFO,
 * the presence rules and the pending store are the real ones.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserWritesTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val written: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val originalWriter = UserWrites.noteRowWriter
    private val originalSidecar = UserWrites.sidecarRefresher
    private val originalReads = UserWrites.reads
    private val present = UserWrites.Reads({ _, _ -> true }, { _, _ -> true }, { null })

    @Before
    fun setUp() {
        UserWrites.noteRowWriter = { _, name, text -> written += "$name=$text" }
        UserWrites.sidecarRefresher = { _, _ -> }
        UserWrites.reads = present
        context.getSharedPreferences(PendingNoteWrites.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        UserWrites.noteRowWriter = originalWriter
        UserWrites.sidecarRefresher = originalSidecar
        UserWrites.reads = originalReads
    }

    private fun settle() = runBlocking { UserWrites.barrier(context).await() }

    @Test
    fun `fifo - fifty mixed writes land in order behind a slow first`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        UserWrites.write(context, UserWrites.Kind.TAGS, null) { gate.await(); written += "slow" }
        (1 until 50).forEach { i ->
            if (i % 2 == 0) UserWrites.note(context, "n$i", "t$i")
            else UserWrites.write(context, UserWrites.Kind.TAGS, null) { written += "tag$i" }
        }
        gate.complete(Unit)
        settle()
        val expected = listOf("slow") + (1 until 50).map { if (it % 2 == 0) "n$it=t$it" else "tag$it" }
        assertEquals(expected, written.toList())
    }

    @Test
    fun `a write enqueued from a cancelled scope still lands`() = runBlocking {
        val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { UserWrites.note(context, "rotated.ogg", "last words") } // onDispose
        }
        job.cancelAndJoin()
        settle()
        assertEquals(listOf("rotated.ogg=last words"), written.toList())
    }

    @Test
    fun `a throwing write is logged and does not stop the next`() {
        UserWrites.write(context, UserWrites.Kind.TAGS, null) { throw IllegalStateException("boom") }
        UserWrites.note(context, "next.ogg", "still saved")
        settle()
        assertEquals(listOf("next.ogg=still saved"), written.toList())
    }

    @Test
    fun `the sidecar runs outside the channel`() {
        val sidecarGate = CompletableDeferred<Unit>()
        UserWrites.sidecarRefresher = { _, _ -> sidecarGate.await() } // an 18 s folder listing
        UserWrites.note(context, "a.ogg", "one")
        UserWrites.note(context, "b.ogg", "two")
        settle() // completes although the first sidecar is still blocked
        assertEquals(listOf("a.ogg=one", "b.ogg=two"), written.toList())
        sidecarGate.complete(Unit)
    }

    @Test
    fun `barrier completes only after earlier writes`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        UserWrites.write(context, UserWrites.Kind.TAGS, null) { gate.await() }
        val barrier = UserWrites.barrier(context)
        assertFalse(barrier.isCompleted)
        gate.complete(Unit)
        barrier.await()
        assertTrue(barrier.isCompleted)
    }

    // ---- M5 / R2-M3: a queued write never brings a deleted recording's note back ----

    private val keys = setOf(RecordingDeleter.keyOf("content://dev/tree/t/document/t%2Fx.ogg".toUri()))

    @Test
    fun `a note for a name in completedThisProcess, catalog unread, is dropped`() {
        UserWrites.reads = UserWrites.Reads({ _, _ -> null }, { _, _ -> null }, { keys })
        UserWrites.note(context, "x.ogg", "typed then deleted", keys)
        settle()
        assertEquals(emptyList<String>(), written.toList())
    }

    @Test
    fun `both reads absent - dropped`() {
        UserWrites.reads = UserWrites.Reads({ _, _ -> false }, { _, _ -> false }, { null })
        UserWrites.note(context, "x.ogg", "gone", keys)
        settle()
        assertEquals(emptyList<String>(), written.toList())
    }

    @Test
    fun `a read that throws - written`() {
        UserWrites.reads = UserWrites.Reads({ _, _ -> null }, { _, _ -> null }, { null })
        UserWrites.note(context, "x.ogg", "unknown keeps", keys)
        settle()
        assertEquals(listOf("x.ogg=unknown keeps"), written.toList())
    }

    @Test
    fun `R2-M3 - deleted then re-created by an import under the same name - written`() = runBlocking {
        UserWrites.reads = UserWrites.Reads({ _, _ -> true }, { _, _ -> false }, { keys })
        assertEquals(Presence.PRESENT, UserWrites.presenceOf(context, "x.ogg", keys))
        UserWrites.note(context, "x.ogg", "on the import", keys)
        settle()
        assertEquals(listOf("x.ogg=on the import"), written.toList())
    }

    @Test
    fun `L5 - a write queued with no copy keys never matches the deleted set`() = runBlocking {
        UserWrites.reads = UserWrites.Reads({ _, _ -> null }, { _, _ -> null }, { keys })
        assertEquals(Presence.UNKNOWN, UserWrites.presenceOf(context, "x.ogg", emptySet()))
    }

    @Test
    fun `an identity that does not match the deleted copies - written`() = runBlocking {
        val other = setOf(RecordingDeleter.keyOf("content://dev/tree/t/document/t%2Fother.ogg".toUri()))
        UserWrites.reads = UserWrites.Reads({ _, _ -> null }, { _, _ -> null }, { keys })
        assertEquals(Presence.UNKNOWN, UserWrites.presenceOf(context, "x.ogg", other))
    }

    @Test
    fun `r2 M3 - a note on a summary-only reading view (no catalog, no transcript row) is saved`() = runBlocking {
        UserWrites.reads = UserWrites.Reads({ _, _ -> false }, { _, _ -> false }, { null }, otherRows = { _, _ -> true })
        assertEquals(Presence.PRESENT, UserWrites.presenceOf(context, "summary-only.ogg", emptySet()))
        UserWrites.note(context, "summary-only.ogg", "about the summary")
        settle()
        assertEquals(listOf("summary-only.ogg=about the summary"), written.toList())
    }

    @Test
    fun `r2 #5 - the typed text is on disk before it is only in memory`() {
        val gate = CompletableDeferred<Unit>()
        UserWrites.write(context, UserWrites.Kind.TAGS, null) { gate.await() } // the FIFO is busy: the note waits in memory
        UserWrites.note(context, "kill.ogg", "typed just before a kill")
        // The journal lane has committed it while the FIFO is still busy: a kill now loses nothing.
        runBlocking { PendingNoteWrites.onJournal { } }
        val journaled = PendingNoteWrites.all(context).filter { it.name == "kill.ogg" }.map { it.text }
        gate.complete(Unit) // always freed, so a failing assertion cannot stall the shared FIFO for the next tests
        assertEquals(listOf("typed just before a kill"), journaled)
        settle()
        assertEquals(listOf("kill.ogg=typed just before a kill"), written.toList())
        assertTrue("dropped once the same text is in Room", PendingNoteWrites.all(context).none { it.name == "kill.ogg" })
    }

    @Test
    fun `r2 #5 - an older write's success never drops a newer journaled edit`() {
        val gate = CompletableDeferred<Unit>()
        UserWrites.noteRowWriter = { _, name, text -> if (text == "older") gate.await(); written += "$name=$text" }
        UserWrites.note(context, "two.ogg", "older")
        UserWrites.note(context, "two.ogg", "newer")
        gate.complete(Unit)
        UserWrites.barrier(context) // keep the order visible: both writes land, newest last
        settle()
        assertEquals(listOf("two.ogg=older", "two.ogg=newer"), written.toList())
        assertTrue(PendingNoteWrites.all(context).none { it.name == "two.ogg" })
    }

    @Test
    fun `r2 - a failed save is reported to the note field, and cleared by the retry`() {
        var fail = true
        UserWrites.noteRowWriter = { _, name, text -> if (fail) throw SQLiteFullException("disk full") else written += "$name=$text" }
        UserWrites.note(context, "f.ogg", "text")
        settle()
        assertTrue("f.ogg" in UserWrites.failedNotes.value)
        fail = false
        UserWrites.retryPending(context)
        settle(); settle()
        assertFalse("f.ogg" in UserWrites.failedNotes.value)
    }

    // ---- M5: a failed save is kept and retried ----

    @Test
    fun `a failed write goes to pending_note_writes and is retried on the next success`() {
        var fail = true
        UserWrites.noteRowWriter = { _, name, text -> if (fail && name == "full.ogg") throw SQLiteFullException("disk full") else written += "$name=$text" }
        UserWrites.note(context, "full.ogg", "kept text")
        settle()
        assertEquals(listOf("kept text"), PendingNoteWrites.all(context).map { it.text })
        fail = false
        UserWrites.note(context, "other.ogg", "a success")
        settle(); settle()
        assertEquals(listOf("other.ogg=a success", "full.ogg=kept text"), written.toList())
        assertTrue(PendingNoteWrites.all(context).isEmpty())
    }

    @Test
    fun `a pending write is retried at start`() {
        PendingNoteWrites.put(context, PendingNoteWrites.Entry("start.ogg", "from the last process", 1))
        UserWrites.retryPending(context)
        settle(); settle()
        assertEquals(listOf("start.ogg=from the last process"), written.toList())
        assertTrue(PendingNoteWrites.all(context).isEmpty())
    }

    @Test
    fun `a newer edit replaces the pending one`() {
        var fail = true
        UserWrites.noteRowWriter = { _, name, text -> if (fail) throw SQLiteFullException("disk full") else written += "$name=$text" }
        UserWrites.note(context, "n.ogg", "older")
        settle()
        fail = false
        UserWrites.note(context, "n.ogg", "newer")
        settle(); settle()
        assertEquals(listOf("n.ogg=newer"), written.toList())
        assertTrue(PendingNoteWrites.all(context).isEmpty())
    }

    @Test
    fun `a pending entry for a recording that is gone is dropped, not written`() {
        PendingNoteWrites.put(context, PendingNoteWrites.Entry("gone.ogg", "orphan", 1))
        UserWrites.reads = UserWrites.Reads({ _, _ -> false }, { _, _ -> false }, { null })
        UserWrites.retryPending(context)
        settle(); settle()
        assertEquals(emptyList<String>(), written.toList())
        assertTrue(PendingNoteWrites.all(context).isEmpty())
    }
}
