package com.baba.callvault.system.storage.repair

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** R3-1 through the real receiver: one line appended, no note opened; a failed append leaves "unknown", read as AMBIGUOUS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimeChangedReceiverTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `the clock-change worker appends one line to the log and writes no note`() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dir = File(app.filesDir, ClockChangeLog.DIR)
        dir.deleteRecursively()
        val waiting = File(app.filesDir, "waiting").apply { mkdirs() }
        val note = File(waiting, "rec_wait_1.tmp.note").apply { writeText("v=1") }
        val worker = androidx.work.testing.TestWorkerBuilder<ClockChangeWorker>(app, java.util.concurrent.Executors.newSingleThreadExecutor())
            .setInputData(androidx.work.workDataOf(ClockChangeWorker.KEY_ELAPSED to 5L, ClockChangeWorker.KEY_WALL to 6L, ClockChangeWorker.KEY_BOOT to 7))
            .build()
        worker.doWork()
        assertEquals(listOf(ClockChangeLog.Line(5, 6, 7)), ClockChangeLog.read(dir))
        assertEquals("v=1", note.readText())
    }

    @Test
    fun `an unknown boot after a reboot leaves the unknown marker, never a line that could miss`() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dir = File(app.filesDir, ClockChangeLog.DIR)
        dir.deleteRecursively()
        val worker = androidx.work.testing.TestWorkerBuilder<ClockChangeWorker>(app, java.util.concurrent.Executors.newSingleThreadExecutor())
            .setInputData(androidx.work.workDataOf(ClockChangeWorker.KEY_ELAPSED to Long.MAX_VALUE, ClockChangeWorker.KEY_WALL to 6L, ClockChangeWorker.KEY_BOOT to ClockChangeWorker.BOOT_UNKNOWN))
            .build()
        worker.doWork()
        assertNull(ClockChangeLog.read(dir))
    }

    @Test
    fun `a failed append leaves the unknown marker, so the log reads as unknown`() {
        val dir = tmp.newFolder("repair")
        // A readable but read-only log: the append fails while the old lines still read as "no change".
        File(dir, ClockChangeLog.NAME).apply { writeText("1 2 3\n"); setWritable(false) }
        assertEquals(1, ClockChangeLog.read(dir)!!.size)
        TimeChangedReceiver.record(dir, 1, 2, 3)
        assertNull(ClockChangeLog.read(dir))
        assertTrue(ClockChangeLog.changedDuring(ClockChangeLog.read(dir), 1, 0, 0, 0))
    }
}
