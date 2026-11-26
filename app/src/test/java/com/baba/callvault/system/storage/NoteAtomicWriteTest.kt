package com.baba.callvault.system.storage

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * G02-E §5d (with G16 §6.3): every note write is atomic (temp, fsync, rename), and every writer keeps the keys it does not know, so
 * the repair's crash-safety fields and other components' fields survive a rename, a finish mark or an orphan-stop mark.
 */
class NoteAtomicWriteTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun reset() { StagingNote.renameForTest = null }

    @Test
    fun `a crash between the temp write and the rename leaves the old note intact`() {
        val rec = tmp.newFile("rec_wait_1.tmp")
        val old = WaitingNote(StagingNote("none", "a.m4a", "audio/mp4", 1L), finishedAt = null)
        WaitingNote.write(rec, old)
        StagingNote.renameForTest = { _, _ -> throw IllegalStateException("killed before the rename") }
        val failed = runCatching { WaitingNote.write(rec, old.copy(note = old.note.copy(fileName = "b.m4a"))) }
        assertTrue(failed.isFailure)
        assertEquals("a.m4a", WaitingNote.read(rec)!!.note.fileName)
        assertFalse("no temp left behind", File(rec.parentFile, rec.name + StagingNote.SUFFIX + StagingNote.TMP_SUFFIX).exists())
    }

    @Test
    fun `unknown keys survive every rewrite`() {
        val rec = tmp.newFile("rec_wait_2.tmp")
        StagingNote.fileFor(rec).writeText("v=1\nfolder=none\nname=a.m4a\nmime=audio/mp4\nstarted=5\nrepairId=abc\nfuture=keep me")
        WaitingRecordings.rename(rec, "b.m4a")
        val text = StagingNote.fileFor(rec).readText()
        assertTrue(text, text.contains("repairId=abc"))
        assertTrue(text, text.contains("future=keep me"))
        assertTrue(text, text.contains("name=b.m4a"))
        // The staging note's own writers keep them too.
        assertTrue(StagingNote.markOrphanStop(rec, OrphanStop.STOPPED))
        assertTrue(StagingNote.fileFor(rec).readText().contains("future=keep me"))
        assertTrue(StagingNote.updateFileName(rec, "c.m4a"))
        assertTrue(StagingNote.fileFor(rec).readText().contains("repairId=abc"))
    }

    @Test
    fun `the elapsed start and boot count round-trip, and a waiting note keeps its own keys out of the extras`() {
        val n = StagingNote("f", "a.m4a", "audio/mp4", 10L, startedElapsedMs = 777L, bootCount = 12)
        val w = WaitingNote(n, finishedAt = 99L, extras = WaitingNote.Extras(true, false, "in"))
        val back = WaitingNote.decode(w.encode())!!
        assertEquals(w, back)
        assertEquals(1, w.encode().lines().count { it.startsWith("finished=") })
    }
}
