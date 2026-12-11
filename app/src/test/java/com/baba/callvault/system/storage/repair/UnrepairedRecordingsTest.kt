package com.baba.callvault.system.storage.repair

import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.system.storage.StagingNote
import com.baba.callvault.system.storage.TestWhy
import com.baba.callvault.system.storage.WaitingNote
import com.baba.callvault.system.storage.WaitingPolicy
import com.baba.callvault.system.storage.WaitingRecordings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** E1-2, E1-3, E1-4 through the real code paths. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnrepairedRecordingsTest {
    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()

    @After fun reset() { UnrepairedRecordings.saveRawPublishForTest = null; File(app.filesDir, WaitingRecordings.DIR_NAME).deleteRecursively() }

    private fun kept(n: Int, state: String, bytes: Long = 100): File {
        val dir = File(app.filesDir, WaitingRecordings.DIR_NAME).apply { mkdirs() }
        val f = File(dir, "rec_wait_$n.tmp")
        java.io.RandomAccessFile(f, "rw").use { it.setLength(bytes) } // sparse: no real disk used
        WaitingNote.write(f, WaitingNote(StagingNote("none", "c$n.m4a", "audio/mp4a-latm", 1L), null), durable = false)
        RepairState.update(f, mapOf(RepairState.KEY to state))
        return f
    }

    @Test
    fun `E1-2 - kept raws over 1 GiB never refuse a new call whose folder is unusable`() {
        kept(1, "failed:DECODE", bytes = 700L * 1024 * 1024)
        kept(2, RepairState.UNVERIFIED, bytes = 700L * 1024 * 1024)
        assertTrue(WaitingRecordings.keptForUserBytes(app) > WaitingPolicy.CAP_BYTES)
        assertEquals(WaitingPolicy.Admission.OK, WaitingRecordings.admission(app))
        val call = WaitingRecordings.create(app, null, "new.m4a", "audio/mp4a-latm", TestWhy.NO_FOLDER, kind = WaitingRecordings.Kind.PHONE_CALL)
        assertNotNull("the call is kept", call)
        call!!.descriptor?.close(); call.journalFd?.close()
    }

    @Test
    fun `E1-3 - a double tap or a crash never makes a second copy - one stored id, saved once`() = runBlocking {
        val raw = kept(3, "failed:AMBIGUOUS_RATE")
        val ids = ArrayList<String>()
        var first = true
        UnrepairedRecordings.saveRawPublishForTest = { _, name, _, id ->
            ids += id
            assertEquals("c3 (not playable).m4a", name)
            if (first) { first = false; RepairPublish.Result.Retry("crash-like: not settled") } else RepairPublish.Result.Published("content://x/1", name, true)
        }
        assertTrue(!UnrepairedRecordings.saveRaw(app, raw, folder = null)) // not settled: retried later with the SAME id
        assertTrue(UnrepairedRecordings.saveRaw(app, raw, folder = null))
        assertTrue(UnrepairedRecordings.saveRaw(app, raw, folder = null)) // a double tap after it settled: no publish at all
        assertEquals(2, ids.size)
        assertEquals(ids[0], ids[1])
        assertEquals(RepairState.SAVED_RAW, RepairState.state(raw))
        assertTrue("never deletes the private raw", raw.exists())
    }

    @Test
    fun `E1-4 - the journal is never copied into the user's folder`() = runBlocking {
        val raw = kept(4, "failed:DECODE")
        com.baba.callvault.media.journal.AacJournal.fileFor(raw).writeText("journal")
        val sources = ArrayList<File>()
        UnrepairedRecordings.saveRawPublishForTest = { src, name, _, _ -> sources += src; RepairPublish.Result.Published("content://x/1", name, false) }
        UnrepairedRecordings.saveRaw(app, raw, folder = null)
        assertEquals(listOf(raw), sources)
    }
}
