/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * G16 §2.2 (N2-046, H2, r3 N8): every note writer on a call path writes atomically WITHOUT an inline fsync and hands the fsync to
 * [NoteSync]; only workers write durably. Unknown keys survive every writer; two writers on one note never lose a change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WaitingNoteStoreTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var inlineSyncs = 0
    private val deferred = ArrayList<Pair<Long, () -> Unit>>()

    @Before
    fun setUp() {
        clean()
        StagingNote.onSyncForTest = { inlineSyncs++ }
        NoteSync.runForTest = { delay, task -> deferred += delay to task }
    }

    @After
    fun tearDown() {
        deferred.forEach { it.second() } // the queue counter is process-wide: drain what this test queued
        clean()
        StagingNote.onSyncForTest = null
        StagingNote.renameForTest = null
        NoteSync.runForTest = null
        NoteSync.onSyncForTest = null
    }

    private fun clean() {
        File(context.filesDir, WaitingRecordings.DIR_NAME).deleteRecursively()
        File(context.filesDir, "staging").deleteRecursively()
        LiveStagingFiles.clearForTest()
    }

    private val others = "\nrepair=x\npublishing=p1\npublishingUri=content://u/1\nstartedElapsed=77\nboot=3\nfuture=keep"

    private fun waitingWithNote(extra: String = others): File {
        val dir = File(context.filesDir, WaitingRecordings.DIR_NAME).apply { mkdirs() }
        val f = File(dir, "rec_wait_${System.nanoTime()}.tmp").apply { writeBytes(ByteArray(1_000)) }
        StagingNote.fileFor(f).writeText("v=1\nfolder=none\nname=a.ogg\nmime=audio/ogg\nstarted=5\nfinished=9\nvoip=true\nmix=false\ndir=in$extra")
        return f
    }

    private fun stagedWithNote(): File {
        val dir = File(context.filesDir, "staging").apply { mkdirs() }
        val f = File(dir, "rec_stage_${System.nanoTime()}.tmp").apply { writeBytes(ByteArray(100)) }
        StagingNote.fileFor(f).writeText("v=1\nfolder=content://f\nname=a.ogg\nmime=audio/ogg\nstarted=5$others")
        return f
    }

    private fun fields(f: File) = StagingNote.fields(StagingNote.fileFor(f).readText())

    private fun assertKept(f: File, vararg keys: String) {
        val got = fields(f)
        keys.forEach { assertTrue("$it kept in ${got.keys}", got.containsKey(it)) }
    }

    private fun assertNoInlineSyncButOneLater(what: String) {
        assertEquals("$what: no fsync on the call path", 0, inlineSyncs)
        assertTrue("$what: its fsync is handed to NoteSync", deferred.isNotEmpty())
    }

    // ---- H-4: every call-path writer is non-durable inline, then NoteSync ---------------------------------------------

    @Test
    fun `rename at call end does no inline fsync and queues the sync`() {
        val f = waitingWithNote()
        assertTrue(WaitingRecordings.rename(f, "b.ogg"))
        assertNoInlineSyncButOneLater("rename")
        assertKept(f, "repair", "publishing", "publishingUri", "startedElapsed", "boot", "future", "finished", "voip", "mix", "dir")
    }

    @Test
    fun `end at call end does no inline fsync`() {
        val f = waitingWithNote()
        assertTrue(WaitingRecordings.end(context, f, "c.ogg", "audio/ogg", WaitingRecordings.Kind.PHONE_CALL))
        assertNoInlineSyncButOneLater("end")
        assertKept(f, "repair", "publishing", "startedElapsed", "boot", "future", "voip")
    }

    @Test
    fun `ready at call end does no inline fsync and keeps other components' keys`() {
        val f = waitingWithNote()
        WaitingRecordings.ready(context, f, "audio/ogg", WaitingRecordings.Kind.PHONE_CALL, WaitingNote.Extras(false, false, null))
        assertNoInlineSyncButOneLater("ready")
        assertKept(f, "repair", "publishing", "publishingUri", "startedElapsed", "boot", "future", "finished")
    }

    @Test
    fun `finish from the mic heal does no inline fsync`() {
        val f = waitingWithNote()
        assertTrue(WaitingRecordings.finish(context, f, "d.ogg", "audio/ogg", WaitingRecordings.Kind.PHONE_CALL))
        assertNoInlineSyncButOneLater("finish")
    }

    @Test
    fun `markOrphanStop from the mic heal or app start does no inline fsync`() {
        val f = stagedWithNote()
        assertTrue(StagingNote.markOrphanStop(f, OrphanStop.CALL_ENDED, 40, appCall = true, durable = false))
        assertNoInlineSyncButOneLater("markOrphanStop")
        assertKept(f, "repair", "publishing", "startedElapsed", "boot", "future")
        assertEquals("CALL_ENDED", fields(f)["orphan"])
    }

    @Test
    fun `updateFileName from the in-call lookup does no inline fsync`() {
        val f = stagedWithNote()
        assertTrue(StagingNote.updateFileName(f, "late.ogg", durable = false))
        assertNoInlineSyncButOneLater("updateFileName")
        assertKept(f, "repair", "publishing", "startedElapsed", "boot", "future")
    }

    @Test
    fun `adopt on the stop path is non-durable, adopt from a worker is durable`() {
        val a = stagedWithNote()
        assertNotNull(WaitingRecordings.adopt(context, a, "s.ogg", "audio/ogg", WaitingRecordings.Kind.PHONE_CALL, finished = false, durable = false))
        assertEquals("stop path: no inline fsync", 0, inlineSyncs)
        val b = stagedWithNote()
        val moved = WaitingRecordings.adopt(context, b, "w.ogg", "audio/ogg", WaitingRecordings.Kind.CUT_OFF, finished = true, durable = true)
        assertNotNull(moved)
        assertTrue("the rescue's adopt is durable", inlineSyncs > 0)
        assertKept(moved!!, "repair", "publishing", "startedElapsed", "boot", "future")
    }

    @Test
    fun `createAudioFile returns before any fsync and NoteSync syncs the note afterwards`() {
        val folder = "content://com.android.externalstorage.documents/tree/primary%3ARecordings".toUri()
        val synced = ArrayList<File>()
        NoteSync.onSyncForTest = { synced += it }
        SafHelper.createAudioFile(context, folder, "x.ogg", "audio/ogg")
        val staged = File(context.filesDir, "staging").listFiles().orEmpty().firstOrNull { SafHelper.isStagedRecording(it) }
        // A Robolectric tree may not resolve; the note half is what matters: written with no inline fsync, synced later.
        if (staged != null) {
            assertEquals(0, inlineSyncs)
            assertTrue("the start note's sync is deferred past capture start", deferred.any { it.first >= NoteSync.START_DELAY_MS })
            deferred.forEach { it.second() }
            assertTrue(synced.any { it.name == staged.name + StagingNote.SUFFIX })
        }
        val w = WaitingRecordings.create(context, null, "y.ogg", "audio/ogg", TestWhy.NOT_USABLE, WaitingRecordings.Kind.PHONE_CALL)!!
        w.descriptor.close()
        assertEquals("WaitingRecordings.create: no inline fsync", 0, inlineSyncs)
        assertTrue(deferred.any { it.first >= NoteSync.START_DELAY_MS })
    }

    @Test
    fun `a full NoteSync queue drops the request and never blocks`() {
        val f = File(context.filesDir, "n.note").apply { writeText("x") }
        repeat(NoteSync.MAX_PENDING) { assertTrue(NoteSync.later(f)) }
        assertFalse("the 65th request is dropped", NoteSync.later(f))
        deferred.forEach { it.second() }
        assertEquals(0, NoteSync.pendingForTest())
    }

    @Test
    fun `the worker writers are durable - the repair state`() {
        val f = waitingWithNote()
        assertTrue(com.baba.callvault.system.storage.repair.RepairState.update(f, mapOf("repair" to "pending")))
        assertTrue("the repair worker's note write is durable", inlineSyncs > 0)
        assertKept(f, "finished", "voip", "publishing", "future")
    }

    // ---- H-5: a kill between the temp write and the rename keeps the old note -------------------------------------

    @Test
    fun `a kill between the temp write and the rename leaves the old note, never an empty one`() {
        val f = waitingWithNote()
        val before = StagingNote.fileFor(f).readText()
        StagingNote.renameForTest = { _, _ -> throw IllegalStateException("killed") }
        assertFalse(WaitingRecordings.rename(f, "z.ogg"))
        assertEquals(before, StagingNote.fileFor(f).readText())
    }

    // ---- H-7: two writers on one note never lose a change ----------------------------------------------------------

    @Test
    fun `two concurrent updates of one note both land`() {
        val f = waitingWithNote()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val a = Thread {
            WaitingNoteStore.updateFields(f, durable = false, changes = emptyMap())
            WaitingNoteStore.update(f, durable = false) { text ->
                inside.countDown()
                release.await(5, TimeUnit.SECONDS)
                StagingNote.fields(text!!).apply { put("a", "1") }.entries.joinToString("\n") { "${it.key}=${it.value}" }
            }
        }
        a.start()
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        val b = Thread { WaitingNoteStore.updateFields(f, durable = false, changes = mapOf("b" to "2")) }
        b.start()
        Thread.sleep(100)
        release.countDown()
        a.join(5_000); b.join(5_000)
        val got = fields(f)
        assertEquals("1", got["a"])
        assertEquals("2", got["b"])
    }
}
