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

    @After fun reset() { StagingNote.renameForTest = null; StagingNote.onSyncForTest = null }

    @Test
    fun `the note written at recording start does no fsync (call path, G16 H2), and a later update does`() {
        var syncs = 0
        StagingNote.onSyncForTest = { syncs++ }
        val staged = tmp.newFile("rec_stage_9.tmp")
        assertTrue(SafHelper.writeStagingNote(staged, "content://f", "a.m4a", "audio/mp4a-latm", startedElapsedMs = 1L, bootCount = 2))
        assertEquals("createAudioFile's note write", 0, syncs)
        assertTrue(StagingNote.markOrphanStop(staged, OrphanStop.STOPPED, durable = true))
        assertEquals(1, syncs)
    }

    @Test
    fun `the call-start writers pass durable = false (source guard)`() {
        val root = File(System.getProperty("user.dir")!!).let { if (File(it, "app").isDirectory) File(it, "app") else it }
        val saf = File(root, "src/main/java/com/baba/callvault/system/storage/SafHelper.kt").readText()
        val waiting = File(root, "src/main/java/com/baba/callvault/system/storage/WaitingRecordings.kt").readText()
        val createBody = waiting.substringAfter("fun create(").substringBefore("fun end(")
        assertTrue("WaitingRecordings.create must write its note with durable = false", createBody.contains("durable = false"))
        val noteWriter = saf.substringAfter("internal fun writeStagingNote(").substringBefore("fun createAudioFile(")
        assertTrue("SafHelper.writeStagingNote must pass durable = false", noteWriter.contains("durable = false"))
        assertFalse("no provider read on the call path", createBody.contains("CaptureClock.bootCount("))
        assertFalse("no provider read on the call path", saf.substringAfter("fun createAudioFile(").substringBefore("private fun stagingDir").contains("CaptureClock.bootCount("))
    }

    @Test
    fun `a crash between the temp write and the rename leaves the old note intact`() {
        val rec = tmp.newFile("rec_wait_1.tmp")
        val old = WaitingNote(StagingNote("none", "a.m4a", "audio/mp4", 1L), finishedAt = null)
        WaitingNote.write(rec, old, durable = false)
        StagingNote.renameForTest = { _, _ -> throw IllegalStateException("killed before the rename") }
        val failed = runCatching { WaitingNote.write(rec, old.copy(note = old.note.copy(fileName = "b.m4a")), durable = false) }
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
        assertTrue(StagingNote.markOrphanStop(rec, OrphanStop.STOPPED, durable = false))
        assertTrue(StagingNote.fileFor(rec).readText().contains("future=keep me"))
        assertTrue(StagingNote.updateFileName(rec, "c.m4a", durable = false))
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

    @Test
    fun `every note write on the call path (start, stop, mic-heal, in-call) passes durable = false (guard)`() {
        val root = File(System.getProperty("user.dir")!!).let { if (File(it, "app").isDirectory) File(it, "app") else it }
        val main = File(root, "src/main/java/com/baba/callvault")
        val callPath = listOf("services", "server").flatMap { File(main, it).walkTopDown().filter { f -> f.isFile && f.name.endsWith(".kt") }.toList() }
        val writers = listOf("StagingNote.markOrphanStop(", "StagingNote.updateFileName(", "WaitingNote.write(", "StagingNote.writeAtomically(")
        val offenders = callPath.flatMap { f ->
            val src = f.readText()
            writers.flatMap { w ->
                Regex(Regex.escape(w)).findAll(src).map { m -> src.substring(m.range.first, minOf(src.length, m.range.first + 400)).substringBefore("\n\n") }
                    .filter { call -> !call.substringBefore(")\n").contains("durable = false") && !call.contains("durable = false") }
                    .map { "${f.name}: ${it.lineSequence().first()}" }.toList()
            }
        }
        assertTrue("call-path note writes without durable = false: $offenders", offenders.isEmpty())
        // The waiting-storage writers used at call start and call end.
        val waiting = File(main, "system/storage/WaitingRecordings.kt").readText()
        // G16 §2.2: the writers take the caller's durable, defaulting to false; end() (the stop path) passes false explicitly.
        assertTrue(waiting.substringAfter("fun rename(").substringBefore("\n").contains("durable: Boolean = false"))
        assertTrue(waiting.substringAfter("fun ready(").substringBefore("\n").contains("durable: Boolean = false"))
        assertTrue(waiting.substringAfter("fun end(").substringBefore("fun rename(").contains("durable = false"))
    }
}
